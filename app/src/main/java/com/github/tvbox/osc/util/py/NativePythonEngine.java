package com.github.tvbox.osc.util.py;

import android.content.Context;
import android.os.Build;
import android.os.Process;
import android.text.TextUtils;
import android.util.Base64;

import com.github.tvbox.osc.util.LOG;
import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.util.OkGoHelper;
import com.github.tvbox.osc.util.UA;

import org.json.JSONObject;
import org.json.JSONArray;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import okhttp3.OkHttpClient;
import okhttp3.MediaType;
import okhttp3.RequestBody;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * 内置 CPython 3.11 运行时（JNI 桥 libtvbox_python.so + 官方 libpython3.11.so）。
 *
 * <p>TVBox 生态里的 Python 爬虫源（{@code "type": 3} 且 {@code api} 指向 {@code .py}）
 * 依赖真实的 requests / 标准库，脚本在 QuickJS 里跑不起来。这里把官方 Chaquo
 * CPython 3.11 目标库随 APK 一起打包，首次使用时把 stdlib / site-packages /
 * lib-dynload 解压到私有目录，再通过 {@link PySpider} 调用脚本的
 * homeContent / categoryContent / detailContent / searchContent / playerContent。</p>
 *
 * <p>首次初始化需要解压十几 MB 资源（几秒级），之后靠 .version 里的
 * 「运行时版本 + ABI」戳记跳过解压。</p>
 */
public final class NativePythonEngine {

    private static final String TAG = "PyRuntime";
    static final String ASSET_ROOT = "python-native";

    private static final Object INIT_LOCK = new Object();
    private static volatile Boolean nativeAvailable;
    private static volatile boolean runtimeReady;
    private static final java.util.concurrent.atomic.AtomicBoolean WARM_STARTED =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /** 最近一次运行时初始化的总耗时（毫秒），诊断弹窗里显示，便于判断「慢在初始化还是慢在站点」。 */
    public static volatile long lastInitMillis = 0L;
    /** 最近一次初始化里解压资源占用的时间（毫秒）。 */
    public static volatile long lastExtractMillis = 0L;

    private static native byte[] nativeInit(
            byte[] homeDir,
            byte[] stdlibZip,
            byte[] dynloadDir,
            byte[] siteDir,
            byte[] runnerDir,
            byte[] cacertPath);

    private static native byte[] nativeCall(
            byte[] siteKey,
            byte[] scriptPath,
            byte[] extJson,
            byte[] proxyBase,
            byte[] methodName,
            byte[] argsJson);

    private static native byte[] nativeProxy(byte[] siteKey, byte[] paramsJson);

    private static native void nativeRelease(byte[] siteKey);

    /** 单次 HTTP 响应体的上限：超过就报错，避免把几十 MB 的页面读进堆里 */
    private static final int MAX_HTTP_BODY = 16 * 1024 * 1024;

