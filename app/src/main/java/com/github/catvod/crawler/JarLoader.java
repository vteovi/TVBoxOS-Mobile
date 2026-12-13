package com.github.catvod.crawler;

import android.content.Context;
import android.os.Build;
import android.util.Log;

import com.github.tvbox.osc.base.App;
import com.github.tvbox.osc.util.JarDownloader;
import com.github.tvbox.osc.util.LOG;
import com.github.tvbox.osc.util.MD5;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import dalvik.system.BaseDexClassLoader;
import dalvik.system.DexClassLoader;
import dalvik.system.InMemoryDexClassLoader;

public class JarLoader {
    private ConcurrentHashMap<String, BaseDexClassLoader> classLoaders = new ConcurrentHashMap<>();
    /** 已确认不含 com.github.catvod.spider.Init 的 jar（按绝对路径），避免后续重复白等 */
    private final ConcurrentHashMap<String, Boolean> noInitJars = new ConcurrentHashMap<>();
    private ConcurrentHashMap<String, Method> proxyMethods = new ConcurrentHashMap<>();
    private ConcurrentHashMap<String, Spider> spiders = new ConcurrentHashMap<>();
    /** 源级 jar 首次取数据时最多等多久（首页分栏等待上限 25 秒，别把预算吃光） */
    private static final long JAR_SYNC_WAIT_MS = 12_000L;
    /** 轻提示去重 */
    private static String lastHint = "";
    private static long lastHintAt = 0;
    /** 已经在等后台下载的 jar（按 jarKey），避免同一个源反复挂回调 */
    private final java.util.Set<String> watchingJars = java.util.Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private volatile String recentJarKey = "";
    /** 类加载器整表替换的锁：加载可以并发触发，但真正替换必须串行 */
    private final Object loadLock = new Object();

    /** 加载序号：并发加载时只有"最新发起"的那一次允许落地，避免旧任务晚到覆盖新配置 */
    private final java.util.concurrent.atomic.AtomicLong issuedSeq =
            new java.util.concurrent.atomic.AtomicLong();
    private long committedSeq = 0;

    /**
     * 不要在主线程调用我
     *
     * @param cache
     */
    public boolean load(String cache) {
        return load(cache, "main");
    }

    /**
     * 按指定 key 注册类加载器。
     *
     * <p>之前不论加载的是哪个 jar，都固定注册成 "main"。而 {@link #getSpider} 在源带 jar 时
     * 算出来的 key 是 {@code MD5.string2MD5(jarUrl)}，永远命中不了这条已注册的记录，
     * 于是退回到 {@link #loadJarInternal} 用完全不同的文件名重新下载一遍同一个 jar。
     *
     * <p>老机型/弱网下这一遍下载会超过首页分栏 15 秒的超时，超时后线程被打断，
     * 写一半的 jar 留在磁盘上，下次启动校验不过再下 —— 恶性循环，
     * 表现就是首页永远只有「主页」一个标签，下面什么都取不到。
     *
     * <p>用 jarKey 注册后，getSpider 直接命中内存里已经加载好的类加载器，不再重复下载。
     */
    /**
     * 加载（替换）当前生效的 jar。
     *
     * <p>这里是「整表替换」：spiders / proxyMethods / classLoaders 会全部清空再重建。
     * 现在 jar 下载和加载可能并发（切源快、上一份还没加载完就切下一份），
     * 两个加载交错执行会把对方刚注册好的类加载器清掉，
     * 表现就是「刚加载成功，取数据又变成空」。所以这一段必须串行。
     *
     * <p>只锁 dex 加载，不锁网络下载：下载仍在各自线程里并行，只是排队等这一步。
     */
    public boolean load(String cache, String key) {
        return load(cache, key, 0L);
    }

    /** 由调用方在"发起一次订阅加载"时取一个递增序号，用来识别过期的加载结果 */
    public long issueLoadSeq() {
        return issuedSeq.incrementAndGet();
    }

