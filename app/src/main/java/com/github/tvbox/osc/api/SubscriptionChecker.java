package com.github.tvbox.osc.api;

import android.os.Handler;
import android.os.Looper;

import com.github.tvbox.osc.bean.Subscription;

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

    private SubscriptionChecker() {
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
        costMs = Math.max(0, System.currentTimeMillis() - startTime);
        resultPending = true;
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
