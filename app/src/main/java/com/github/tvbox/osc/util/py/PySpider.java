package com.github.tvbox.osc.util.py;

import android.content.Context;

import com.github.catvod.Proxy;
import com.github.catvod.crawler.Spider;
import com.github.tvbox.osc.util.LOG;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 单个 Python 爬虫源的宿主侧实例。
 *
 * <p>脚本里写的 {@code class Spider(base.spider.Spider)} 由内置 CPython 执行，
 * 这里只负责：把 api/ext 喂给脚本、按 catvod 的方法名转发调用、并把脚本里
 * {@code getProxyUrl()} 拼出来的代理地址接回宿主 /proxy（do=py）。</p>
 */
public class PySpider extends Spider {

    private static final long INIT_TIMEOUT_MS = 20_000L;
    private static final long SEARCH_TIMEOUT_MS = 15_000L;
    private static final long OPERATION_TIMEOUT_MS = 30_000L;
    private static final int MAX_WORKERS = 4;

    private static final ConcurrentHashMap<String, PySpider> ACTIVE = new ConcurrentHashMap<>();
    private static final AtomicInteger WORKER_SEQ = new AtomicInteger();
    private static final ThreadPoolExecutor EXECUTOR = createExecutor();

    private static ThreadPoolExecutor createExecutor() {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                MAX_WORKERS, MAX_WORKERS, 30L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(),
                r -> {
                    Thread t = new Thread(null, r, "py-spider-" + WORKER_SEQ.incrementAndGet(), 2L * 1024L * 1024L);
                    t.setDaemon(true);
                    return t;
                });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }

    private final String siteKey;
    private final String api;
    private final String ext;
    private final String proxyKey = UUID.randomUUID().toString().replace("-", "");
    private final String instanceKey;
    private volatile String scriptPath;
    private volatile String extString = "";
    private volatile boolean closed;

    public PySpider(String siteKey, String api, String ext) {
        this.siteKey = siteKey;
        this.api = api;
        this.ext = ext == null ? "" : ext;
        this.instanceKey = siteKey + ":" + proxyKey.substring(0, 8);
    }

    /** 订阅源配置可能换掉同一个 key 的 api（切订阅常见），命中缓存前先核对。 */
    boolean matchesApi(String otherApi) {
        return otherApi != null && otherApi.equals(api);
    }

    @Override
    public void init(Context context) throws Exception {
        init(context, ext);
    }

    @Override
    public void init(Context context, String extend) throws Exception {
        NativePythonEngine.ensureRuntimeInitialized(context);
        this.scriptPath = NativePythonEngine.materializeScript(context, siteKey, api);
        this.extString = extend == null ? "" : extend;
        ACTIVE.put(proxyKey, this);
        try {
            call("init", new JSONArray(), INIT_TIMEOUT_MS);
        } catch (Exception error) {
            close();
            throw error;
        }
    }

    private String proxyBaseUrl() {
        return Proxy.getUrl(true) + "/proxy?do=py&siteKey=" + proxyKey;
    }

    private String call(String method, JSONArray args, long timeoutMs) throws Exception {
        if (closed) throw new java.io.IOException("Python 源已关闭");
        final String path = scriptPath;
        if (path == null) throw new java.io.IOException("Python 脚本尚未就绪");
        return runBounded(() -> {
            JSONObject env = NativePythonEngine.parseEnvelope(
                    NativePythonEngine.call(instanceKey, path, extString, proxyBaseUrl(),
                            method, args.toString()));
            if (!env.optBoolean("ok", false)) {
                throw new java.io.IOException("Python 源执行失败：" + env.optString("error", "unknown"));
            }
            return env.optString("data", "{}");
        }, timeoutMs);
    }

    private <T> T runBounded(Callable<T> task, long timeoutMs) throws Exception {
        Future<T> future = EXECUTOR.submit(task);
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            future.cancel(true);
            if (e.getCause() instanceof Exception) throw (Exception) e.getCause();
            throw new java.io.IOException("Python 源调用超时或中断", e);
        }
    }

    @Override
    public String homeContent(boolean filter) throws Exception {
        return call("homeContent", new JSONArray().put(true), OPERATION_TIMEOUT_MS);
    }

    @Override
    public String homeVideoContent() throws Exception {
        return call("homeVideoContent", new JSONArray(), OPERATION_TIMEOUT_MS);
    }

    @Override
    public String categoryContent(String tid, String pg, boolean filter, HashMap<String, String> extend) throws Exception {
        JSONObject extJson = new JSONObject();
        if (extend != null) {
            for (Map.Entry<String, String> entry : extend.entrySet()) {
                extJson.put(entry.getKey(), entry.getValue());
            }
        }
        JSONArray args = new JSONArray()
                .put(tid)
                .put(pg == null ? "1" : pg)
                .put(filter)
                .put(extJson);
        return call("categoryContent", args, OPERATION_TIMEOUT_MS);
    }

    @Override
    public String detailContent(List<String> ids) throws Exception {
        JSONArray idArray = new JSONArray();
        if (ids != null) {
            for (String id : ids) idArray.put(id);
        }
        return call("detailContent", new JSONArray().put(idArray), OPERATION_TIMEOUT_MS);
    }

    @Override
    public String searchContent(String key, boolean quick) throws Exception {
        return searchContent(key, quick, "1");
    }

    @Override
    public String searchContent(String key, boolean quick, String pg) throws Exception {
        long timeout = Math.min(SEARCH_TIMEOUT_MS, 20_000L);
        JSONArray args = new JSONArray().put(key).put(quick).put(pg == null ? "1" : pg);
        return call("searchContent", args, timeout);
    }

    @Override
    public String playerContent(String flag, String id, List<String> vipFlags) throws Exception {
        JSONArray flags = new JSONArray();
        if (vipFlags != null) {
            for (String f : vipFlags) flags.put(f);
        }
        JSONArray args = new JSONArray().put(flag).put(id).put(flags);
        String result = call("playerContent", args, OPERATION_TIMEOUT_MS);
        // 顺手把运行时诊断带回去：脚本返回站点根地址 / 空地址时，只有这份记录能说清
        // 是哪个请求超时了、还是脚本自己抛了异常被 except 吞掉
        try {
            JSONObject obj = new JSONObject(result);
            String diag = call("__diag__", new JSONArray(), 5_000L);
            if (diag != null && diag.length() > 2) obj.put("_diag", diag);
            return obj.toString();
        } catch (Throwable th) {
            return result;
        }
    }

    @Override
    public String action(String action) throws Exception {
        return call("action", new JSONArray().put(action), OPERATION_TIMEOUT_MS);
    }

    @Override
    public Object[] proxyLocal(Map<String, String> params) throws Exception {
        if (params == null || params.isEmpty()) return null;
        return runBounded(() -> {
            JSONObject env = NativePythonEngine.parseEnvelope(
                    NativePythonEngine.proxy(instanceKey, new JSONObject(params).toString()));
            if (!env.optBoolean("ok", false)) {
                throw new java.io.IOException("Python localProxy 失败：" + env.optString("error", "unknown"));
            }
            int code = env.optInt("code", 200);
            String mime = env.optString("mime", "application/octet-stream");
            byte[] body = android.util.Base64.decode(env.optString("body_b64", ""), android.util.Base64.DEFAULT);
            Map<String, String> headers = new LinkedHashMap<>();
            JSONObject hdrs = env.optJSONObject("headers");
            if (hdrs != null) {
                Iterator<String> keys = hdrs.keys();
                while (keys.hasNext()) {
                    String k = keys.next();
                    headers.put(k, hdrs.optString(k, ""));
                }
            }
            return new Object[]{code, mime, body, headers};
        }, OPERATION_TIMEOUT_MS);
    }

    @Override
    public void destroy() {
        close();
    }

    private void close() {
        if (closed) return;
        closed = true;
        ACTIVE.remove(proxyKey);
        final String key = instanceKey;
        EXECUTOR.execute(() -> NativePythonEngine.release(key));
    }

    /** /proxy?do=py 的入口：按 siteKey 找实例，找不到返回 null 让宿主走兜底转发。 */
    static Object[] proxyFor(Map<String, String> params) {
        String key = params.get("siteKey");
        if (key == null) key = params.get("site");
        if (key == null) return null;
        PySpider spider = ACTIVE.get(key);
        if (spider == null || spider.closed) return null;
        try {
            return spider.proxyLocal(params);
        } catch (Throwable th) {
            LOG.e("PySpider", th);
            return null;
        }
    }
}