    /**
     * @param seq 加载序号，0 表示无条件落地；非 0 时，若已经有更新的加载落地过，
     *            本次结果直接忽略（不清表、不注册），避免切源时旧任务把新配置顶掉。
     */
    public boolean load(String cache, String key, long seq) {
        synchronized (loadLock) {
            if (seq > 0 && seq < committedSeq) {
                System.out.println("自定义爬虫代码加载已过期，忽略: " + seq + " < " + committedSeq);
                return true;
            }
            if (seq > 0) committedSeq = seq;
            spiders.clear();
            recentJarKey = key;
            proxyMethods.clear();
            classLoaders.clear();
            boolean ok = loadClassLoader(cache, key);
            if (ok && !"main".equals(key)) {
                // 源的 jar 字段为空时 getSpider 会走 "main" 分支，这里一并注册，两边都能命中
                BaseDexClassLoader loader = classLoaders.get(key);
                if (loader != null) {
                    classLoaders.put("main", loader);
                }
            }
            return ok;
        }
    }

    /**
     * 指定的 jar key 是否已经注册过类加载器（“main” 即当前订阅的全局蜘蛛）。
     * 首页用它判断蜘蛛是否就绪，就绪前不要发列表请求，否则拿到的是 SpiderNull。
     */
    public boolean hasLoader(String key) {
        return key != null && classLoaders.containsKey(key);
    }

    private boolean loadClassLoader(String jar, String key) {
        // 与 load() 共用同一把锁（可重入），保证类加载器表的读写不会交错
        synchronized (loadLock) {
            return doLoadClassLoader(jar, key);
        }
    }

    private boolean doLoadClassLoader(String jar, String key) {
        boolean success = false;
        try {
            File cacheDir = new File(App.getInstance().getCacheDir().getAbsolutePath() + "/catvod_csp");
            if (!cacheDir.exists())
                cacheDir.mkdirs();
            BaseDexClassLoader classLoader = createClassLoader(jar, cacheDir);
            // 先把本地代理端口写进 jar 里的 com.github.catvod.Proxy(默认 -1)。
            // 这一步漏了, spider 拼出的 m3u8 代理地址就是 http://127.0.0.1:-1/proxy?...,
            // 播放器连不上, 表现是"能搜到剧但点了播不了"。
            bindProxyPort(classLoader);

            // 第一步: 只要能把 Init 类加载出来, 就说明 jar/dex 本身是完好的, 订阅即视为可用。
            // 这是判断"订阅能不能用"的唯一标准。
            // 原实现必须在下面的 Init.init() 也成功后才算成功, 导致 Init 里任何一个非致命
            // 错误(最典型的是 GoProxy 等原生库运行时下载失败)都会把**整份订阅**判死:
            // 类加载器不注册 -> 所有源取不到 -> 首页只剩"主页"并弹"更新订阅失败"。
            Class classInit = null;
            // make force wait here, some device async dex load
            // 但「没有 Init 类」的 jar 没必要等满 10 秒：源级 jar 常常只有自己的 spider 类，
            // 每个源白等 10 秒会让首页/搜索整体卡死。已确认没有 Init 的 jar 记下来，后续直接跳过。
            if (!noInitJars.containsKey(jar)) {
                int count = 0;
                do {
                    try {
                        classInit = classLoader.loadClass("com.github.catvod.spider.Init");
                    } catch (Throwable th) {
                        // 找不到 Init 是正常情况，不打印堆栈（否则日志刷屏）
                        classInit = null;
                    }
                    if (classInit == null) {
                        try {
                            Thread.sleep(200);
                        } catch (InterruptedException ignored) {
                        }
                    }
                    count++;
                } while (classInit == null && count < 10);
                if (classInit == null) noInitJars.put(jar, Boolean.TRUE);
            }

            if (classInit == null) {
                // 原实现到这里直接 return false，classLoader 不注册 -> 该 jar 的所有源都拿不到实例，
                // 界面上就是「源有名字、点进去没数据」。但很多源级 jar 本来就没有
                // com.github.catvod.spider.Init（只有自己的 spider 类），fongmi 那边也是
                // 加载不到 Init 就只打日志、照样把 DexClassLoader 存下来用。
                // 真正的损坏（dex 打不开）在 createClassLoader 那步就已经抛异常了，这里不再重复判死。
                LOG.e("JarLoader", "jar 内没有 com.github.catvod.spider.Init: " + jar + "（仍按可用处理）");
            } else {
                // 第二步: 调用 Init.init()。失败只代表依赖它的个别源不可用, 不影响整份订阅。
                try {
                    Method method = classInit.getMethod("init", Context.class);
                    method.invoke(null, App.getInstance());
                } catch (Throwable th) {
                    LOG.e("JarLoader", "jar Init.init() 失败(仅影响依赖它的源): " + th);
                }
                // Init 里可能重新初始化了 Proxy, 再写一次端口(幂等)
                bindProxyPort(classLoader);
            }

            success = true;
            classLoaders.put(key, classLoader);
            LOG.i("JarLoader", "自定义爬虫代码加载成功: key=" + key + " jar=" + jar);

            // 第三步: Proxy 为可选能力, 没有也不影响其它源
            try {
                Class proxy = classLoader.loadClass("com.github.catvod.spider.Proxy");
                Method mth = proxy.getMethod("proxy", Map.class);
                proxyMethods.put(key, mth);
            } catch (Throwable th) {

            }
        } catch (Throwable th) {
            JarFailReporter.report("Java 源加载失败：jar 解析/dex 加载出错",
                    "jar=" + jar
                            + "\nkey=" + key
                            + "\n异常=" + th
                            + "\n栈=" + Log.getStackTraceString(th));
        }
        return success;
    }

