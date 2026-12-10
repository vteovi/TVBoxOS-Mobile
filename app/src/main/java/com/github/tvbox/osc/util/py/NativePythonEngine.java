package com.github.tvbox.osc.util.py;

import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;

import com.chaquo.python.PyObject;
import com.chaquo.python.Python;
import com.chaquo.python.android.AndroidPlatform;
import com.github.tvbox.osc.util.LOG;
import com.github.tvbox.osc.util.UA;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * 内置 CPython 运行时（Chaquopy 插件装配，Python 3.8，对齐 fongmi/catvod 源生态）。
 *
 * <p>TVBox 生态里的 Python 爬虫源（{@code "type": 3} 且 {@code api} 指向 {@code .py}）
 * 依赖真实的 requests / 标准库，脚本在 QuickJS 里跑不起来。运行时由
 * {@code com.chaquo.python} 插件在构建期打进 APK（libpython3.8.so + stdlib 的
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

    /**
     * 最近一次初始化失败的原因（空字符串表示没失败过）。
     *
     * <p>Chaquopy 的 Python.start 一旦失败会打上「不可重试」标记，之后所有调用都报
     * 「Python startup previously failed」，真正的原因只出现在第一次。所以这里把
     * 第一次的原始异常留下来，设置页和爬虫加载失败提示都用它，不用让用户去抓 logcat。</p>
     */
    public static volatile String lastError = "";

    private NativePythonEngine() {
    }

    /** 设备上是否带得动内置运行时。 */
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

    /**
     * 判断 APK 里是否带了 CPython。
     *
     * <p>不能用 {@code nativeLibraryDir} 列举 so 来判断：AGP 8 默认
     * {@code extractNativeLibs=false}，so 是直接从 APK 映射的，那个目录可能是空的，
     * 会误判成「没打包」而把所有 Python 源挡在外面。这里只按设备 ABI 判断，
     * 真的加载不了会在 {@link Python#start} 时报出具体原因。</p>
     */
    private static Boolean detectNativeRuntime() {
        try {
            String[] abis = Build.SUPPORTED_ABIS;
            if (abis != null) {
                for (String abi : abis) {
                    if ("arm64-v8a".equals(abi) || "armeabi-v7a".equals(abi)) return Boolean.TRUE;
                }
                return Boolean.FALSE;
            }
        } catch (Throwable ignored) {
        }
        // 取不到 ABI 信息时按可用处理：真不可用会在初始化时报错，不影响其它源
        return Boolean.TRUE;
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
                throw remember(new IOException("设备上没有可用的内置 CPython 运行时（ABI 不在打包范围）"));
            }
            long started = SystemClock.elapsedRealtime();
            try {
                startPython(ctx);
                PyObject module = Python.getInstance().getModule("tvbox_bridge");
                // Android 上 tempfile 默认指向不可写目录，给 Python 一个 App 私有目录
                File home = new File(ctx.getCacheDir(), "py-tmp");
                //noinspection ResultOfMethodCallIgnored
                home.mkdirs();
                String cacert = extractCacert(ctx, home);
                JSONObject cfg = parseEnvelope(utf8(
                        module.callAttr("configure", home.getAbsolutePath(), cacert).toString()));
                if (!cfg.optBoolean("ok", false)) {
                    throw new IOException("内置 Python 初始化失败："
                            + cfg.optString("error", "unknown"));
                }
                // 预热：把 requests / shims 的导入成本从「第一次 detailContent」挪到这里。
                // 预热只是优化，失败不该让整个运行时判死（之前这里会把源直接干掉）。
                try {
                    module.callAttr("warm_up");
                } catch (Throwable warmError) {
                    LOG.i(TAG, "Python 预热导入失败（不影响后续调用）：" + describe(warmError));
                }
                bridge = module;
                runtimeReady = true;
                lastExtractMillis = 0L;
                lastInitMillis = SystemClock.elapsedRealtime() - started;
                lastError = "";
                LOG.i(TAG, "Python 运行时就绪（Chaquopy " + cfg.optString("python")
                        + "），耗时 " + lastInitMillis + "ms");
            } catch (Throwable th) {
                bridge = null;
                throw remember(th instanceof IOException
                        ? (IOException) th
                        : new IOException("内置 Python 初始化失败：" + describe(th), th));
            }
        }
    }

    /**
     * 启动 CPython。
     *
     * <p>统一在**主线程**做 {@code Python.start}：Chaquopy 的 AndroidPlatform 初始化
     * 会碰 AssetManager / Looper，主线程是最稳的路径；而且它一旦失败会被打上
     * 「不可重试」标记，不能拿后台线程去赌。调用方在别的线程时切过去等它做完再回来。</p>
     */
    private static void startPython(Context ctx) throws IOException {
        if (Python.isStarted()) return;
        final Context app = ctx.getApplicationContext();
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try {
                Python.start(new AndroidPlatform(app));
            } catch (Throwable th) {
                throw new IOException("Python 运行时启动失败：" + describe(th), th);
            }
            return;
        }
        final Object lock = new Object();
        final Throwable[] error = new Throwable[1];
        final boolean[] done = new boolean[1];
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                if (!Python.isStarted()) Python.start(new AndroidPlatform(app));
            } catch (Throwable th) {
                error[0] = th;
            } finally {
                synchronized (lock) {
                    done[0] = true;
                    lock.notifyAll();
                }
            }
        });
        synchronized (lock) {
            long deadline = SystemClock.elapsedRealtime() + 15_000L;
            while (!done[0]) {
                long left = deadline - SystemClock.elapsedRealtime();
                if (left <= 0) throw new IOException("Python 运行时启动超时（主线程 15s 未完成）");
                try {
                    lock.wait(Math.min(left, 200L));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Python 运行时启动被中断", interrupted);
                }
            }
        }
        if (error[0] != null) {
            throw new IOException("Python 运行时启动失败：" + describe(error[0]), error[0]);
        }
    }

    /**
     * 把 Chaquopy 自带的 CA 包复制到可读的真实路径再交给 Python。
     *
     * <p>Chaquopy 把 {@code cacert.pem} 放在 assets 里，Python 侧的 certifi 在 .imy 归档
     * 里，{@code os.path.isfile(certifi.where())} 会为 false，结果 requests 拿不到根证书，
     * 所有 https 请求都会 SSLCertVerificationError。复制一份出来给 ssl 用最稳。</p>
     */
    private static String extractCacert(Context ctx, File home) {
        File target = new File(home, "cacert.pem");
        try (InputStream in = ctx.getAssets().open("chaquopy/cacert.pem")) {
            byte[] data = readAll(in);
            if (data.length == 0) return "";
            if (target.isFile() && target.length() == data.length) return target.getAbsolutePath();
            try (FileOutputStream out = new FileOutputStream(target)) {
                out.write(data);
            }
            return target.getAbsolutePath();
        } catch (Throwable th) {
            LOG.i(TAG, "导出 CA 证书失败（改用系统默认）：" + describe(th));
            return "";
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int read;
        while ((read = in.read(chunk)) > 0) buffer.write(chunk, 0, read);
        return buffer.toByteArray();
    }

    /** 记录首次失败原因并落一份到外部目录，方便用户直接把文件发出来。 */
    private static IOException remember(IOException error) {
        if (TextUtils.isEmpty(lastError)) lastError = describe(error);
        LOG.i(TAG, "Python 运行时初始化失败：" + lastError);
        return error;
    }

    private static String describe(Throwable th) {
        if (th == null) return "unknown";
        StringBuilder sb = new StringBuilder();
        Throwable cursor = th;
        int depth = 0;
        while (cursor != null && depth < 4) {
            if (depth > 0) sb.append(" <- ");
            String message = cursor.getMessage();
            sb.append(cursor.getClass().getSimpleName());
            if (!TextUtils.isEmpty(message)) sb.append(": ").append(message);
            cursor = cursor.getCause();
            depth++;
        }
        return sb.toString();
    }

    /** 运行时自检：给设置页用，返回一行可读状态（含失败原因）。 */
    public static String selfCheck(Context ctx) {
        if (!isAvailable()) return "设备 ABI 不在打包范围（只带 arm64-v8a / armeabi-v7a）";
        try {
            ensureRuntimeInitialized(ctx);
            PyObject module = requireBridge();
            Object info = module.callAttr("info");
            return info == null ? "已就绪" : info.toString();
        } catch (Throwable th) {
            String detail = describe(th);
            if (!TextUtils.isEmpty(lastError) && !lastError.contains(detail)) {
                detail = lastError + " | " + detail;
            }
            return "不可用：" + detail;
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
            String detail = describe(th);
            out.put("ok", false);
            out.put("error", prefix + (TextUtils.isEmpty(detail) ? "" : "：" + detail));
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

    /**
     * 不校验证书的脚本下载客户端。
     *
     * <p>fongmi 那边下 .py 用的是 {@code requests.get(url, verify=False)}，所以
     * 证书过期、自签、证书链不全的源站照样能拉到脚本。我们之前一律按系统证书校验，
     * 这类地址直接 IOException，表现就是「这个 Python 源识别不了」——连脚本都没下来。
     * 正常请求失败时用这个再试一次。</p>
     */
    private static volatile OkHttpClient SCRIPT_CLIENT_INSECURE;

    /** 脚本下载用的 trust-all manager（OkHttp 的 sslSocketFactory 第二个参数必须是它）。 */
    private static final javax.net.ssl.X509TrustManager SCRIPT_TRUST_ALL =
            new javax.net.ssl.X509TrustManager() {
                @Override
                public void checkClientTrusted(java.security.cert.X509Certificate[] chain, String authType) {
                }

                @Override
                public void checkServerTrusted(java.security.cert.X509Certificate[] chain, String authType) {
                }

                @Override
                public java.security.cert.X509Certificate[] getAcceptedIssuers() {
                    return new java.security.cert.X509Certificate[0];
                }
            };

    private static OkHttpClient insecureScriptClient() {
        OkHttpClient client = SCRIPT_CLIENT_INSECURE;
        if (client != null) return client;
        synchronized (NativePythonEngine.class) {
            if (SCRIPT_CLIENT_INSECURE == null) {
                javax.net.ssl.SSLSocketFactory factory;
                try {
                    javax.net.ssl.SSLContext ctx = javax.net.ssl.SSLContext.getInstance("TLS");
                    ctx.init(null, new javax.net.ssl.TrustManager[]{SCRIPT_TRUST_ALL},
                            new java.security.SecureRandom());
                    factory = ctx.getSocketFactory();
                } catch (Throwable th) {
                    factory = (javax.net.ssl.SSLSocketFactory) javax.net.ssl.SSLSocketFactory.getDefault();
                }
                SCRIPT_CLIENT_INSECURE = SCRIPT_CLIENT.newBuilder()
                        .sslSocketFactory(factory, SCRIPT_TRUST_ALL)
                        .hostnameVerifier((hostname, session) -> true)
                        .build();
            }
            return SCRIPT_CLIENT_INSECURE;
        }
    }

    /** 抓取 .py 脚本源码；返回网页（说明被拦截或需要登录）时报错而不是把 HTML 当脚本执行。 */
    static String fetchScriptSource(String url) throws IOException {
        try {
            return fetchScriptSource(url, SCRIPT_CLIENT);
        } catch (IOException first) {
            // 证书类问题（过期/自签/链不全）在盗版源站上极常见，跳过校验再试一次。
            // 已经拿到 HTTP 响应体的情况不重试：那是站点内容问题，重试没意义。
            if (!(first.getCause() instanceof java.security.cert.CertificateException)
                    && !(first.getCause() instanceof javax.net.ssl.SSLHandshakeException)
                    && !(first.getCause() instanceof javax.net.ssl.SSLException)) {
                throw first;
            }
            LOG.i(TAG, "脚本地址证书校验失败，跳过校验重试：" + first.getMessage());
            return fetchScriptSource(url, insecureScriptClient());
        }
    }

    private static String fetchScriptSource(String url, OkHttpClient client) throws IOException {
        Request.Builder builder = new Request.Builder().url(url).get();
        builder.header("User-Agent", UA.randomOne());
        try (Response response = client.newCall(builder.build()).execute()) {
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
            //noinspection ResultOfMethodCallIgnored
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
        //noinspection ResultOfMethodCallIgnored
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
