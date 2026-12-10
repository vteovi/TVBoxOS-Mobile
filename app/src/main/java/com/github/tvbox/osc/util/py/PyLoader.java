package com.github.tvbox.osc.util.py;

import com.github.catvod.crawler.Spider;
import com.github.catvod.crawler.SpiderNull;
import com.github.tvbox.osc.base.App;
import com.github.tvbox.osc.util.LOG;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Python 源加载器：与 JarLoader / JsLoader 并列的第三种爬虫。
 *
 * <p>命中条件：{@code api} 以 {@code .py} 结尾（忽略 ?query）。脚本由内置
 * CPython 3.11 执行，实例按 key 缓存，代理请求按 {@code do=py} + siteKey 回查。</p>
 */
public class PyLoader {

    private static final ConcurrentHashMap<String, PySpider> SPIDERS = new ConcurrentHashMap<>();

    /** 该源是否是 Python 爬虫（.py / .py?xxx），与 js 源区分开。 */
    public static boolean isPython(String api) {
        if (api == null) return false;
        String clean = api.split("[?#]", 2)[0].trim().toLowerCase();
        return clean.endsWith(".py");
    }

    public static void load() {
        for (PySpider spider : SPIDERS.values()) {
            try {
                spider.destroy();
            } catch (Throwable ignored) {
            }
        }
        SPIDERS.clear();
    }

    public Spider getSpider(String key, String api, String ext) {
        PySpider cached = SPIDERS.get(key);
        if (cached != null && cached.matchesApi(api)) return cached;
        synchronized (PyLoader.class) {
            cached = SPIDERS.get(key);
            if (cached != null && cached.matchesApi(api)) return cached;
            if (cached != null) {
                // 同一 key 换了脚本地址：旧的实例（含已下载的 .py）必须丢掉
                SPIDERS.remove(key);
                cached.destroy();
            }
            try {
                PySpider spider = new PySpider(key, api, ext);
                spider.init(App.getInstance(), ext == null ? "" : ext);
                SPIDERS.put(key, spider);
                return spider;
            } catch (Throwable th) {
                LOG.e("PyLoader", th);
                reportFailureOnce(key, th);
            }
        }
        return new SpiderNull();
    }

    /**
     * Python 源加载失败时给用户一次可见提示。
     *
     * <p>以前异常只写 logcat，界面上表现为「这个源没内容 / 识别不了」，用户完全无从下手。
     * 运行时级别的失败（初始化、缺模块）每个源都会撞上，只提示第一次，并把完整原因
     * 落一份到应用外部目录，方便直接把文件发出来定位。</p>
     */
    private static final java.util.concurrent.atomic.AtomicBoolean FAILURE_SHOWN =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private static void reportFailureOnce(String key, Throwable th) {
        String reason = th == null ? "unknown" : String.valueOf(th.getMessage());
        writeFailureFile(key, th);
        if (!FAILURE_SHOWN.compareAndSet(false, true)) return;
        final String text = reason.isEmpty()
                ? "Python 源加载失败，详见设置 → 播放诊断"
                : "Python 源加载失败：" + (reason.length() > 160 ? reason.substring(0, 160) + "…" : reason);
        try {
            new android.os.Handler(android.os.Looper.getMainLooper()).post(
                    () -> com.blankj.utilcode.util.ToastUtils.showShort(text));
        } catch (Throwable ignored) {
        }
    }

    /** 完整堆栈写一份到 getExternalFilesDir，用户能直接用文件管理器取。 */
    private static void writeFailureFile(String key, Throwable th) {
        try {
            com.github.tvbox.osc.base.App app = com.github.tvbox.osc.base.App.getInstance();
            if (app == null) return;
            java.io.File dir = app.getExternalFilesDir(null);
            if (dir == null) return;
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            java.io.File out = new java.io.File(dir, "python-error.txt");
            StringBuilder sb = new StringBuilder();
            sb.append("time: ").append(new java.util.Date()).append('\n');
            sb.append("site: ").append(key).append('\n');
            sb.append("runtime: ").append(NativePythonEngine.lastError).append('\n');
            sb.append("detail: ").append(th == null ? "" : android.util.Log.getStackTraceString(th));
            try (java.io.FileOutputStream fos = new java.io.FileOutputStream(out)) {
                fos.write(sb.toString().getBytes("UTF-8"));
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * /proxy?do=py 的分发入口。siteKey 是脚本里 getProxyUrl() 拼进去的随机实例标记，
     * 因此这里不依赖 recentKey（并发搜索时会串源）。
     */
    public Object[] proxyInvoke(Map<String, String> params) {
        return PySpider.proxyFor(params);
    }
}
