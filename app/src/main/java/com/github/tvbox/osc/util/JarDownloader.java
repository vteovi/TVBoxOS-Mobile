package com.github.tvbox.osc.util;

import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;

import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.base.App;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * 爬虫 jar 的应用级下载器。
 *
 * <p>原来下载直接挂在 OkGo 的回调里，问题不是「切页面会被 cancel」（本来就没有 tag），而是：</p>
 * <ul>
 *     <li>首页 20 秒看门狗一到就报「加载超时」，几 MB 的 jar 在慢速网络上根本下不完，
 *     用户看到的就是「下了半天还是失败/重来」；</li>
 *     <li>全局 OkGo 的 readTimeout 是 10 秒，连接抖一下整次下载作废，只能从头再来；</li>
 *     <li>下载过程没有任何进度可看，页面一离开就彻底没反馈。</li>
 * </ul>
 *
 * <p>所以把下载提到应用级（不持有任何 Activity/Fragment）：</p>
 * <ul>
 *     <li><b>不随页面中断</b>：切到订阅页/直播/搜索、退到后台都继续下，回到页面接着看进度；</li>
 *     <li><b>断点续传</b>：先写 {@code .part} 文件，重启/断网后带 {@code Range} 从断点续；</li>
 *     <li><b>自动重试</b>：失败重试几次，边下边校验（zip/dex 文件头 + 配置里的 md5）；</li>
 *     <li><b>进度可观察</b>：{@link Listener} 给任意页面订阅进度，{@link #current()} 给看门狗判断是否还在推进；</li>
 *     <li><b>下载成功才替换</b>：旧 jar 在下完之前一直完好，失败不影响已能用的源。</li>
 * </ul>
 */
public final class JarDownloader {

    /** 单个调用方的结果回调，全部在主线程回调 */
    public interface Callback {
        /** 进度（主线程，已节流；total<=0 表示服务器没给长度） */
        void onProgress(long downloaded, long total);

        /** 结果（主线程）：ok=false 时 file 可能是有兜底价值的旧缓存 */
        void onDone(boolean ok, File file, String message);
    }

    /** 应用级观察者：首页/订阅页显示进度用，不参与结果派发 */
    public interface Listener {
        void onProgress(String url, long downloaded, long total);

        void onFinished(String url, boolean ok);
    }

    /** 一次下载（同一地址同时只有一个在跑，后续请求挂在它上面） */
    public static final class Task {
        public final String url;
        public final File target;
        public final File part;
        volatile long downloaded;
        volatile long total;
        /** 最近一次收到字节的时间，看门狗用它判断「还在推进」 */
        volatile long lastActivityAt;
        volatile boolean running;
        volatile boolean ok;
        /** 用户点了「停止」：写盘循环看到就尽快退出，不再重试 */
        volatile boolean canceled;
        volatile String message = "";

        final List<Callback> callbacks = new CopyOnWriteArrayList<>();
        long lastNotifyAt;
        /** 实际尝试的地址序列：GitHub 原始地址在国内经常连不上，第一个是加速镜像 */
        final List<String> candidates;

        Task(String url, File target, File part) {
            this.url = url;
            this.target = target;
            this.part = part;
            this.candidates = candidatesOf(url);
        }

        /** 是否还在下载 */
        public boolean isRunning() {
            return running;
        }

        /** 近 {@link #ACTIVE_WINDOW_MS} 毫秒内有字节进来（= 确实在推进，不是卡死） */
        public boolean isActive() {
            return running && (System.currentTimeMillis() - lastActivityAt) < ACTIVE_WINDOW_MS;
        }

        public long getDownloaded() {
            return downloaded;
        }

        public long getTotal() {
            return total;
        }

        public String getProgressText() {
            return progressText(downloaded, total);
        }
    }

    /** 多久没收到字节就认为不「活跃」（首页看门狗据此决定还要不要继续等） */
    public static final long ACTIVE_WINDOW_MS = 8000L;

    private static final int MAX_ATTEMPT = 3;
    private static final long RETRY_DELAY_MS = 1200L;
    private static final long PROGRESS_INTERVAL_MS = 150L;

    private static final JarDownloader INSTANCE = new JarDownloader();

    public static JarDownloader get() {
        return INSTANCE;
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ConcurrentHashMap<String, Task> tasks = new ConcurrentHashMap<>();
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    /**
     * 同时下载几个爬虫 jar。
     *
     * <p>以前是 2：订阅页同时缓存多个订阅时，第 3 个开始就得排队，用户看到的就是
     * 「上一个没下完，下一个不动」。提到 4 之后，常用的「一次缓存三五个订阅」
     * 基本能同时下完；再多的仍然排队（不至于把带宽和内存全占掉）。</p>
     */
    private final ExecutorService worker = Executors.newFixedThreadPool(4, new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "jar-download");
            t.setDaemon(true);
            t.setPriority(Thread.NORM_PRIORITY - 1);
            return t;
        }
    });

    private volatile Task latest;
    private OkHttpClient client;

    private JarDownloader() {
    }

    /** 最近一次下载任务（可能已结束），没有则 null */
    public Task current() {
        return latest;
    }

    public void addListener(Listener listener) {
        if (listener != null && !listeners.contains(listener)) listeners.add(listener);
    }

    public void removeListener(Listener listener) {
        listeners.remove(listener);
    }

    /**
     * 下载一个 jar。
     *
     * @param expectedMd5 配置里 {@code ;md5;} 后面那段，空表示不校验
     * @param force       true = 即使本地已有也不走命中（「重新缓存」用）
     * @param callback    结果回调，可为 null
     */
    public Task download(String url, String expectedMd5, boolean force, Callback callback) {
        if (TextUtils.isEmpty(url)) {
            if (callback != null) done(callback, false, null, "爬虫地址为空");
            return null;
        }
        final File target = cacheFile(url);
        final File part = new File(target.getAbsolutePath() + ".part");
        Task task;
        synchronized (this) {
            Task cur = tasks.get(url);
            if (cur != null && cur.running) {
                // 已经在下了：挂上去等同一个结果，绝不重复开一条（切来切去就靠这个）
                synchronized (cur) {
                    // 加锁复查：正好赶上它结束的话，下面会当成新任务重来（磁盘上已有文件就秒回）
                    if (cur.running) {
                        if (callback != null) {
                            cur.callbacks.add(callback);
                            final long d = cur.downloaded;
                            final long t = cur.total;
                            main.post(new Runnable() {
                                @Override
                                public void run() {
                                    callback.onProgress(d, t);
                                }
                            });
                        }
                        latest = cur;
                        return cur;
                    }
                }
            }
            task = new Task(url, target, part);
            if (callback != null) task.callbacks.add(callback);
            tasks.put(url, task);
            latest = task;
        }
        final Task started = task;

        // 已有可用缓存：不联网，直接给结果（force 时才强制重下）
        if (!force && target.exists() && target.length() > 0
                && (TextUtils.isEmpty(expectedMd5) || expectedMd5.equalsIgnoreCase(MD5.getFileMd5(target)))) {
            synchronized (started) {
                started.running = false;
                started.ok = true;
                started.downloaded = started.total = target.length();
            }
            finish(started, true, target, "", true);
            return started;
        }

        synchronized (started) {
            started.running = true;
            started.lastActivityAt = System.currentTimeMillis();
        }
        notifyProgress(started, true);
        worker.execute(new Runnable() {
            @Override
            public void run() {
                runTask(started, expectedMd5);
            }
        });
        return started;
    }

    /**
     * 取消某个地址正在进行的下载（订阅页「停止」用）。
     *
     * @return 是否真的停掉了一个在跑的任务
     */
    public boolean cancel(String url) {
        if (TextUtils.isEmpty(url)) return false;
        Task task = tasks.get(url);
        if (task == null || !task.running) return false;
        task.canceled = true;
        delete(task.part);
        finish(task, false, task.target.exists() ? task.target : null, "已取消", true);
        return true;
    }

    /**
     * 同步版下载：给 {@code JarLoader.getSpider} 的兜底路径用（源自带 jar、订阅里没提前下好）。
     *
     * <p>复用应用级下载器，因此同样具备续传 / 自动重试 / 放宽超时 / md5 校验；这里只是阻塞等结果，
     * 最长等 {@code timeoutMs}。等不到会返回 null，但<b>下载仍在后台继续</b>，调用方可以再挂一个
     * 回调拿最终结果。</p>
     *
     * <p>主线程直接返回 null：回调是 post 到主线程的，在主线程 await 会自己把自己锁死。</p>
     */
    public static File fetchBlocking(String url, String expectedMd5, long timeoutMs) {
        if (TextUtils.isEmpty(url)) return null;
        if (Looper.myLooper() == Looper.getMainLooper()) return null;
        final File[] out = new File[1];
        final CountDownLatch latch = new CountDownLatch(1);
        get().download(url, expectedMd5, false, new Callback() {
            @Override
            public void onProgress(long downloaded, long total) {
            }

            @Override
            public void onDone(boolean ok, File file, String message) {
                if (ok && file != null && file.exists() && file.length() > 0) out[0] = file;
                latch.countDown();
            }
        });
        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            // 首页 25 秒上限触发 cancel 时线程会被中断，这里必须原样返回 null 而不是抛出去
            Thread.currentThread().interrupt();
        }
        return out[0];
    }
    /**
     * 下载候选地址（按顺序试）。
     *
     * <p>GitHub 的 raw 域名在国内基本连不上或只有几十 KB/s，一个几百 KB 的 csp.jar
     * 常常要几十秒——正好撞上首页分栏的等待上限。所以对 raw.githubusercontent.com
     * 的地址先用加速镜像，失败再回落到原始地址。</p>
     *
     * <p>换源不会装错：只要配置里带了 md5，最终仍会按 md5 校验；没带 md5 时也会做
     * jar/zip 文件头校验。</p>
     */
    static List<String> candidatesOf(String url) {
        List<String> list = new ArrayList<>(2);
        if (url == null || url.isEmpty()) return list;
        String mirror = mirrorOf(url);
        if (mirror != null && !mirror.equals(url)) list.add(mirror);
        list.add(url);
        return list;
    }

    /** 已知的、对国内可用的 GitHub 加速前缀；返回 null 表示无需加速 */
    private static String mirrorOf(String url) {
        if (url.startsWith("https://raw.githubusercontent.com/")
                || url.startsWith("http://raw.githubusercontent.com/")) {
            return "https://gh-proxy.com/" + url;
        }
        return null;
    }
    /** 本地缓存文件路径（与 ApiConfig 里完全一致，改一处要改两处） */
    public static File cacheFile(String jarUrl) {
        return new File(App.getInstance().getFilesDir().getAbsolutePath() + "/csp_" + MD5.encode(jarUrl) + ".jar");
    }

    private void runTask(Task task, String expectedMd5) {
        String message = "";
        String lastUrl = "";
        for (int attempt = 1; attempt <= MAX_ATTEMPT; attempt++) {
            // 多地址轮换：每个 attempt 换一个候选地址，全试一遍都失败才算真失败
            String url = task.candidates.get((attempt - 1) % task.candidates.size());
            if (!lastUrl.isEmpty() && !lastUrl.equals(url)) {
                // 换了源站（不同 CDN/镜像）：已有 .part 的续传偏移在新站未必对得上，重下更稳
                delete(task.part);
            }
            lastUrl = url;
            try {
                downloadOnce(task, url);
                if (!looksLikeJar(task.part)) {
                    // 错误页/半截内容：不能拿来续传，删掉重下
                    delete(task.part);
                    message = "下载到的不是有效的爬虫文件";
                    continue;
                }
                if (!TextUtils.isEmpty(expectedMd5)) {
                    String got = MD5.getFileMd5(task.part);
                    if (got == null || !got.equalsIgnoreCase(expectedMd5)) {
                        delete(task.part);
                        message = "爬虫文件校验不通过";
                        continue;
                    }
                }
                if (task.target.exists() && !task.target.delete()) {
                    System.out.println("csp.jar 旧缓存删除失败: " + task.target.getAbsolutePath());
                }
                File saved = task.part.renameTo(task.target) ? task.target : task.part;
                synchronized (task) {
                    task.downloaded = task.total = saved.length();
                }
                finish(task, true, saved, "", true);
                return;
            } catch (Throwable th) {
                if (task.canceled) {
                    // 用户主动停止：不重试、不保留半截文件，避免下次误续传
                    delete(task.part);
                    finish(task, false, task.target.exists() ? task.target : null, "已取消", true);
                    return;
                }
                message = describe(th);
                System.out.println("csp.jar 下载失败(" + attempt + "/" + MAX_ATTEMPT + "): "
                        + url + " -> " + message);
                if (attempt < MAX_ATTEMPT) {
                    try {
                        Thread.sleep(RETRY_DELAY_MS * attempt);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
        // 失败：保留 .part 供下次续传，旧 jar 不动（首页还能用上次的）
        finish(task, false, task.target.exists() ? task.target : null, message, true);
    }

    /** 一次完整的下载尝试；已有 .part 就带 Range 续传 */
    private void downloadOnce(Task task, String url) throws IOException {
        long base = task.part.exists() ? task.part.length() : 0L;
        Request.Builder builder = new Request.Builder()
                .url(url)
                .header("User-Agent", ApiConfig.apiUserAgent())
                .header("Accept", "*/*");
        if (base > 0) builder.header("Range", "bytes=" + base + "-");

        Response response = client().newCall(builder.build()).execute();
        try {
            int code = response.code();
            if (code < 200 || code >= 400) throw new IOException("HTTP " + code);
            boolean append = base > 0 && code == 206;
            if (!append) {
                // 服务器不支持续传（或返回了完整内容）：丢弃旧片段重下
                base = 0L;
                delete(task.part);
            }
            ResponseBody body = response.body();
            if (body == null) throw new IOException("响应为空");
            long length = body.contentLength();
            task.total = length > 0 ? length + base : (task.total > 0 ? task.total : 0);
            task.downloaded = base;
            notifyProgress(task, true);

            InputStream in = body.byteStream();
            FileOutputStream out = new FileOutputStream(task.part, append);
            try {
                byte[] buffer = new byte[64 * 1024];
                long written = base;
                int count;
                while ((count = in.read(buffer)) != -1) {
                    if (task.canceled) throw new IOException("已取消");
                    out.write(buffer, 0, count);
                    written += count;
                    task.downloaded = written;
                    task.lastActivityAt = System.currentTimeMillis();
                    notifyProgress(task, false);
                }
                out.flush();
            } finally {
                try {
                    out.close();
                } catch (Throwable ignored) {
                }
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        } finally {
            try {
                response.close();
            } catch (Throwable ignored) {
            }
        }
    }

    /** 专用 client：沿用全局 OkGo client 的 SSL/DoH/解压，只把读写超时放宽（大文件 + 慢网） */
    private OkHttpClient client() {
        OkHttpClient base = OkGoHelper.getDefaultClient();
        if (base == null) return new OkHttpClient();
        OkHttpClient local = client;
        if (local == null) {
            synchronized (this) {
                if (client == null) {
                    client = base.newBuilder()
                            .connectTimeout(15, TimeUnit.SECONDS)
                            .readTimeout(30, TimeUnit.SECONDS)
                            .writeTimeout(30, TimeUnit.SECONDS)
                            .build();
                }
                local = client;
            }
        }
        return local;
    }

    private void notifyProgress(final Task task, boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - task.lastNotifyAt < PROGRESS_INTERVAL_MS) return;
        task.lastNotifyAt = now;
        final long downloaded = task.downloaded;
        final long total = task.total;
        main.post(new Runnable() {
            @Override
            public void run() {
                for (Callback cb : task.callbacks) {
                    try {
                        cb.onProgress(downloaded, total);
                    } catch (Throwable ignored) {
                    }
                }
                for (Listener listener : listeners) {
                    try {
                        listener.onProgress(task.url, downloaded, total);
                    } catch (Throwable ignored) {
                    }
                }
            }
        });
    }

    private void finish(final Task task, final boolean ok, final File file, final String message,
                        boolean notifyAll) {
        final List<Callback> snapshot;
        synchronized (task) {
            task.running = false;
            task.ok = ok;
            task.message = message == null ? "" : message;
            snapshot = new ArrayList<>(task.callbacks);
            task.callbacks.clear();
        }
        main.post(new Runnable() {
            @Override
            public void run() {
                for (Callback cb : snapshot) {
                    try {
                        cb.onDone(ok, file, task.message);
                    } catch (Throwable ignored) {
                    }
                }
                if (notifyAll) {
                    for (Listener listener : listeners) {
                        try {
                            listener.onFinished(task.url, ok);
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
        });
    }

    private void done(Callback callback, final boolean ok, final File file, final String message) {
        main.post(new Runnable() {
            @Override
            public void run() {
                try {
                    callback.onDone(ok, file, message);
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private static String describe(Throwable th) {
        if (th == null) return "下载失败";
        if (th instanceof java.net.SocketTimeoutException) return "下载超时（网络太慢或源站无响应）";
        if (th instanceof java.net.UnknownHostException) return "域名无法解析";
        if (th instanceof javax.net.ssl.SSLException) return "HTTPS 证书错误";
        if (th instanceof IOException && !TextUtils.isEmpty(th.getMessage())) return th.getMessage();
        return "下载失败";
    }

    private static void delete(File file) {
        try {
            if (file != null && file.exists()) file.delete();
        } catch (Throwable ignored) {
        }
    }

    /** 大致判断下载到的是 jar/dex 而不是错误页（与 ApiConfig 里的判定一致） */
    private static boolean looksLikeJar(File file) {
        if (file == null || !file.exists() || file.length() < 256L) return false;
        FileInputStream in = null;
        try {
            in = new FileInputStream(file);
            byte[] head = new byte[4];
            if (in.read(head) < 4) return false;
            boolean zip = head[0] == 'P' && head[1] == 'K';
            boolean dex = head[0] == 'd' && head[1] == 'e' && head[2] == 'x';
            return zip || dex;
        } catch (Throwable th) {
            return false;
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /** 「45%（2.1MB / 4.6MB）」这样的进度文案 */
    public static String progressText(long downloaded, long total) {
        if (total > 0) {
            long percent = Math.min(100, downloaded * 100 / total);
            return percent + "%（" + sizeText(downloaded) + " / " + sizeText(total) + "）";
        }
        return "已下载 " + sizeText(downloaded);
    }

    public static String sizeText(long bytes) {
        if (bytes < 1024L) return bytes + "B";
        if (bytes < 1024L * 1024L) return String.format(Locale.US, "%.0fKB", bytes / 1024.0);
        return String.format(Locale.US, "%.1fMB", bytes / 1048576.0);
    }
}