    /**
     * Python 侧 {@code _tvbox_net.request()} 的回调入口（由 libtvbox_python.so 用
     * CallStaticObjectMethod 调进来，见 python_bridge.c）。
     *
     * <p>入参/出参都是 JSON：
     * {@code {"m":"GET","u":"https://…","h":{…},"b":"<base64 body>","t":20,"r":true}}
     * → {@code {"s":200,"u":"<final url>","h":{…},"b":"<base64 body>"}}，失败给 {@code {"e":"…"}}。</p>
     *
     * <p>这样 .py 爬虫的请求走的是 App 自己的 OkHttp（UA / 证书 / DoH / Cookie 与
     * jar、js 爬虫完全一致），不再用 Python 的 requests + OpenSSL 直连 —— 那套
     * TLS 指纹和 UA 很容易被站点判定成爬虫。</p>
     */
    static byte[] nativeHttpBridge(byte[] requestJson) {
        JSONObject out = new JSONObject();
        try {
            JSONObject in = new JSONObject(new String(requestJson, StandardCharsets.UTF_8));
            String method = in.optString("m", "GET").toUpperCase(Locale.ROOT);
            String url = in.optString("u", "");
            if (TextUtils.isEmpty(url)) throw new IOException("empty url");
            int timeout = Math.max(5, in.optInt("t", 20));
            boolean follow = in.optBoolean("r", true);

            Request.Builder rb = new Request.Builder().url(url);
            String contentType = null;
            boolean hasUserAgent = false;
            JSONObject headers = in.optJSONObject("h");
            if (headers != null) {
                for (Iterator<String> it = headers.keys(); it.hasNext(); ) {
                    String name = it.next();
                    String value = headers.optString(name, "");
                    if (TextUtils.isEmpty(value)) continue;
                    if ("content-type".equalsIgnoreCase(name)) contentType = value;
                    if ("user-agent".equalsIgnoreCase(name)) hasUserAgent = true;
                    try {
                        rb.addHeader(name, value);
                    } catch (Throwable ignored) {
                        // 非法 header 名/值（脚本里偶尔出现）跳过，别让整个请求失败
                    }
                }
            }

            if (!hasUserAgent) {
                try {
                    rb.addHeader("User-Agent", ApiConfig.apiUserAgent());
                } catch (Throwable ignored) {
                }
            }

            byte[] payload = null;
            String bodyB64 = in.optString("b", "");
            if (!TextUtils.isEmpty(bodyB64)) {
                try {
                    payload = Base64.decode(bodyB64, Base64.NO_WRAP);
                } catch (Throwable ignored) {
                }
            }
            // OkHttp 不允许 GET/HEAD 带 body（脚本里极少见），这种情况按无 body 发
            if (payload != null && payload.length > 0
                    && !"GET".equals(method) && !"HEAD".equals(method)) {
                MediaType mt = MediaType.parse(
                        TextUtils.isEmpty(contentType) ? "application/octet-stream" : contentType);
                rb.method(method, RequestBody.create(mt, payload));
            } else {
                rb.method(method, null);
            }

            OkHttpClient base = OkGoHelper.getDefaultClient();
            OkHttpClient client = (base == null ? new OkHttpClient() : base).newBuilder()
                    .connectTimeout(timeout, TimeUnit.SECONDS)
                    .readTimeout(timeout, TimeUnit.SECONDS)
                    .followRedirects(follow)
                    .followSslRedirects(follow)
                    .build();

            Response resp = client.newCall(rb.build()).execute();
            try {
                out.put("s", resp.code());
                out.put("u", resp.request().url().toString());
                JSONObject h = new JSONObject();
                for (String name : resp.headers().names()) {
                    List<String> values = resp.headers(name);
                    h.put(name, values.size() == 1 ? values.get(0) : TextUtils.join("\n", values));
                }
                out.put("h", h);
                ResponseBody body = resp.body();
                if (body == null) {
                    out.put("b", "");
                } else {
                    long len = body.contentLength();
                    if (len > MAX_HTTP_BODY) throw new IOException("response too large: " + len);
                    byte[] bytes = body.bytes();
                    if (bytes.length > MAX_HTTP_BODY) throw new IOException("response too large");
                    out.put("b", Base64.encodeToString(bytes, Base64.NO_WRAP));
                }
            } finally {
                resp.close();
            }
        } catch (Throwable th) {
            try {
                String msg = th.getMessage();
                out.put("e", th.getClass().getSimpleName() + (TextUtils.isEmpty(msg) ? "" : ": " + msg));
            } catch (Throwable ignored) {
            }
        }
        return out.toString().getBytes(StandardCharsets.UTF_8);
    }

    private NativePythonEngine() {
    }

