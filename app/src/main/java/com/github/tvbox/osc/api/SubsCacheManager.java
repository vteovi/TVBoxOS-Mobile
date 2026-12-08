package com.github.tvbox.osc.api;

import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;

import com.github.tvbox.osc.util.SubsCache;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 订阅缓存管理器（应用级单例）。
 *
 * <p>以前缓存任务挂在订阅页里（{@code SubscriptionActivity.cachingUrl} 一个变量），
 * 带来两个问题：一是任务跟着页面走，离开页面就没人管了，看起来像被中断；
 * 二是同一时间只允许一个订阅在缓存，多选几个只能一个个来。</p>
 *
 * <p>现在任务放到应用级单例里：</p>
 * <ul>
 *     <li>切页面、退到后台都继续下载，只有用户点「停止」才中断；</li>
 *     <li>每个订阅一条任务，可以同时缓存多个（配置下载 3 线程、爬虫下载 2 线程，超出的排队）；</li>
 *     <li>状态按地址保存，页面重建后重新注册监听就能接着显示进度，不用重头再来。</li>
 * </ul>
 *
 * <p>实际下载仍由 {@link ApiConfig#prefetchConfig} 与 {@code JarDownloader} 完成，
 * 这里只负责「谁在跑、跑到哪一步、跑完没有」，不重复实现下载逻辑。</p>
 */
public class SubsCacheManager {

    /** 没有任务记录 */
    public static final int STATE_IDLE = 0;
    /** 正在缓存 */
    public static final int STATE_RUNNING = 1;
    /** 缓存成功 */
    public static final int STATE_OK = 2;
    /** 缓存失败或被用户停止 */
    public static final int STATE_FAIL = 3;

    /** 一个订阅的缓存任务 */
    public static class Job {
        public final String url;
        public final String name;
        /** true = 重新缓存（忽略已有缓存，覆盖重下） */
        public final boolean force;
        public volatile int state = STATE_IDLE;
        /** 当前阶段，例如「正在下载爬虫程序 12.3M/45.6M」 */
        public volatile String stage = "";
        /** 结束时的提示（成功细节或失败原因） */
        public volatile String message = "";
        public volatile long startAt;
        public volatile long endAt;

        Job(String url, String name, boolean force) {
            this.url = url;
            this.name = name == null ? "" : name.trim();
            this.force = force;
        }

        public boolean isRunning() {
            return state == STATE_RUNNING;
        }
    }

    public interface Listener {
        /** 任一任务的状态或阶段发生变化（回调在主线程） */
        void onCacheChanged();
    }

    /** 单个任务结束（成功或失败）的回调，用于给这一次操作收尾提示 */
    public interface DoneCallback {
        void onDone(Job job);
    }

    private static final SubsCacheManager INSTANCE = new SubsCacheManager();

    public static SubsCacheManager get() {
        return INSTANCE;
    }

    /**
     * 进度回调的合并间隔。
     *
     * <p>爬虫下载每 150ms 报一次进度，几个订阅同时下的时候，如果每次都通知页面刷新，
     * 一秒能刷几十次列表。这里把通知合并到 300ms 一次，进度条照样在动，列表不卡。</p>
     */
    private static final long NOTIFY_INTERVAL_MS = 300L;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, Job> jobs = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private volatile long lastNotifyAt;

    private SubsCacheManager() {
    }

    public void addListener(Listener listener) {
        if (listener != null && !listeners.contains(listener)) listeners.add(listener);
    }

    public void removeListener(Listener listener) {
        if (listener != null) listeners.remove(listener);
    }

    /** 取某个订阅的任务，没有返回 null */
    public Job getJob(String url) {
        return TextUtils.isEmpty(url) ? null : jobs.get(url);
    }

    public boolean isRunning(String url) {
        Job job = getJob(url);
        return job != null && job.isRunning();
    }

    /** 正在缓存的任务（用于状态条汇总、并发计数） */
    public List<Job> runningJobs() {
        List<Job> result = new ArrayList<>();
        for (Job job : jobs.values()) {
            if (job.isRunning()) result.add(job);
        }
        return result;
    }

    public int runningCount() {
        int count = 0;
        for (Job job : jobs.values()) {
            if (job.isRunning()) count++;
        }
        return count;
    }

    /**
     * 开始缓存一个订阅。
     *
     * <p>同一个地址已经在跑就直接复用那条任务，不会重复下载 —— 用户在列表里
     * 连点几下、或者切出去再进来点，都只是挂到同一个任务上。</p>
     *
     * @param force true = 重新缓存（忽略已有缓存与已下载的爬虫）
     * @return 任务对象；地址为空时返回 null
     */
    public Job start(String url, String name, boolean force) {
        return start(url, name, force, null);
    }

    public Job start(String url, String name, boolean force, final DoneCallback done) {
        if (TextUtils.isEmpty(url)) return null;
        Job cur = jobs.get(url);
        if (cur != null && cur.isRunning()) return cur;

        final Job job = new Job(url, name, force);
        jobs.put(url, job);
        job.state = STATE_RUNNING;
        job.stage = force ? "正在重新下载订阅配置…" : "正在下载订阅配置…";
        job.startAt = System.currentTimeMillis();
        job.endAt = 0;
        notifyChanged();

        ApiConfig.get().prefetchConfig(url, force, new ApiConfig.PrefetchCallback() {
            @Override
            public void onPrefetchProgress(String stage) {
                job.stage = stage == null ? "" : stage;
                notifyChanged();
            }

            @Override
            public void onPrefetchDone(boolean success, String message) {
                // 用户已经点了停止：不要再把状态改回成功，否则按钮又变成「重新缓存」
                if (!job.isRunning()) return;
                job.stage = "";
                job.message = message == null ? "" : message;
                job.state = success ? STATE_OK : STATE_FAIL;
                job.endAt = System.currentTimeMillis();
                if (success) {
                    // 缓存成功的副作用放这里：配置已落盘，记下源数量/爬虫地址，
                    // 列表才能显示「已缓存」、切换时才会走本地
                    try {
                        SubsCache.markCached(url);
                    } catch (Throwable ignored) {
                    }
                }
                notifyChanged();
                if (done != null) {
                    try {
                        done.onDone(job);
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
        return job;
    }

    /** 用户点「停止」：取消配置下载与爬虫下载，已下载的半截文件由下载器清掉 */
    public void stop(String url) {
        Job job = getJob(url);
        if (job == null || !job.isRunning()) return;
        try {
            ApiConfig.get().cancelPrefetch(url);
        } catch (Throwable ignored) {
        }
        job.state = STATE_FAIL;
        job.message = "已停止";
        job.stage = "";
        job.endAt = System.currentTimeMillis();
        notifyChanged();
    }

    /** 停止所有正在缓存的任务 */
    public void stopAll() {
        for (Job job : runningJobs()) stop(job.url);
    }

    /** 清掉一条任务记录（提示看过之后） */
    public void clear(String url) {
        if (!TextUtils.isEmpty(url)) jobs.remove(url);
    }

    /** 清掉所有已结束的任务记录 */
    public void clearFinished() {
        for (Map.Entry<String, Job> entry : jobs.entrySet()) {
            Job job = entry.getValue();
            if (job != null && !job.isRunning()) jobs.remove(entry.getKey());
        }
    }

    private final Runnable notifyTask = new Runnable() {
        @Override
        public void run() {
            dispatchChanged();
        }
    };

    private void notifyChanged() {
        long wait = NOTIFY_INTERVAL_MS - (System.currentTimeMillis() - lastNotifyAt);
        main.removeCallbacks(notifyTask);
        if (wait <= 0) {
            main.post(notifyTask);
        } else {
            main.postDelayed(notifyTask, wait);
        }
    }

    private void dispatchChanged() {
        lastNotifyAt = System.currentTimeMillis();
        for (Listener listener : listeners) {
            try {
                listener.onCacheChanged();
            } catch (Throwable ignored) {
            }
        }
    }
}