    /**
     * 把宿主本地服务的真实端口写进 {@code com.github.catvod.Proxy}。
     * 宿主持有同名类时 loadClass 命中的就是宿主那份，jar 自带一份时也能写中，
     * 两种情况都能避免 spider 拼出 {@code 127.0.0.1:-1} 的地址。
     */
    private void bindProxyPort(BaseDexClassLoader loader) {
        try {
            Class<?> clazz = loader.loadClass("com.github.catvod.Proxy");
            clazz.getMethod("set", int.class).invoke(null, com.github.tvbox.osc.server.RemoteServer.serverPort);
        } catch (Throwable ignored) {
        }
    }

    /** Android 14(API 34) 起, 系统禁止 DexClassLoader 加载"可写目录"里的 dex。 */
    private static final int SDK_ANDROID_14 = 34;

    /**
     * 构建加载 csp.jar 的类加载器。
     *
     * <p>Android 14 以下: 沿用传统 DexClassLoader。它在加载 jar 时会在 DexPathList 里建好 ZipFile,
     * 所以 {@code getResourceAsStream("assets/ftyguard_*.so")} 这类"读 jar 内资源"的调用是通的。
     * csp.jar 里的 {@code com.github.catvod.spider.DexNative} 正是靠这条路径取出自带的 native 库,
     * 破坏它就会连带弄挂所有继承 BaseSpiderGuard 的源(首页分类集体消失、只剩"主页")。
     *
     * <p>Android 14 及以上: 只允许从内存加载 dex(InMemoryDexClassLoader, final 不可继承),
     * 那就把 {@link JarResourceClassLoader} 挂成它的 parent, 用"父加载器补资源"的方式
     * 同时兼顾 dex 与 jar 内资源两种访问。
     */
    public static BaseDexClassLoader createClassLoader(String jar, File optDir) throws Throwable {
        if (Build.VERSION.SDK_INT >= SDK_ANDROID_14) {
            try {
                ByteBuffer[] buffers = readDexBuffers(jar);
                if (buffers != null && buffers.length > 0) {
                    // 关键: 用"能从 jar 里读资源"的加载器当 parent。
                    // InMemoryDexClassLoader 自己找不到 jar 里的 assets/*.so,
                    // 但 ClassLoader 的资源查找会逐级向上问父加载器, 于是能命中。
                    ClassLoader resourceParent =
                            new JarResourceClassLoader(new File(jar), App.getInstance().getClassLoader());
                    return new InMemoryDexClassLoader(buffers, resourceParent);
                }
            } catch (Throwable th) {
                th.printStackTrace();
            }
        }
        try {
            new File(jar).setReadOnly();
        } catch (Throwable ignored) {
        }
        return new DexClassLoader(jar, optDir.getAbsolutePath(), null, App.getInstance().getClassLoader());
    }

