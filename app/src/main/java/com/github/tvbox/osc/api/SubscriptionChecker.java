package com.github.tvbox.osc.api;

import android.os.Handler;
import android.os.Looper;

import com.github.tvbox.osc.bean.Subscription;
import com.github.tvbox.osc.util.HawkConfig;
import com.orhanobut.hawk.Hawk;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 订阅可用性检测器（应用级单例）。
 *
 * <p>检测没放在页面里，是为了三件事：</p>
 * <ul>
 *     <li>离开订阅页、切到别的页面时检测继续跑，回来还能接着看进度和结果；</li>
 *     <li>每一项的状态（排队 / 检测中 / 可用 / 不可用）随时可被列表读取，边检测边显示；</li>
 *     <li>只有用户点「停止」才中断，页面销毁不再顺手 cancelTag。</li>
 * </ul>
 *
 * <p>检测串行执行，单条走 {@link ApiConfig#checkConfig}，与正式加载订阅是同一条链路。</p>
 */
public class SubscriptionChecker {

    /** 未检测 */
    public static final int STATE_NONE = 0;
    /** 排队等待检测 */
    public static final int STATE_WAITING = 1;
    /** 正在检测 */
    public static final int STATE_RUNNING = 2;
    /** 可用 */
    public static final int STATE_OK = 3;
    /** 不可用 */
    public static final int STATE_FAIL = 4;

    /** 单条最长等待时间：OkGo 自己 8 秒超时，这里再兜一层，防止某个回调彻底不来把队列卡死 */
    private static final long ITEM_TIMEOUT_MS = 20000L;

    public interface Listener {
        /** 进度或某一项的状态发生变化 */
        void onCheckChanged();

        /** 整轮检测结束（完成或被用户停止） */
        void onCheckFinished();
    }

    /** 持久化用的精简结构：Hawk 走 Gson，字段需要可读写 */
    public static class Record {
        public String name;
        public String url;
        public int state;
        public boolean ok;
        public String detail;
    }

    public static class Item {
        public final String name;
        public final String url;
        public int state = STATE_WAITING;
        public boolean ok;
        public String detail = "";

        Item(String name, String url) {
            this.name = name == null ? "" : name.trim();
            this.url = url;
        }
    }

    /** 显式用 Gson + TypeToken 读写：Hawk 的泛型反序列化会把 List 元素变成 LinkedTreeMap */
    private static final com.google.gson.reflect.TypeToken<List<Record>> RECORD_LIST_TOKEN =
            new com.google.gson.reflect.TypeToken<List<Record>>() {
            };

    private static final SubscriptionChecker INSTANCE = new SubscriptionChecker();

    public static SubscriptionChecker get() {
        return INSTANCE;
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, Item> items = new LinkedHashMap<>();
    private final List<String> queue = new ArrayList<>();
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();

    private int cursor;
    private int round;
    private boolean running;
    private boolean stopped;
    private long startTime;
    private long costMs;
    /** 整轮完成但结果还没被页面消费（后台完成时用，回到页面再弹结果并重排） */
    private boolean resultPending;
    private Runnable timeoutTask;
    private boolean restored;
    /** 上一次完成的检测时间（用于列表里显示「上次检测 11-28 17:02」） */
    private long savedAt;

    private SubscriptionChecker() {
    }

    /**
     * 恢复上一次的检测结果（进程重启后打开订阅页也能看到）。
     * 幂等；正在检测或已有本轮结果时不覆盖。
     */
    public void restore() {
        if (restored) return;
        restored = true;
        if (running || !items.isEmpty()) return;
        try {
            String json = Hawk.get(HawkConfig.SUBSCRIPTIONS_CHECK, "");
            if (json != null && !json.trim().isEmpty()) {
                List<Record> saved = new com.google.gson.Gson().fromJson(json, RECORD_LIST_TOKEN.getType());
                if (saved != null) {
                    for (Record record : saved) {
                        if (record == null || record.url == null || record.url.trim().isEmpty()) continue;
                        if (items.containsKey(record.url)) continue;
                        Item item = new Item(record.name, record.url);
                        item.ok = record.ok;
                        item.state = record.state == STATE_OK ? STATE_OK : STATE_FAIL;
                        item.detail = record.detail == null ? "" : record.detail;
                        items.put(record.url, item);
                        queue.add(record.url);
                    }
                }
            }
            String meta = Hawk.get(HawkConfig.SUBSCRIPTIONS_CHECK_TIME, "");
            if (meta != null && meta.contains(",")) {
                String[] parts = meta.split(",");
                savedAt = parseLong(parts[0]);
                costMs = parseLong(parts.length > 1 ? parts[1] : "0");
            }
        } catch (Throwable ignored) {
            // 旧数据格式不对就当没有，别让页面起不来
        }
    }

    /** 把本轮（或清除后的剩余）结果写盘，下次打开订阅页直接可见 */
    private void persist() {
        List<Record> records = new ArrayList<>();
        for (String url : queue) {
            Item item = items.get(url);
            if (item == null) continue;
            if (item.state != STATE_OK && item.state != STATE_FAIL) continue;
            Record record = new Record();
            record.name = item.name;
            record.url = item.url;
            record.state = item.state;
            record.ok = item.ok;
            record.detail = item.detail;
            records.add(record);
        }
        try {
            com.google.gson.Gson gson = new com.google.gson.Gson();
            Hawk.put(HawkConfig.SUBSCRIPTIONS_CHECK, gson.toJson(records, RECORD_LIST_TOKEN.getType()));
            Hawk.put(HawkConfig.SUBSCRIPTIONS_CHECK_TIME, savedAt + "," + costMs);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 删掉指定订阅的检测记录（「清除不可用源」之后调用）。
     * 会同步更新持久化数据，否则下次打开又把已删除的源显示回来。
     */
    public void removeResults(List<String> urls) {
        if (urls == null || urls.isEmpty()) return;
        for (String url : urls) {
            items.remove(url);
            queue.remove(url);
            if (cursor > 0) cursor = Math.min(cursor, queue.size());
        }
        savedAt = System.currentTimeMillis();
        persist();
        notifyChanged();
    }

    /**
     * 只保留仍在订阅列表里的记录。
     * 用户删掉订阅后，旧结果里还会留着这一项，导致状态条的「可用/不可用」数量对不上。
     */
    public void retainResults(List<String> validUrls) {
        if (running) return;
        if (validUrls == null) return;
        java.util.Set<String> keep = new java.util.HashSet<>(validUrls);
        boolean changed = false;
        for (String url : new ArrayList<>(queue)) {
            if (!keep.contains(url)) {
                items.remove(url);
                queue.remove(url);
                changed = true;
            }
        }
        if (changed) {
            persist();
            notifyChanged();
        }
    }

    /** 上一次检测的完成时间，0 表示没有记录 */
    public long getSavedAt() {
        return savedAt;
    }

    private static long parseLong(String text) {
        try {
            return Long.parseLong(text.trim());
        } catch (Throwable th) {
            return 0L;
        }
    }

    public void addListener(Listener listener) {
        if (listener != null && !listeners.contains(listener)) {
            listeners.add(listener);
        }
    }

    public void removeListener(Listener listener) {
        listeners.remove(listener);
    }

    /**
     * 开始一轮检测。
     *
     * @return 已经在检测中，或没有可检测项时返回 false
     */
    public boolean start(List<Subscription> subscriptions) {
        if (running) return false;
        items.clear();
        queue.clear();
        if (subscriptions != null) {
            for (Subscription subscription : subscriptions) {
                if (subscription == null) continue;
                String url = subscription.getUrl();
                if (url == null || url.trim().isEmpty() || items.containsKey(url)) continue;
                items.put(url, new Item(subscription.getName(), url));
                queue.add(url);
            }
        }
        if (queue.isEmpty()) return false;

        round++;
        cursor = 0;
        running = true;
        stopped = false;
        resultPending = false;
        costMs = 0;
        startTime = System.currentTimeMillis();
        notifyChanged();
        checkNext(round);
        return true;
    }

    /** 用户主动停止：在途结果全部作废，未检测项回到「未检测」 */
    public void stop() {
        if (!running) return;
        round++;
        running = false;
        stopped = true;
        cancelTimeout();
        costMs = Math.max(0, System.currentTimeMillis() - startTime);
        for (String url : queue) {
            Item item = items.get(url);
            if (item != null && (item.state == STATE_WAITING || item.state == STATE_RUNNING)) {
                item.state = STATE_NONE;
                item.detail = "";
            }
        }
        resultPending = false;
        notifyChanged();
        notifyFinished();
    }

    /**
     * 只检测一条订阅（订阅卡片上的「检测」）。
     *
     * <p>与整轮检测互不干扰：不清空已有的结果、不推进整轮的游标，
     * 结算方式只是把这一条的状态写进同一张结果表，所以卡片上照样显示可用/不可用，
     * 也会跟着落盘。整轮检测正在跑时不允许插队（{@code return false}）。</p>
     *
     * @param onDone 该条出结果后在主线程回调（可为空）
     * @return false 表示整轮检测正在进行或参数无效
     */
    public boolean checkSingle(String name, String url, final Runnable onDone) {
        if (running) return false;
        if (url == null || url.trim().isEmpty()) return false;
        final String key = url;
        Item item = items.get(key);
        if (item == null) {
            item = new Item(name, key);
            items.put(key, item);
            queue.add(key);
        }
        item.state = STATE_RUNNING;
        item.ok = false;
        item.detail = "";
        notifyChanged();
        ApiConfig.get().checkConfig(key, new ApiConfig.ConfigCheckCallback() {
            @Override
            public void onResult(final boolean ok, final String detail) {
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        Item target = items.get(key);
                        // 整轮检测已经开始（会清空结果表）就不用再改状态了
                        if (target != null && target.state == STATE_RUNNING) {
                            target.ok = ok;
                            target.state = ok ? STATE_OK : STATE_FAIL;
                            target.detail = detail == null ? "" : detail;
                            // 单测也算一次检测：状态条上的「上次检测」时间要跟着更新
                            savedAt = System.currentTimeMillis();
                            persist();
                            notifyChanged();
                        }
                        if (onDone != null) onDone.run();
                    }
                });
            }
        });
        return true;
    }

    private void checkNext(final int currentRound) {
        if (!running || currentRound != round) return;
        if (cursor >= queue.size()) {
            finish(currentRound);
            return;
        }
        final String url = queue.get(cursor);
        Item item = items.get(url);
        if (item == null) {
            cursor++;
            checkNext(currentRound);
            return;
        }
        item.state = STATE_RUNNING;
        notifyChanged();
        scheduleTimeout(currentRound, url);

        ApiConfig.get().checkConfig(url, new ApiConfig.ConfigCheckCallback() {
            @Override
            public void onResult(final boolean ok, final String detail) {
                // OkGo 的回调线程取决于配置，统一回主线程改状态
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (!running || currentRound != round) return;
                        Item target = items.get(url);
                        // 已被超时逻辑判过，忽略迟到的回调
                        if (target == null || target.state != STATE_RUNNING) return;
                        cancelTimeout();
                        target.ok = ok;
                        target.state = ok ? STATE_OK : STATE_FAIL;
                        target.detail = detail == null ? "" : detail;
                        cursor++;
                        notifyChanged();
                        checkNext(currentRound);
                    }
                });
            }
        });
    }

    private void scheduleTimeout(final int currentRound, final String url) {
        cancelTimeout();
        timeoutTask = new Runnable() {
            @Override
            public void run() {
                if (!running || currentRound != round) return;
                Item item = items.get(url);
                if (item == null || item.state != STATE_RUNNING) return;
                item.ok = false;
                item.state = STATE_FAIL;
                item.detail = "检测超时（无响应）";
                cursor++;
                notifyChanged();
                checkNext(currentRound);
            }
        };
        main.postDelayed(timeoutTask, ITEM_TIMEOUT_MS);
    }

    private void cancelTimeout() {
        if (timeoutTask != null) {
            main.removeCallbacks(timeoutTask);
            timeoutTask = null;
        }
    }

    private void finish(int currentRound) {
        if (currentRound != round) return;
        running = false;
        cancelTimeout();
        long now = System.currentTimeMillis();
        costMs = Math.max(0, now - startTime);
        savedAt = now;
        resultPending = true;
        // 完成后立刻落盘：下次打开订阅页仍然能看到这一轮结果
        persist();
        notifyChanged();
        notifyFinished();
    }

    private void notifyChanged() {
        for (Listener listener : listeners) {
            try {
                listener.onCheckChanged();
            } catch (Throwable ignored) {
            }
        }
    }

    private void notifyFinished() {
        for (Listener listener : listeners) {
            try {
                listener.onCheckFinished();
            } catch (Throwable ignored) {
            }
        }
    }

    public boolean isRunning() {
        return running;
    }

    public boolean isStopped() {
        return stopped;
    }

    public int getTotal() {
        return queue.size();
    }

    /** 已出结果的数量（可用 + 不可用） */
    public int getDoneCount() {
        int done = 0;
        for (String url : queue) {
            Item item = items.get(url);
            if (item != null && (item.state == STATE_OK || item.state == STATE_FAIL)) done++;
        }
        return done;
    }

    public int getOkCount() {
        int ok = 0;
        for (String url : queue) {
            Item item = items.get(url);
            if (item != null && item.state == STATE_OK) ok++;
        }
        return ok;
    }

    public int getFailCount() {
        int fail = 0;
        for (String url : queue) {
            Item item = items.get(url);
            if (item != null && item.state == STATE_FAIL) fail++;
        }
        return fail;
    }

    /** 当前正在检测的订阅名（没有则返回空串） */
    public String getCurrentName() {
        if (!running || cursor < 0 || cursor >= queue.size()) return "";
        Item item = items.get(queue.get(cursor));
        return item == null ? "" : item.name;
    }

    /** 本轮耗时（毫秒），检测中返回已用时间 */
    public long getCostMs() {
        if (running) return Math.max(0, System.currentTimeMillis() - startTime);
        return costMs;
    }

    public boolean hasResult() {
        return !items.isEmpty();
    }

    public boolean isResultPending() {
        return resultPending;
    }

    /** 页面把结果展示过之后调用，避免每次回到页面都弹一遍 */
    public void consumeResult() {
        resultPending = false;
    }

    public Item getItem(String url) {
        if (url == null) return null;
        return items.get(url);
    }

    /** 本轮所有项的快照（顺序与检测队列一致） */
    public List<Item> snapshot() {
        List<Item> list = new ArrayList<>(queue.size());
        for (String url : queue) {
            Item item = items.get(url);
            if (item != null) list.add(item);
        }
        return list;
    }
}