    /** 设备上是否带得动内置运行时（native 库能否加载）。 */
    public static boolean isAvailable() {
        Boolean cached = nativeAvailable;
        if (cached != null) return cached;
        synchronized (INIT_LOCK) {
            if (nativeAvailable == null) {
                try {
                    // 部分 target 包把 ssl/crypto/sqlite3 编成独立 so，存在就加载，缺了也不影响纯文本爬虫
                    for (String dep : new String[]{"crypto_python", "ssl_python", "sqlite3_python"}) {
                        try {
                            System.loadLibrary(dep);
                        } catch (Throwable ignored) {
                        }
                    }
                    System.loadLibrary("python3.11");
                    System.loadLibrary("tvbox_python");
                    nativeAvailable = Boolean.TRUE;
                } catch (Throwable error) {
                    LOG.e(TAG, error);
                    nativeAvailable = Boolean.FALSE;
                }
            }
            return nativeAvailable;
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
     * 运行时版本 + 进程 ABI + <b>应用 versionCode</b> 一起作为解压戳记。
     *
     * <p>{@code runtime-version.txt} 是手写常量，改了 {@code android_runner.py} /
     * {@code site-packages.zip} 却忘了改它，设备上就会一直跑旧运行时（症状：
     * 新加的诊断/修复毫无反应，弹窗内容和上一版一模一样）。把 versionCode 也纳入戳记后，
     * 每次升级 APK 都会重新解压一次（约 7MB，一次性），改 Python 侧代码不会再失效。</p>
     */
    static String cacheStamp(String runtimeVersion, String abi, long appVersionCode) {
        String ver = runtimeVersion == null ? "" : runtimeVersion.trim();
        String cleanAbi = abi == null ? "" : abi.trim();
        return ver + ":" + cleanAbi + ":v" + appVersionCode;
    }

    /** 当前安装包的 versionCode；取不到时返回 0（退化成只按运行时版本判断，不会崩） */
    private static long appVersionCode(Context ctx) {
        try {
            android.content.pm.PackageInfo info =
                    ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0);
            if (android.os.Build.VERSION.SDK_INT >= 28) return info.getLongVersionCode();
            return info.versionCode;
        } catch (Throwable th) {
            return 0L;
        }
    }

    private static boolean hasDynloadExtensions(File dynloadDir) {
        if (dynloadDir == null || !dynloadDir.isDirectory()) return false;
        File[] files = dynloadDir.listFiles();
        if (files == null) return false;
        for (File f : files) {
            if (f != null && f.isFile() && f.getName().endsWith(".so")) return true;
        }
        return false;
    }

    private static boolean needsRuntimeExtract(
            String currentStamp, String expectedStamp, File stdlibZip, File cacert,
            File runnerPy, File dynloadDir) {
        return expectedStamp == null
                || expectedStamp.isEmpty()
                || !expectedStamp.equals(currentStamp)
                || stdlibZip == null || !stdlibZip.isFile()
                || cacert == null || !cacert.isFile()
                || runnerPy == null || !runnerPy.isFile()
                || !hasDynloadExtensions(dynloadDir);
    }

    private static String chooseDynloadAbi(Context ctx) {
        boolean process64 = is64Bit();
        boolean hasArm64 = assetExists(ctx, ASSET_ROOT + "/lib-dynload-arm64-v8a.zip");
        boolean hasArm32 = assetExists(ctx, ASSET_ROOT + "/lib-dynload-armeabi-v7a.zip");
        return process64 && hasArm64 ? "arm64-v8a" : (!process64 && hasArm32 ? "armeabi-v7a" : (process64 ? "arm64-v8a" : "armeabi-v7a"));
    }

    private static boolean is64Bit() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) return Process.is64Bit();
        return Build.SUPPORTED_64_BIT_ABIS != null && Build.SUPPORTED_64_BIT_ABIS.length > 0;
    }

    private static boolean assetExists(Context ctx, String path) {
        try (InputStream ignored = ctx.getAssets().open(path)) {
            return true;
        } catch (IOException missing) {
            return false;
        }
    }

    /**
     * 后台预热运行时（解压 + CPython 初始化 + requests/shims 预导入）。
     *
     * <p>CPython 冷启动在 Android 上要好几秒，以前全压在该源第一次请求上，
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
            long started = android.os.SystemClock.elapsedRealtime();
            try {
                ensureRuntimeInitialized(app);
                LOG.i(TAG, "Python 运行时预热完成，耗时 "
                        + (android.os.SystemClock.elapsedRealtime() - started) + "ms");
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
     * 首次调用时解压运行时资源并初始化 CPython。失败会抛 IOException，
     * 由 PySpider 转成「该源不可用」而不是让整页崩掉。
     */
    public static void ensureRuntimeInitialized(Context ctx) throws IOException {
        if (runtimeReady) return;
        synchronized (INIT_LOCK) {
            if (runtimeReady) return;
            if (!isAvailable()) throw new IOException("设备上没有可用的内置 CPython 运行时（.so 未打包）");

            long tStart = android.os.SystemClock.elapsedRealtime();
            long tExtract = 0L;
            File root = new File(ctx.getFilesDir(), "python311");
            File versionFile = new File(root, ".version");
            String expectedVersion = readAssetText(ctx, ASSET_ROOT + "/runtime-version.txt").trim();
            String abi = chooseDynloadAbi(ctx);
            String expectedStamp = cacheStamp(expectedVersion, abi, appVersionCode(ctx));
            String currentStamp = versionFile.isFile() ? readFileText(versionFile).trim() : "";

            File stdlibZip = new File(root, "stdlib-pyc.zip");
            File siteDir = new File(root, "site-packages");
            File dynloadDir = new File(root, "lib-dynload");
            File runnerDir = new File(root, "runner");
            File runnerPy = new File(runnerDir, "android_runner.py");
            File cacert = new File(siteDir, "certifi/cacert.pem");

            if (needsRuntimeExtract(currentStamp, expectedStamp, stdlibZip, cacert, runnerPy, dynloadDir)) {
                LOG.i(TAG, "解压 Python 运行时 (" + abi + ", " + expectedVersion
                        + ", 戳记 " + expectedStamp + ")");
                makeWritableRecursive(root);
                deleteRecursive(root);
                root.mkdirs();
                copyAssetToFile(ctx, ASSET_ROOT + "/stdlib-pyc.zip", stdlibZip);
                extractAssetZip(ctx, ASSET_ROOT + "/site-packages.zip", siteDir);
                extractAssetZip(ctx, ASSET_ROOT + "/lib-dynload-" + abi + ".zip", dynloadDir);
                copyAssetToFile(ctx, ASSET_ROOT + "/android_runner.py", runnerPy);
                copyAssetToFile(ctx, ASSET_ROOT + "/base/spider.py", new File(runnerDir, "base/spider.py"));
                File baseInit = new File(runnerDir, "base/__init__.py");
                if (!baseInit.exists()) {
                    baseInit.getParentFile().mkdirs();
                    writeBytes(baseInit, new byte[0]);
                }
                writeBytes(versionFile, expectedStamp.getBytes(StandardCharsets.UTF_8));
                tExtract = android.os.SystemClock.elapsedRealtime() - tStart;
                LOG.i(TAG, "运行时解压完成，耗时 " + tExtract + "ms");
            }
            hardenDynloadPermissions(dynloadDir);

            byte[] initResult =
                    nativeInit(
                            utf8(root.getAbsolutePath()),
                            utf8(stdlibZip.getAbsolutePath()),
                            utf8(dynloadDir.getAbsolutePath()),
                            utf8(siteDir.getAbsolutePath()),
                            utf8(runnerDir.getAbsolutePath()),
                            utf8(cacert.getAbsolutePath()));
            JSONObject status = parseEnvelope(initResult);
            if (!status.optBoolean("ok", false)) {
                throw new IOException("内置 Python 初始化失败：" + status.optString("error", "unknown"));
            }
            runtimeReady = true;
            lastExtractMillis = tExtract;
            lastInitMillis = android.os.SystemClock.elapsedRealtime() - tStart;
            LOG.i(TAG, "Python 运行时就绪，总耗时 " + lastInitMillis
                    + "ms（其中解压 " + tExtract + "ms）");
        }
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

    private static String readAssetText(Context ctx, String assetPath) throws IOException {
        try (InputStream in = ctx.getAssets().open(assetPath)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(256);
            byte[] buf = new byte[1024];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static String readFileText(File file) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(256);
            byte[] buf = new byte[1024];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static void copyAssetToFile(Context ctx, String assetPath, File dst) throws IOException {
        dst.getParentFile().mkdirs();
        try (InputStream in = ctx.getAssets().open(assetPath);
             FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        }
    }

    private static void extractAssetZip(Context ctx, String assetPath, File dstDir) throws IOException {
        dstDir.mkdirs();
        String canonicalRoot = dstDir.getCanonicalPath() + File.separator;
        try (InputStream in = ctx.getAssets().open(assetPath);
             ZipInputStream zis = new ZipInputStream(in)) {
            byte[] buf = new byte[65536];
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                File outFile = new File(dstDir, entry.getName());
                if (!outFile.getCanonicalPath().startsWith(canonicalRoot)) {
                    throw new IOException("压缩包里有越界路径：" + entry.getName());
                }
                outFile.getParentFile().mkdirs();
                try (FileOutputStream fos = new FileOutputStream(outFile)) {
                    int n;
                    while ((n = zis.read(buf)) != -1) fos.write(buf, 0, n);
                }
                zis.closeEntry();
            }
        }
    }

    /** lib-dynload 的 .so 必须可读可执行（Android 16 的 DCL 限制）。 */
    private static void hardenDynloadPermissions(File dynloadDir) {
        if (dynloadDir == null || !dynloadDir.isDirectory()) return;
        File[] files = dynloadDir.listFiles();
        if (files != null) {
            for (File f : files) {
                if (f == null || !f.isFile() || !f.getName().endsWith(".so")) continue;
                try {
                    f.setReadable(true, false);
                    f.setExecutable(true, false);
                    f.setReadOnly();
                } catch (Throwable ignored) {
                }
            }
        }
        try {
            dynloadDir.setReadable(true, false);
            dynloadDir.setExecutable(true, false);
        } catch (Throwable ignored) {
        }
    }

    private static void makeWritableRecursive(File file) {
        if (file == null || !file.exists()) return;
        try {
            file.setWritable(true, true);
        } catch (Throwable ignored) {
        }
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) makeWritableRecursive(child);
            }
        }
    }

    private static void writeBytes(File dst, byte[] data) throws IOException {
        dst.getParentFile().mkdirs();
        try (FileOutputStream fos = new FileOutputStream(dst)) {
            fos.write(data);
        }
    }

    private static void deleteRecursive(File file) {
        if (file == null || !file.exists()) return;
        if (file.isDirectory()) {
            File[] children = file.listFiles();
            if (children != null) {
                for (File child : children) deleteRecursive(child);
            }
        }
        file.delete();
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
            nativeRelease(utf8(instanceKey));
        } catch (Throwable ignored) {
        }
    }

    static byte[] call(String instanceKey, String scriptPath, String ext, String proxyBase,
                       String method, String argsJson) {
        return nativeCall(utf8(instanceKey), utf8(scriptPath), utf8(ext), utf8(proxyBase),
                utf8(method), utf8(argsJson));
    }

    static byte[] proxy(String instanceKey, String paramsJson) {
        return nativeProxy(utf8(instanceKey), utf8(paramsJson));
    }

}