    /**
     * 从 jar/zip(或裸 dex) 中读出所有 classes*.dex, 转成直接内存 ByteBuffer。
     *
     * <p>内存是这条路的硬约束：Android 14 起必须用 InMemoryDexClassLoader，dex 只能整个放在
     * 直接内存里。原来「ByteArrayOutputStream 读成 byte[] → 再 allocateDirect 复制一份」的写法，
     * 30MB 的 dex 峰值要 90MB 左右（扩容时旧数组和新数组还同时在堆上），
     * 堆只剩几十 MB 的机型会直接 {@code OutOfMemoryError: Failed to allocate ...}。
     * 现在裸 dex 用文件映射、zip 里的 dex 按 entry 大小一次分配、边读边写，峰值只留一份。</p>
     */
    private static ByteBuffer[] readDexBuffers(String jarPath) throws Throwable {
        File file = new File(jarPath);
        byte[] head = new byte[4];
        FileInputStream fis = new FileInputStream(file);
        int n = fis.read(head);
        fis.close();
        // 裸 dex 文件, 魔数为 "dex\n": 直接映射, 既不占 Java 堆也不复制
        if (n == 4 && head[0] == 'd' && head[1] == 'e' && head[2] == 'x' && head[3] == '\n') {
            return new ByteBuffer[]{mapReadOnly(file)};
        }
        ZipFile zip = new ZipFile(file);
        try {
            ArrayList<String> names = new ArrayList<>();
            Enumeration<? extends ZipEntry> entries = zip.entries();
            while (entries.hasMoreElements()) {
                ZipEntry entry = entries.nextElement();
                String name = entry.getName();
                if (!entry.isDirectory() && name.endsWith(".dex") && name.indexOf('/') < 0) {
                    names.add(name);
                }
            }
            Collections.sort(names);
            if (names.isEmpty()) {
                return null;
            }
            ByteBuffer[] buffers = new ByteBuffer[names.size()];
            for (int i = 0; i < names.size(); i++) {
                ZipEntry entry = zip.getEntry(names.get(i));
                buffers[i] = readEntryToDirect(zip.getInputStream(entry), entry.getSize());
            }
            return buffers;
        } finally {
            zip.close();
        }
    }

