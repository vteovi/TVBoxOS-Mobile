package com.github.tvbox.osc.util.py;

import android.content.Context;
import android.os.SystemClock;
import android.text.TextUtils;

import com.chaquo.python.PyObject;
import com.chaquo.python.Python;
import com.chaquo.python.android.AndroidPlatform;
import com.github.tvbox.osc.base.App;
import com.github.tvbox.osc.util.LOG;
import com.github.tvbox.osc.util.UA;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * 内置 CPython 运行时（Chaquopy 插件装配，Python 3.11）。
 *
 * <p>TVBox 生态里的 Python 爬虫源（{@code "type": 3} 且 {@code api} 指向 {@code .py}）
 * 依赖真实的 requests / 标准库，脚本在 QuickJS 里跑不起来。运行时由
 * {@code com.chaquo.python} 插件在构建期打进 APK（libpython3.11.so + stdlib 的
 * .imy 归档 + pip 依赖），启动时 {@link Python#start} 直接用 zipimport 从 APK 读取，
 * 不再解压到私有目录。</p>
 *
 * <p>与之前手工集成相比，这里少了两件事：解压 stdlib/site-packages、加载自写的
 * JNI 桥。前者由 Chaquopy 用 .imy 归档直读解决，后者被 {@code PyObject.callAttr}
 * 取代。对外暴露的 API（call / proxy / release）与返回的 JSON 信封保持不变，
 * 所以 {@link PySpider} 不用改。</p>
 */
public final class NativePythonEngine {

    private static final String TAG = "PyRuntime";

    private static final Object INIT_LOCK = new Object();
    private static volatile Boolean nativeAvailable;
    private static volatile boolean runtimeReady;
    private static volatile PyObject bridge;
    private static final java.util.concurrent.atomic.AtomicBoolean WARM_STARTED =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /** 最近一次运行时初始化的总耗时（毫秒），诊断弹窗里显示，便于判断「慢在初始化还是慢在站点」。 */
    public static volatile long lastInitMillis = 0L;
    /**
     * 保留字段：Chaquopy 用 .imy 归档 zipimport 直读，不再解压资源，这个值恒为 0。
     * 留着是为了不让诊断弹窗的格式化代码改结构。
     */
    public static volatile long lastExtractMillis = 0L;

    private NativePythonEngine() {
    }

    /** 设备上是否带得动内置运行时（APK 里是否有 CPython 的 .so）。 */
    public static boolean isAvailable() {
        if (Python.isStarted()) return true;
        Boolean cached = nativeAvailable;
        if (cached != null) return cached;
        synchronized (INIT_LOCK) {
            if (nativeAvailable == null) {
                nativeAvailable = detectNativeRuntime();
            }
            return nativeAvailable;
        }
    }

    private static Boolean detectNativeRuntime() {
        try {
            Context ctx = App.getInstance();
            if (ctx == null) return Boolean.TRUE;
            File dir = new File(ctx.getApplicationInfo().nativeLibraryDir);
            File[] files = dir.listFiles();
            if (files == null) return Boolean.TRUE;
            for (File file : files) {
                String name = file.getName();
                if (name.startsWith("libpython3") && name.endsWith(".so")) return Boolean.TRUE;
            }
            return Boolean.FALSE;
        } catch (Throwable th) {
            // 取不到包信息时按可用处理：真不可用会在初始化时报错，不影响其它源
            return Boolean.TRUE;
        }
    }

    /** 运行时是否已完成初始化（设置页用来显示状态）。 */
    public static boolean isRuntimeReady() {
        return runtimeReady;
    }

    static byte[] utf8(String text) {
        return (text == null ? "" : text).getBytes(StandardCharsets.UTF_8);
    }

    static JSONObject parseEnvelope(byte[] raw) throws IOException {
        if (raw == null || raw.length == 0) throw new IOException("Python 运行时返回为空");
        try {
            return new JSONObject(new String(raw, StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IOException("Python 运行时返回了非法 JSON", e);
        }
    }

    /**
     * 后台预热运行时（CPython 初始化 + requests/shims 预导入）。
     *
     * <p>CPython 冷启动在 Android 上仍要几百毫秒到一秒，以前全压在该源第一次请求上，
     * 用户看到的就是「点进详情页半天不出海报」。App 启动后在后台先做掉，
     * 之后真正的调用基本不用等。失败不影响使用，首次调用会重新尝试。</p>
     */
    public static void warmUp(Context ctx) {
        if (ctx == null || !WARM_STARTED.compareAndSet(false, true)) return;
        if (!isAvailable()) return;
        final Context app = ctx.getApplicationContext();
        // 低内存设备（多为老电视盒子）别常驻几十 MB 解释器：宁可慢一点，也别把别的源挤崩
        try {
            android.app.ActivityManager am = (android.app.ActivityManager)
                    app.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null && am.isLowRamDevice()) return;
        } catch (Throwable ignored) {
        }
        Thread thread = new Thread(() -> {
            long started = SystemClock.elapsedRealtime();
            try {
                ensureRuntimeInitialized(app);
                LOG.i(TAG, "Python 运行时预热完成，耗时 "
                        + (SystemClock.elapsedRealtime() - started) + "ms");
            } catch (Throwable th) {
                LOG.i(TAG, "Python 运行时预热失败（不影响使用，首次调用会重试）：" + th);
            }
        }, "py-warmup");
        thread.setDaemon(true);
        // 比 UI 线程低一档：别和首屏抢 CPU
        thread.setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1));
        thread.start();
    }

    /**
     * 初始化 CPython 与 tvbox_bridge 模块。失败会抛 IOException，
     * 由 PySpider 转成「该源不可用」而不是让整页崩掉。
     */
    public static void ensureRuntimeInitialized(Context ctx) throws IOException {
        if (runtimeReady) return;
        synchronized (INIT_LOCK) {
            if (runtimeReady) return;
            if (!isAvailable()) {
                throw new IOException("设备上没有可用的内置 CPython 运行时（.so 未打包）");
            }
            long started = SystemClock.elapsedRealtime();
            try {
                if (!Python.isStarted()) {
                    Python.start(new AndroidPlatform(ctx.getApplicationContext()));
                }
                PyObject module = Python.getInstance().getModule("tvbox_bridge");
                // Android 上 tempfile 默认指向不可写目录，给 Python 一个 App 私有目录
                File home = new File(ctx.getCacheDir(), "py-tmp");
                //noinspection ResultOfMethodCallIgnored
                home.mkdirs();
                JSONObject cfg = parseEnvelope(
                        utf8(module.callAttr("configure", home.getAbsolutePath(), "").toString()));
                if (!cfg.optBoolean("ok", false)) {
                    throw new IOException("内置 Python 初始化失败："
                            + cfg.optString("error", "unknown"));
                }
                // 预热：把 requests / shims 的导入成本从「第一次 detailContent」挪到这里
                module.callAttr("warm_up");
                bridge = module;
                runtimeReady = true;
                lastExtractMillis = 0L;
                lastInitMillis = SystemClock.elapsedRealtime() - started;
                LOG.i(TAG, "Python 运行时就绪（Chaquopy " + cfg.optString("python")
                        + "），耗时 " + lastInitMillis + "ms");
            } catch (Throwable th) {
                bridge = null;
                if (th instanceof IOException) throw (IOException) th;
                throw new IOException("内置 Python 初始化失败：" + th, th);
            }
        }
    }

    private static PyObject requireBridge() throws IOException {
        if (!runtimeReady) throw new IOException("Python 运行时尚未初始化");
        PyObject module = bridge;
        if (module == null) {
            try {
                module = Python.getInstance().getModule("tvbox_bridge");
                bridge = module;
            } catch (Throwable th) {
                throw new IOException("取不到 tvbox_bridge 模块", th);
            }
        }
        return module;
    }

    private static byte[] errorEnvelope(String prefix, Throwable th) {
        JSONObject out = new JSONObject();
        try {
            String message = th == null ? "" : th.getMessage();
            String detail = th == null ? "" : th.getClass().getSimpleName();
            out.put("ok", false);
            out.put("error", prefix + (TextUtils.isEmpty(message) ? "：" + detail : "：" + message));
        } catch (Throwable ignored) {
        }
        return utf8(out.toString());
    }

    private static final OkHttpClient SCRIPT_CLIENT = new OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build();

    /** 抓取 .py 脚本源码；返回网页（说明被拦截或需要登录）时报错而不是把 HTML 当脚本执行。 */
    static String fetchScriptSource(String url) throws IOException {
        Request.Builder builder = new Request.Builder().url(url).get();
        builder.header("User-Agent", UA.randomOne());
        try (Response response = SCRIPT_CLIENT.newCall(builder.build()).execute()) {
            ResponseBody body = response.body();
            String code = body == null ? "" : body.string();
            if (!response.isSuccessful()) {
                throw new IOException("下载 Python 脚本失败：HTTP " + response.code());
            }
            if (code == null || code.trim().isEmpty()) throw new IOException("Python 脚本内容为空");
            String head = code.trim().toLowerCase(Locale.ROOT);
            if (head.startsWith("<!doctype") || head.startsWith("<html")) {
                throw new IOException("脚本地址返回了网页而不是 Python 脚本（可能被拦截或需要登录）");
            }
            return code;
        }
    }

    /** 脚本磁盘缓存有效期：6 小时。过期重新下载，下载失败继续用旧脚本。 */
    private static final long SCRIPT_TTL_MS = 6L * 60L * 60L * 1000L;
    /** 缓存命中也别完全不管更新：隔十分钟以上就在后台悄悄拉一次。 */
    private static final long SCRIPT_REFRESH_AFTER_MS = 10L * 60L * 1000L;

    private static final java.util.Set<String> SCRIPT_REFRESHING =
            java.util.Collections.newSetFromMap(
                    new java.util.concurrent.ConcurrentHashMap<String, Boolean>());
    private static final java.util.concurrent.ExecutorService SCRIPT_REFRESH_POOL =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "py-script-refresh");
                t.setDaemon(true);
                return t;
            });

    /**
     * 把脚本落到本地。
     *
     * <p>以前每次 init（切源、刷新订阅、重启后首次进入）都要重新下载一遍 .py：
     * 站点慢的时候光这一步就是一两秒，而且脚本作者改一次我们也拿不到更新感知。
     * 现在按 URL 缓存到 cacheDir，6 小时内直接用；命中时顺手在后台刷新，
     * 下次生效。下载失败时宁可继续用旧脚本，也不让源整个不可用。</p>
     */
    static String materializeScript(Context ctx, String siteKey, String api) throws IOException {
        if (api == null || api.trim().isEmpty()) throw new IOException("Python 源没有配置脚本地址");
        String target = api.trim();
        if (target.startsWith("file://")) {
            File local = new File(target.substring("file://".length()));
            if (local.isFile()) return local.getAbsolutePath();
            throw new IOException("Python 脚本文件不存在：" + local.getAbsolutePath());
        }
        if (target.startsWith("http://") || target.startsWith("https://")) {
            File dir = new File(ctx.getCacheDir(), "python-spiders/" + sha16(siteKey + ":" + target));
            dir.mkdirs();
            File file = new File(dir, "spider.py");
            long age = System.currentTimeMillis() - file.lastModified();
            if (file.isFile() && file.length() > 0 && age >= 0 && age < SCRIPT_TTL_MS) {
                if (age > SCRIPT_REFRESH_AFTER_MS) refreshScriptAsync(file, target);
                return file.getAbsolutePath();
            }
            try {
                String code = fetchScriptSource(target);
                writeScriptAtomically(file, code);
                return file.getAbsolutePath();
            } catch (IOException error) {
                if (file.isFile() && file.length() > 0) {
                    LOG.i(TAG, "脚本刷新失败，继续使用缓存版本：" + error.getMessage());
                    return file.getAbsolutePath();
                }
                throw error;
            }
        }
        File local = new File(target);
        if (local.isFile()) return local.getAbsolutePath();
        throw new IOException("无法定位 Python 脚本地址：" + target);
    }

    /** 缓存命中时后台静默更新脚本，失败不影响当前使用。 */
    private static void refreshScriptAsync(final File file, final String url) {
        if (!SCRIPT_REFRESHING.add(url)) return;
        try {
            SCRIPT_REFRESH_POOL.execute(() -> {
                try {
                    String code = fetchScriptSource(url);
                    writeScriptAtomically(file, code);
                } catch (Throwable ignored) {
                    // 站点抽风/断网时保留旧脚本，下次再试
                } finally {
                    SCRIPT_REFRESHING.remove(url);
                }
            });
        } catch (Throwable th) {
            SCRIPT_REFRESHING.remove(url);
        }
    }

    private static void writeScriptAtomically(File file, String code) throws IOException {
        byte[] bytes = code.getBytes(StandardCharsets.UTF_8);
        File tmp = new File(file.getParentFile(), "spider.py.tmp");
        writeBytes(tmp, bytes);
        if (!tmp.renameTo(file)) {
            // 个别文件系统不支持覆盖式 rename：退化成直接写
            writeBytes(file, bytes);
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    private static void writeBytes(File dst, byte[] data) throws IOException {
        dst.getParentFile().mkdirs();
        try (FileOutputStream fos = new FileOutputStream(dst)) {
            fos.write(data);
        }
    }

    private static String sha16(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < 8; i++) sb.append(String.format(Locale.ROOT, "%02x", digest[i] & 0xFF));
            return sb.toString();
        } catch (Exception ignored) {
            return Integer.toHexString(input.hashCode());
        }
    }

    static void release(String instanceKey) {
        if (!runtimeReady) return;
        try {
            PyObject module = bridge;
            if (module == null) return;
            module.callAttr("release_spider", instanceKey);
        } catch (Throwable ignored) {
        }
    }

    static byte[] call(String instanceKey, String scriptPath, String ext, String proxyBase,
                       String method, String argsJson) {
        try {
            PyObject module = requireBridge();
            Object result = module.callAttr("call_spider", instanceKey, scriptPath, ext,
                    proxyBase, method, argsJson);
            return utf8(result == null ? "" : result.toString());
        } catch (Throwable th) {
            return errorEnvelope("Python 调用失败", th);
        }
    }

    static byte[] proxy(String instanceKey, String paramsJson) {
        try {
            PyObject module = requireBridge();
            Object result = module.callAttr("call_proxy", instanceKey, paramsJson);
            return utf8(result == null ? "" : result.toString());
        } catch (Throwable th) {
            return errorEnvelope("Python 代理调用失败", th);
        }
    }
}
