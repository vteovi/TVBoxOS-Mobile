package com.github.tvbox.osc.util.py;

import com.github.catvod.crawler.Spider;
import com.github.catvod.crawler.SpiderNull;
import com.github.tvbox.osc.base.App;
import com.github.tvbox.osc.util.LOG;
import com.github.tvbox.osc.util.HawkConfig;
import com.orhanobut.hawk.Hawk;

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

    /**
     * Python 爬虫插件是否启用。默认关闭：关掉后 .py 源直接视为不可用，
     * 运行时也不会被解压/加载（资产仍在 APK 里，只是不用）。
     */
    public static boolean isEnabled() {
        try {
            return Hawk.get(HawkConfig.PY_ENABLED, false);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static void setEnabled(boolean enabled) {
        try {
            Hawk.put(HawkConfig.PY_ENABLED, enabled);
        } catch (Throwable ignored) {
        }
        if (!enabled) load();
    }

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
        // 插件没启用：当作「这个源不可用」处理，返回空爬虫而不是去启动 CPython
        if (!isEnabled()) return new SpiderNull();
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
            }
        }
        return new SpiderNull();
    }

    /**
     * /proxy?do=py 的分发入口。siteKey 是脚本里 getProxyUrl() 拼进去的随机实例标记，
     * 因此这里不依赖 recentKey（并发搜索时会串源）。
     */
    public Object[] proxyInvoke(Map<String, String> params) {
        if (!isEnabled()) return null;
        return PySpider.proxyFor(params);
    }
}