    /** 裸 dex：文件映射成只读 ByteBuffer，零拷贝 */
    private static ByteBuffer mapReadOnly(File file) throws Throwable {
        FileInputStream in = new FileInputStream(file);
        try {
            FileChannel channel = in.getChannel();
            return channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size());
        } finally {
            in.close();
        }
    }

    /**
     * 把一个 zip entry 直接读进 direct ByteBuffer。
     *
     * <p>按 entry 的 uncompressed size 一次分配好再流式写入，避免可增长缓冲的反复扩容
     * 和「byte[] + direct」两份同时存在。size 未知（少数 zip 不写该字段）时退回老办法。</p>
     */
    private static ByteBuffer readEntryToDirect(InputStream is, long size) throws Throwable {
        if (size <= 0 || size > Integer.MAX_VALUE) {
            return toDirectBuffer(readAll(is));
        }
        ByteBuffer buffer = ByteBuffer.allocateDirect((int) size);
        byte[] chunk = new byte[64 * 1024];
        try {
            int total = 0;
            int len;
            while (total < size && (len = is.read(chunk)) > 0) {
                if (total + len > size) len = (int) (size - total);
                buffer.put(chunk, 0, len);
                total += len;
            }
        } finally {
            try {
                is.close();
            } catch (Throwable ignored) {
            }
        }
        buffer.flip();
        return buffer;
    }

    private static ByteBuffer toDirectBuffer(byte[] bytes) {
        ByteBuffer buffer = ByteBuffer.allocateDirect(bytes.length);
        buffer.put(bytes);
        buffer.flip();
        return buffer;
    }

    private static byte[] readAll(InputStream is) throws Throwable {
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int len;
            while ((len = is.read(buf)) > 0) {
                out.write(buf, 0, len);
            }
            return out.toByteArray();
        } finally {
            is.close();
        }
    }

    private static byte[] readAll(File file) throws Throwable {
        return readAll(new FileInputStream(file));
    }

    private BaseDexClassLoader loadJarInternal(String jar, String md5, String key) {
        if (classLoaders.contains(key))
            return classLoaders.get(key);
        File cache = JarDownloader.cacheFile(jar);
        if (!cache.exists()) {
            // 老版本把源级 jar 落在 files/<jarKey>.jar；升级后仍能复用，省一次几 MB 的下载
            File legacy = new File(App.getInstance().getFilesDir().getAbsolutePath() + "/" + key + ".jar");
            if (legacy.exists() && legacy.length() > 0
                    && (md5.isEmpty() || md5.equalsIgnoreCase(MD5.getFileMd5(legacy)))) {
                cache = legacy;
            }
        }
        boolean cached = cache.exists() && cache.length() > 0
                && (md5.isEmpty() || md5.equalsIgnoreCase(MD5.getFileMd5(cache)));
        if (cached) {
            loadClassLoader(cache.getAbsolutePath(), key);
            return classLoaders.get(key);
        }

        // 缓存没命中或与配置里的 md5 不一致。这里绝不能自己同步下大文件：
        // 首页 getSort 只等 25 秒（future.get(25s)），超时会 cancel 当前线程，
        // 正在跑的请求随即抛 InterruptedIOException —— 表现就是「jar 下载失败 / 源没数据」，
        // 而几 MB 的 jar 在慢网/弱机型上很容易超过这个时间。
        // 一律交给应用级下载器（断点续传、自动重试、切页面退后台都不中断），这里只短暂等一下；
        // 等不到就先返回 null，让下载在后台继续，下完自己注册类加载器并通知页面重试。
        File fetched = JarDownloader.fetchBlocking(jar, md5, JAR_SYNC_WAIT_MS);
        if (fetched != null) {
            loadClassLoader(fetched.getAbsolutePath(), key);
            return classLoaders.get(key);
        }
        watchJarDownload(jar, md5, key);
        return null;
    }

    /**
     * 挂一个一次性回调：后台把 jar 下完 -> 注册类加载器 -> 通知首页重试当前源。
     *
     * <p>下载器本身对同一地址的并发请求会合流，所以这里重复挂也不会多下一个文件。</p>
     */
    /** 轻提示（不复制剪贴板、不当成错误），同一句 30 秒内只弹一次 */
    private static void toast(final String msg) {
        long now = System.currentTimeMillis();
        synchronized (JarLoader.class) {
            if (msg.equals(lastHint) && now - lastHintAt < 30000) return;
            lastHint = msg;
            lastHintAt = now;
        }
        try {
            new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
                @Override
                public void run() {
                    try {
                        com.blankj.utilcode.util.ToastUtils.showShort(msg);
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }
    private void watchJarDownload(final String jar, final String md5, final String key) {
        if (jar == null || jar.isEmpty() || !watchingJars.add(key)) return;
        // 第一次点这个源时 jar 还没下完，先明确告诉用户在下载而不是"源坏了"
        toast("该源的爬虫程序正在下载，完成后会自动加载…");
        JarDownloader.get().download(jar, md5, false, new JarDownloader.Callback() {
            @Override
            public void onProgress(long downloaded, long total) {
            }

            @Override
            public void onDone(boolean ok, File file, String message) {
                watchingJars.remove(key);
                if (!ok || file == null || !file.exists() || file.length() <= 0) {
                    JarFailReporter.report("Java 源加载失败：jar 下载失败",
                            "jar=" + jar + "\n原因=" + message);
                    return;
                }
                // 切源了就别把旧 jar 的类加载器又塞回去
                if (!key.equals(recentJarKey)) return;
                loadClassLoader(file.getAbsolutePath(), key);
                if (!classLoaders.contains(key)) {
                    JarFailReporter.report("Java 源加载失败：jar 已下好但类加载器注册失败",
                            "jar=" + jar + "\n缓存=" + file.getAbsolutePath()
                                    + "\n大小=" + file.length());
                    return;
                }
                new android.os.Handler(android.os.Looper.getMainLooper()).post(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            org.greenrobot.eventbus.EventBus.getDefault().post(
                                    new com.github.tvbox.osc.event.RefreshEvent(
                                            com.github.tvbox.osc.event.RefreshEvent.TYPE_JAR_READY));
                        } catch (Throwable ignored) {
                        }
                    }
                });
            }
        });
    }

    public Spider getSpider(String key, String cls, String ext, String jar) {
        String clsKey = cls.replace("csp_", "");
        String jarUrl = "";
        String jarMd5 = "";
        String jarKey = "";
        if (jar.isEmpty()) {
            jarKey = "main";
        } else {
            String[] urls = jar.split(";md5;");
            jarUrl = urls[0];
            jarKey = MD5.string2MD5(jarUrl);
            jarMd5 = urls.length > 1 ? urls[1].trim() : "";
        }
        recentJarKey = jarKey;
        if (spiders.containsKey(key))
            return spiders.get(key);
        BaseDexClassLoader classLoader = null;
        if (jarKey.equals("main"))
            classLoader = classLoaders.get("main");
        else {
            classLoader = loadJarInternal(jarUrl, jarMd5, jarKey);
        }
        if (classLoader == null) {
            // 两种情况必须分开报，否则用户只看到「jar 加载失败」却分不清是哪个 jar：
            // ① jar 字段为空 -> 用的是订阅主 jar（csp.jar），它没加载成功，通常在下载环节就挂了；
            // ② jar 字段有值 -> 这是该源自带的 jar，loadJarInternal 下载或 dex 加载失败。
            if (jar.isEmpty()) {
                JarFailReporter.report("Java 源加载失败：订阅主 jar（csp.jar）未加载成功",
                        "api=" + cls + "（该源 jar 字段为空，用订阅里配置的 csp.jar）"
                                + "\nclassLoaders 现有 key=" + classLoaders.keySet());
            } else if (!watchingJars.contains(jarKey)) {
                // 不在下载队列里却拿不到类加载器：下载/校验/加载确实失败了，这时才报
                JarFailReporter.report("Java 源加载失败：源自带 jar 未加载成功",
                        "api=" + cls + "\njar=" + jar + "\njarKey=" + jarKey);
            }
            // 正在后台下载的走 watchJarDownload 的「正在下载」提示，不再重复报错误
            return new SpiderNull();
        }
        try {
            Spider sp = (Spider) classLoader.loadClass("com.github.catvod.spider." + clsKey).newInstance();
            // 老版 csp.jar（2020-2021 那批）靠 initApi(SpiderApi) 拿宿主端口/地址，
            // 不注入的话它拼出来的代理地址端口是空的，表现是"能搜到剧、点播放黑屏"。
            // 新版 jar 没有这个方法，getMethod 找不到就跳过。
            invokeInitApi(sp);
            sp.init(App.getInstance(), ext);
//            if (!jar.isEmpty()) {
//                sp.homeContent(false); // 增加此行 应该可以解决部分写的有问题源的历史记录问题 但会增加这个源的首次加载时间 不需要可以已删掉
//            }
            spiders.put(key, sp);
            LOG.i("JarLoader", "源实例化成功: com.github.catvod.spider." + clsKey);
            return sp;
        } catch (Throwable th) {
            // 静默返回 SpiderNull 时界面只表现为「源没数据」，看不出是缺类还是缺方法。
            // 常见两种：NoClassDefFoundError（宿主少类）/ NoSuchMethodError（宿主少方法或 jar 与宿主版本不匹配）
            JarFailReporter.report("Java 源加载失败：爬虫类实例化/init 出错",
                    "类=com.github.catvod.spider." + clsKey
                            + "\njar=" + jar
                            + "\n异常=" + th
                            + "\n栈=" + Log.getStackTraceString(th));
        }
        return new SpiderNull();
    }

    /** 把宿主能力注入老版 spider；jar 没有 initApi 时静默跳过 */
    private static void invokeInitApi(Spider sp) {
        try {
            Method m = sp.getClass().getMethod("initApi", SpiderApi.class);
            m.invoke(sp, new SpiderApi());
        } catch (Throwable ignored) {
        }
    }
    public JSONObject jsonExt(String key, LinkedHashMap<String, String> jxs, String url) {
        try {
            BaseDexClassLoader classLoader = classLoaders.get("main");
            String clsKey = "Json" + key;
            String hotClass = "com.github.catvod.parser." + clsKey;
            Class jsonParserCls = classLoader.loadClass(hotClass);
            Method mth = jsonParserCls.getMethod("parse", LinkedHashMap.class, String.class);
            return (JSONObject) mth.invoke(null, jxs, url);
        } catch (Throwable th) {
            th.printStackTrace();
        }
        return null;
    }

    public JSONObject jsonExtMix(String flag, String key, String name, LinkedHashMap<String, HashMap<String, String>> jxs, String url) {
        try {
            BaseDexClassLoader classLoader = classLoaders.get("main");
            String clsKey = "Mix" + key;
            String hotClass = "com.github.catvod.parser." + clsKey;
            Class jsonParserCls = classLoader.loadClass(hotClass);
            Method mth = jsonParserCls.getMethod("parse", LinkedHashMap.class, String.class, String.class, String.class);
            return (JSONObject) mth.invoke(null, jxs, name, flag, url);
        } catch (Throwable th) {
            th.printStackTrace();
        }
        return null;
    }

    /**
     * /proxy 的分发入口。
     *
     * <p>订阅里每个源可能各带一份 jar, jar 里的 {@code com.github.catvod.spider.Proxy}
     * 是按 jar 注册的; 而 /proxy 请求过来时只认 {@link #recentJarKey}。
     * 搜索是并发的、详情页也可能先跑过别的源, recentJarKey 很容易指向另一份 jar,
     * 于是 proxyMethods.get(recentJarKey) 拿到的是错的那份(或者 null) ->
     * /proxy 返回空 -> 播放器报 Exo 2004。这里在 recent 失手时把已注册的 jar 都试一遍。</p>
     */
    public Object[] proxyInvoke(Map params) {
        Object[] rs = invokeProxy(proxyMethods.get(recentJarKey), params);
        if (rs != null) return rs;
        for (java.util.Map.Entry<String, Method> entry : proxyMethods.entrySet()) {
            if (entry.getKey().equals(recentJarKey)) continue;
            rs = invokeProxy(entry.getValue(), params);
            if (rs != null) return rs;
        }
        return null;
    }

    private Object[] invokeProxy(Method proxyFun, Map params) {
        try {
            if (proxyFun == null) return null;
            return (Object[]) proxyFun.invoke(null, params);
        } catch (Throwable th) {

        }
        return null;
    }

}
