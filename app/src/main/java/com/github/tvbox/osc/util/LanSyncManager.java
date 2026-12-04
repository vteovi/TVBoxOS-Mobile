package com.github.tvbox.osc.util;

import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import com.github.tvbox.osc.base.App;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.ConnectException;
import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.NoRouteToHostException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.UnknownHostException;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 局域网设备同步（改造自 ZY-Player 的方案，比旧的 UDP 广播 + 子网扫段稳得多）。
 *
 * 发现：组播 239.255.100.100:19528（TTL=1，只在本地子网内传播）。共享端每 2 秒广播一次自身，
 *       同时监听「探测包」并在收到时立即单播回应 —— 所以接收端点刷新能秒出设备，
 *       不用像以前那样对 254 个 IP × 5 个端口做暴力扫段（那个既慢又容易把路由器打出缓存）。
 *       不做 mDNS/NSD：Android 12+ 的 NsdManager 要「附近设备」权限，原生组播不需要。
 *
 * 传输：共享端在 9527（被占用时顺延到 9530）起极简 HTTP 服务，GET /sync 返回
 *       {"ok":true,"data":{collects,records,settings,localFiles}}。数据是**每次请求时现导出的**，
 *       不是开启共享那一刻的快照 —— 之后新加的收藏、刚看完的记录也能同步过去。
 *
 * 拉取：连接 10 秒超时、读取按「空闲」计 20 秒（只要还有字节在来就不算超时），
 *       边收边回报字节数用于进度，支持随时取消；连接阶段失败自动补试一次
 *       （手机息屏后 Wi-Fi 进省电，第一个 SYN 常被丢掉）。
 */
public class LanSyncManager {

    /** 组播发现的魔术串，用来过滤同网段内其它应用的组播包 */
    public static final String MAGIC = "TVBOXOS-LANSYNC";
    public static final String GROUP_ADDR = "239.255.100.100";
    public static final int DISCOVERY_PORT = 19528;
    public static final int HTTP_PORT = 9527;

    private static final int[] PORT_CANDIDATES = {HTTP_PORT, 9528, 9529, 9530};
    private static final long ANNOUNCE_INTERVAL_MS = 2000L;
    private static final int CONNECT_TIMEOUT_MS = 10000;
    private static final int IDLE_TIMEOUT_MS = 20000;
    private static final Charset UTF8 = Charset.forName("UTF-8");

    private static final String SESSION_TAG = String.format(Locale.US, "%04d",
            new Random().nextInt(9000) + 1000);

    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    // ============================ 共享端状态 ============================
    private volatile boolean serverRunning = false;
    private volatile boolean announceRunning = false;
    private ServerSocket serverSocket;
    private int serverPort = 0;
    private Thread announceThread;
    private ExecutorService httpPool;
    private Set<String> serverScopes = BackupManager.allScopes();

    // ============================ 接收端状态 ============================
    private volatile boolean discovering = false;
    private Thread listenThread;
    private MulticastSocket listenSocket;
    private final List<Device> devices = Collections.synchronizedList(new ArrayList<Device>());
    private DeviceListener deviceListener;
    /** 开始监听时算一次本机 IP：每个广播包都枚举一遍网卡太浪费 */
    private String selfIp = null;

    private WifiManager.MulticastLock multicastLock;
    private int multicastLockRef = 0;

    /** 发现到的设备 */
    public static class Device {
        public final String name;
        public final String ip;
        public final int port;

        public Device(String name, String ip, int port) {
            this.name = name;
            this.ip = ip;
            this.port = port;
        }

        @Override
        public String toString() {
            return name + " (" + ip + ":" + port + ")";
        }
    }

    public interface ServerListener {
        /** 服务已启动，参数是本机局域网 IP 与实际监听的端口 */
        void onStarted(String localIp, int port);

        /** 有设备拉取过一次数据 */
        void onSent(String remoteIp);

        void onError(String msg);
    }

    public interface DeviceListener {
        void onDevicesChanged(List<Device> devices);
    }

    /** 拉取回调，全部在主线程触发 */
    public interface FetchCallback {
        void onProgress(int received, int total);

        void onSuccess(JsonObject data);

        void onError(Throwable error);
    }

    /** 可取消的拉取任务 */
    public static class Task {
        volatile boolean cancelled = false;
        volatile HttpURLConnectionHolder holder;

        public boolean isCancelled() {
            return cancelled;
        }

        public void cancel() {
            cancelled = true;
            HttpURLConnectionHolder h = holder;
            if (h != null) {
                h.close();
            }
        }
    }

    /** 包一层，避免在 cancel() 里直接摸连接对象时的可见性问题 */
    public static class HttpURLConnectionHolder {
        volatile java.net.HttpURLConnection conn;

        void close() {
            java.net.HttpURLConnection c = conn;
            if (c != null) {
                try {
                    c.disconnect();
                } catch (Exception ignore) {
                }
            }
        }
    }

    /** 传输过程中可预期的失败（已经是能看懂的话） */
    public static class SyncException extends IOException {
        public SyncException(String msg) {
            super(msg);
        }
    }

    /** 用户主动取消 */
    public static class CancelledException extends IOException {
        public CancelledException() {
            super("已取消");
        }
    }

    // ============================ 共享端 ============================

    public synchronized void startServer(Set<String> scopes, final ServerListener listener) {
        if (serverRunning) {
            return;
        }
        serverScopes = (scopes == null || scopes.isEmpty())
                ? BackupManager.allScopes() : new LinkedHashSet<>(scopes);
        new Thread(new Runnable() {
            @Override
            public void run() {
                ServerSocket ss = null;
                int port = 0;
                for (int candidate : PORT_CANDIDATES) {
                    try {
                        ServerSocket tmp = new ServerSocket();
                        tmp.setReuseAddress(true);
                        tmp.bind(new InetSocketAddress(candidate));
                        ss = tmp;
                        port = candidate;
                        break;
                    } catch (IOException e) {
                        // 端口被别的应用占了，换下一个
                    }
                }
                if (ss == null) {
                    post(new Runnable() {
                        @Override
                        public void run() {
                            listener.onError("共享端口 9527~9530 都被占用，请稍后重试");
                        }
                    });
                    return;
                }
                serverSocket = ss;
                serverPort = port;
                serverRunning = true;
                httpPool = Executors.newCachedThreadPool();
                acquireMulticastLock();
                startAnnounceLoop(port);

                final String ip = getLocalIp();
                final int finalPort = port;
                post(new Runnable() {
                    @Override
                    public void run() {
                        listener.onStarted(ip, finalPort);
                    }
                });
                acceptLoop(listener);
            }
        }, "lan-sync-server").start();
    }

    private void acceptLoop(final ServerListener listener) {
        ServerSocket ss = serverSocket;
        while (serverRunning && ss != null && !ss.isClosed()) {
            try {
                final Socket socket = ss.accept();
                ExecutorService pool = httpPool;
                if (pool == null) {
                    socket.close();
                    break;
                }
                pool.execute(new Runnable() {
                    @Override
                    public void run() {
                        handleHttp(socket, listener);
                    }
                });
            } catch (IOException e) {
                if (serverRunning) {
                    e.printStackTrace();
                }
                break;
            }
        }
    }

    /** 极简 HTTP：只认 GET /sync（数据）与 GET /ping（探活） */
    private void handleHttp(Socket socket, ServerListener listener) {
        String remote = "";
        try {
            socket.setSoTimeout(10000);
            if (socket.getInetAddress() != null) {
                remote = socket.getInetAddress().getHostAddress();
            }
            InputStream rawIn = socket.getInputStream();
            BufferedReader reader = new BufferedReader(new InputStreamReader(rawIn, UTF8));
            String requestLine = reader.readLine();
            // 把请求头读完，否则部分客户端会认为连接异常
            while (true) {
                String h = reader.readLine();
                if (h == null || h.length() == 0) {
                    break;
                }
            }
            OutputStream out = socket.getOutputStream();
            if (requestLine == null) {
                return;
            }
            String path = requestLine;
            int sp = requestLine.indexOf(' ');
            if (sp > 0) {
                path = requestLine.substring(sp + 1);
                int sp2 = path.indexOf(' ');
                if (sp2 > 0) {
                    path = path.substring(0, sp2);
                }
            }
            if (path.startsWith("/ping")) {
                byte[] body = ("ok " + getDeviceName()).getBytes(UTF8);
                writeResponse(out, 200, "text/plain; charset=utf-8", body);
            } else if (path.startsWith("/sync")) {
                byte[] body;
                try {
                    // 每次请求实时导出：开启共享之后新增的数据也能同步过去。
                    // 对端会带上它要的类别，取交集能少传一大截（比如只想要订阅源时没必要传几万条历史）。
                    JsonObject root = BackupManager.exportScoped(intersectScopes(path));
                    JsonObject env = new JsonObject();
                    env.addProperty("ok", true);
                    env.add("data", root);
                    body = env.toString().getBytes(UTF8);
                } catch (Exception e) {
                    e.printStackTrace();
                    writeResponse(out, 500, "text/plain; charset=utf-8",
                            "export failed".getBytes(UTF8));
                    return;
                }
                writeResponse(out, 200, "application/json; charset=utf-8", body);
                final String ip = remote;
                post(new Runnable() {
                    @Override
                    public void run() {
                        listener.onSent(ip);
                    }
                });
            } else {
                writeResponse(out, 404, "text/plain; charset=utf-8", new byte[0]);
            }
            out.flush();
        } catch (Exception e) {
            // 探活连接被对端直接关掉之类，不影响服务
        } finally {
            try {
                socket.close();
            } catch (IOException ignore) {
            }
        }
    }

    /** 把 /sync?scopes=a,b 与共享端自己勾选的类别取交集 */
    private Set<String> intersectScopes(String path) {
        int qi = path == null ? -1 : path.indexOf("scopes=");
        if (qi < 0) {
            return serverScopes;
        }
        String query = path.substring(qi + 7);
        int amp = query.indexOf('&');
        if (amp >= 0) {
            query = query.substring(0, amp);
        }
        Set<String> asked = new LinkedHashSet<>();
        for (String s : query.split(",")) {
            String v = s.trim();
            if (!v.isEmpty()) {
                asked.add(v);
            }
        }
        if (asked.isEmpty()) {
            return serverScopes;
        }
        asked.retainAll(serverScopes);
        return asked.isEmpty() ? serverScopes : asked;
    }

    private static void writeResponse(OutputStream out, int code, String contentType, byte[] body)
            throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(code).append(' ')
                .append(code == 200 ? "OK" : (code == 404 ? "Not Found" : "Error")).append("\r\n");
        sb.append("Content-Type: ").append(contentType).append("\r\n");
        sb.append("Content-Length: ").append(body.length).append("\r\n");
        sb.append("Cache-Control: no-store\r\n");
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(UTF8));
        if (body.length > 0) {
            out.write(body);
        }
        out.flush();
    }

    private void startAnnounceLoop(final int port) {
        announceRunning = true;
        final String payload = buildAnnounce(port);
        announceThread = new Thread(new Runnable() {
            @Override
            public void run() {
                MulticastSocket sender = null;
                MulticastSocket receiver = null;
                try {
                    InetAddress group = InetAddress.getByName(GROUP_ADDR);
                    sender = new MulticastSocket();
                    // TTL=1：只在本地子网内传播，不跨路由
                    sender.setTimeToLive(1);
                    bindToLanInterface(sender);
                    receiver = new MulticastSocket(null);
                    receiver.setReuseAddress(true);
                    receiver.bind(new InetSocketAddress(DISCOVERY_PORT));
                    receiver.setSoTimeout(400);
                    // 部分 ROM / 网络不支持组播：对方仍可手动输入 IP 连接
                    joinMulticast(receiver, group);
                    byte[] sendBuf = payload.getBytes(UTF8);
                    long lastAnnounce = 0;
                    while (announceRunning) {
                        long now = System.currentTimeMillis();
                        if (now - lastAnnounce >= ANNOUNCE_INTERVAL_MS) {
                            lastAnnounce = now;
                            try {
                                sender.send(new DatagramPacket(sendBuf, sendBuf.length,
                                        group, DISCOVERY_PORT));
                            } catch (IOException ignore) {
                            }
                        }
                        try {
                            DatagramPacket packet = new DatagramPacket(new byte[512], 512);
                            receiver.receive(packet);
                            String text = new String(packet.getData(), 0, packet.getLength(), UTF8);
                            if ((MAGIC + "|PROBE").equals(text)) {
                                // 收到探测包立刻单播回应，对端点刷新可秒出设备
                                byte[] reply = payload.getBytes(UTF8);
                                try {
                                    sender.send(new DatagramPacket(reply, reply.length,
                                            packet.getAddress(), packet.getPort()));
                                } catch (IOException ignore) {
                                }
                            }
                        } catch (SocketTimeoutException ignore) {
                            // 没有包，继续下一轮（顺带做周期广播）
                        } catch (IOException e) {
                            if (!announceRunning) {
                                break;
                            }
                        }
                    }
                } catch (Exception e) {
                    e.printStackTrace();
                } finally {
                    closeQuietly(sender);
                    closeQuietly(receiver);
                }
            }
        }, "lan-sync-announce");
        announceThread.start();
    }

    public synchronized void stopServer() {
        serverRunning = false;
        announceRunning = false;
        ServerSocket ss = serverSocket;
        serverSocket = null;
        if (ss != null) {
            try {
                ss.close();
            } catch (IOException ignore) {
            }
        }
        ExecutorService pool = httpPool;
        httpPool = null;
        if (pool != null) {
            pool.shutdownNow();
        }
        Thread t = announceThread;
        announceThread = null;
        if (t != null) {
            t.interrupt();
        }
        serverPort = 0;
        releaseMulticastLock();
    }

    public boolean isServerRunning() {
        return serverRunning;
    }

    public int getServerPort() {
        return serverPort;
    }

    // ============================ 接收端（发现） ============================

    public synchronized void startListening(DeviceListener listener) {
        if (discovering) {
            this.deviceListener = listener;
            return;
        }
        deviceListener = listener;
        discovering = true;
        devices.clear();
        selfIp = getLocalIp();
        acquireMulticastLock();
        listenThread = new Thread(new Runnable() {
            @Override
            public void run() {
                MulticastSocket socket = null;
                try {
                    InetAddress group = InetAddress.getByName(GROUP_ADDR);
                    socket = new MulticastSocket(null);
                    socket.setReuseAddress(true);
                    socket.bind(new InetSocketAddress(DISCOVERY_PORT));
                    socket.setSoTimeout(600);
                    socket.setTimeToLive(1);
                    joinMulticast(socket, group);
                    listenSocket = socket;
                    // bind 完立刻探一次：刚打开页面就能看到已经在共享的设备，不用等 2 秒广播
                    sendProbe(socket);
                    while (discovering) {
                        try {
                            DatagramPacket packet = new DatagramPacket(new byte[512], 512);
                            socket.receive(packet);
                            Device d = parseAnnounce(
                                    new String(packet.getData(), 0, packet.getLength(), UTF8),
                                    packet.getAddress());
                            if (d != null) {
                                addDevice(d);
                            }
                        } catch (SocketTimeoutException ignore) {
                            // 继续等
                        } catch (IOException e) {
                            if (!discovering) {
                                break;
                            }
                        }
                    }
                } catch (Exception e) {
                    e.printStackTrace();
                } finally {
                    closeQuietly(socket);
                }
            }
        }, "lan-sync-listen");
        listenThread.start();
    }

    /**
     * 向局域网发一次主动探测，让共享端立即单播回应（手动刷新用）。
     *
     * 必须用**正在监听的那个 socket** 发：共享端会把回应单播回探测包的源端口，
     * 用一个临时 socket 发出去再关掉，回应就打在没人监听的端口上，白探一次。
     */
    public void probe() {
        MulticastSocket socket = listenSocket;
        if (socket == null) {
            // 监听线程还没 bind 完；它 bind 之后会自己发一次探测
            return;
        }
        sendProbe(socket);
    }

    private static void sendProbe(MulticastSocket socket) {
        try {
            byte[] buf = (MAGIC + "|PROBE").getBytes(UTF8);
            socket.send(new DatagramPacket(buf, buf.length,
                    InetAddress.getByName(GROUP_ADDR), DISCOVERY_PORT));
        } catch (Exception ignore) {
            // 网络不可用时忽略：用户还能手动输入 IP
        }
    }

    public synchronized void stopListening() {
        discovering = false;
        MulticastSocket socket = listenSocket;
        listenSocket = null;
        if (socket != null) {
            try {
                socket.close();
            } catch (Exception ignore) {
            }
        }
        Thread t = listenThread;
        listenThread = null;
        if (t != null) {
            t.interrupt();
        }
        devices.clear();
        releaseMulticastLock();
    }

    public boolean isListening() {
        return discovering;
    }

    public List<Device> getDevices() {
        synchronized (devices) {
            return new ArrayList<>(devices);
        }
    }

    private void addDevice(Device d) {
        boolean changed = false;
        synchronized (devices) {
            int hit = -1;
            for (int i = 0; i < devices.size(); i++) {
                Device cur = devices.get(i);
                if (cur.ip.equals(d.ip) && cur.port == d.port) {
                    hit = i;
                    break;
                }
            }
            if (hit < 0) {
                devices.add(d);
                changed = true;
            } else if (!devices.get(hit).name.equals(d.name)) {
                devices.set(hit, d);
                changed = true;
            }
        }
        if (changed) {
            final DeviceListener l = deviceListener;
            if (l != null) {
                post(new Runnable() {
                    @Override
                    public void run() {
                        l.onDevicesChanged(getDevices());
                    }
                });
            }
        }
    }

    private Device parseAnnounce(String text, InetAddress from) {
        if (text == null || !text.startsWith(MAGIC + "|")) {
            return null;
        }
        String[] parts = text.split("\\|");
        if (parts.length < 3) {
            return null;
        }
        int port;
        try {
            port = Integer.parseInt(parts[1]);
        } catch (NumberFormatException e) {
            return null;
        }
        String name = parts[2];
        String ip = from == null ? "" : from.getHostAddress();
        if (ip.isEmpty()) {
            return null;
        }
        // 忽略自己发的广播
        if (name.equals(getDeviceName())) {
            return null;
        }
        if (selfIp != null && selfIp.equals(ip)) {
            return null;
        }
        return new Device(name, ip, port);
    }

    // ============================ 接收端（拉取） ============================

    /**
     * 拉取对方共享的数据。回调全部在主线程。
     */
    public void fetch(final String host, final int port, final Set<String> scopes,
                      final Task task, final FetchCallback callback) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                Throwable last = null;
                for (int attempt = 0; attempt <= 1; attempt++) {
                    try {
                        final JsonObject data = fetchOnce(host, port, scopes, task, callback);
                        post(new Runnable() {
                            @Override
                            public void run() {
                                callback.onSuccess(data);
                            }
                        });
                        return;
                    } catch (Throwable e) {
                        last = e;
                        if (task != null && task.isCancelled()) {
                            break;
                        }
                        if (attempt >= 1 || !isRetryable(e)) {
                            break;
                        }
                        try {
                            Thread.sleep(700);
                        } catch (InterruptedException ignore) {
                            break;
                        }
                    }
                }
                if (task != null && task.isCancelled()) {
                    post(new Runnable() {
                        @Override
                        public void run() {
                            callback.onError(new CancelledException());
                        }
                    });
                    return;
                }
                final Throwable err = last;
                post(new Runnable() {
                    @Override
                    public void run() {
                        callback.onError(err == null ? new IOException("未知错误") : err);
                    }
                });
            }
        }, "lan-sync-fetch").start();
    }

    private JsonObject fetchOnce(String host, int port, Set<String> scopes, Task task,
                                 FetchCallback callback) throws IOException {
        java.net.HttpURLConnection conn = null;
        InputStream in = null;
        try {
            StringBuilder url = new StringBuilder("http://").append(host).append(':').append(port).append("/sync");
            if (scopes != null && !scopes.isEmpty()) {
                url.append("?scopes=");
                boolean first = true;
                for (String s : scopes) {
                    if (!first) {
                        url.append(',');
                    }
                    url.append(s);
                    first = false;
                }
            }
            conn = (java.net.HttpURLConnection) new URL(url.toString()).openConnection();
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(IDLE_TIMEOUT_MS);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Accept", "application/json");
            if (task != null) {
                if (task.holder == null) {
                    task.holder = new HttpURLConnectionHolder();
                }
                task.holder.conn = conn;
            }
            int code = conn.getResponseCode();
            if (code != 200) {
                throw new SyncException("对方 " + host + ":" + port + " 返回 HTTP " + code
                        + "，这个端口上跑的可能不是本应用");
            }
            int total = conn.getContentLength();
            in = new BufferedInputStream(conn.getInputStream(), 16384);
            ByteArrayOutputStream bos = new ByteArrayOutputStream(total > 0 ? total : 8192);
            byte[] buf = new byte[16384];
            int received = 0;
            int n;
            long lastNotify = 0;
            try {
                while ((n = in.read(buf)) > 0) {
                    if (task != null && task.isCancelled()) {
                        throw new CancelledException();
                    }
                    bos.write(buf, 0, n);
                    received += n;
                    long now = System.currentTimeMillis();
                    if (now - lastNotify >= 80) {
                        lastNotify = now;
                        final int r = received;
                        final int t = total;
                        post(new Runnable() {
                            @Override
                            public void run() {
                                callback.onProgress(r, t);
                            }
                        });
                    }
                }
            } catch (SocketTimeoutException e) {
                throw new SyncException(total > 0
                        ? "数据传到 " + sizeText(received) + " / " + sizeText(total) + " 就停住了。\n"
                          + "· 对方是否刚息屏或被切到后台\n· 两台设备之间的 Wi-Fi 是否稳定"
                        : "数据传到 " + sizeText(received) + " 就停住了。\n"
                          + "· 对方是否刚息屏或被切到后台\n· 两台设备之间的 Wi-Fi 是否稳定");
            }

            byte[] bytes = bos.toByteArray();
            if (bytes.length == 0) {
                throw new SyncException("对方返回的内容为空");
            }
            JsonElement parsed;
            try {
                parsed = JsonParser.parseString(new String(bytes, UTF8));
            } catch (Exception e) {
                throw new SyncException("对方返回的数据不是合法 JSON，可能传到一半被截断了");
            }
            if (parsed == null || !parsed.isJsonObject()) {
                throw new SyncException("对方返回的数据格式不正确");
            }
            JsonObject root = parsed.getAsJsonObject();
            JsonElement data = root.get("data");
            if (data == null || !data.isJsonObject()) {
                throw new SyncException("对方返回的数据缺少 data 字段");
            }
            return data.getAsJsonObject();
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (IOException ignore) {
                }
            }
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static boolean isRetryable(Throwable e) {
        if (e instanceof CancelledException) {
            return false;
        }
        return e instanceof SocketTimeoutException || e instanceof ConnectException
                || (e instanceof IOException && !(e instanceof SyncException));
    }

    /** 只探测对方是否在跑本同步服务，返回耗时毫秒 */
    public static long ping(String host, int port) throws IOException {
        long start = System.currentTimeMillis();
        java.net.HttpURLConnection conn = null;
        try {
            conn = (java.net.HttpURLConnection) new URL("http://" + host + ":" + port + "/ping")
                    .openConnection();
            conn.setConnectTimeout(6000);
            conn.setReadTimeout(6000);
            conn.setRequestMethod("GET");
            int code = conn.getResponseCode();
            if (code != 200) {
                throw new SyncException("对方返回 HTTP " + code + "，这个端口上跑的可能不是本应用");
            }
            InputStream in = conn.getInputStream();
            byte[] buf = new byte[128];
            int n = in.read(buf);
            in.close();
            String body = n > 0 ? new String(buf, 0, n, UTF8) : "";
            if (!body.startsWith("ok")) {
                throw new SyncException("对方端口有响应，但不是本应用的同步服务");
            }
            return System.currentTimeMillis() - start;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /** 把底层异常翻译成能照着排查的一句话 */
    public static String describeError(Throwable error, String host, int port) {
        String target = host + ":" + port;
        if (error == null) {
            return "未知错误";
        }
        if (error instanceof CancelledException) {
            return "已取消同步，本地数据没有改动。";
        }
        if (error instanceof SyncException) {
            return error.getMessage();
        }
        if (error instanceof SocketTimeoutException) {
            return "连接 " + target + " 超时：对方没有回应。\n"
                    + "· 对方是否还开着「开启共享」\n"
                    + "· 手机是否已息屏（息屏后系统会断开 Wi-Fi）\n"
                    + "· 两台设备是否连的同一个 WiFi";
        }
        if (error instanceof ConnectException) {
            String m = error.getMessage() == null ? "" : error.getMessage().toLowerCase(Locale.ROOT);
            if (m.contains("refused")) {
                return "对方 " + host + " 拒绝连接（" + port + " 端口没有在监听）。\n"
                        + "多半是对方已经关掉了「开启共享」，或应用被系统回收了。";
            }
            return "连不上 " + target + "。\n· 对方是否还开着「开启共享」\n· 两台设备是否连的同一个 WiFi";
        }
        if (error instanceof NoRouteToHostException) {
            return "网络到不了 " + host + "。\n请确认对方 IP 没有变更、两台设备在同一 WiFi。";
        }
        if (error instanceof UnknownHostException) {
            return "找不到地址 " + host + "，请检查 IP 是否输错。";
        }
        String msg = error.getMessage();
        return target + " 同步失败：" + (msg == null ? error.toString() : msg);
    }

    public static String sizeText(int bytes) {
        if (bytes < 1024) {
            return bytes + " B";
        }
        if (bytes < 1024 * 1024) {
            return String.format(Locale.US, "%.1f KB", bytes / 1024f);
        }
        return String.format(Locale.US, "%.1f MB", bytes / (1024f * 1024f));
    }

    /** 广播载荷: MAGIC|端口|设备名 */
    private static String buildAnnounce(int port) {
        return MAGIC + "|" + port + "|" + getDeviceName().replace('|', ' ');
    }

    // ============================ 工具 ============================

    private void acquireMulticastLock() {
        try {
            WifiManager wm = (WifiManager) App.getInstance().getApplicationContext()
                    .getSystemService(android.content.Context.WIFI_SERVICE);
            if (wm == null) {
                return;
            }
            synchronized (this) {
                multicastLockRef++;
                if (multicastLock == null) {
                    multicastLock = wm.createMulticastLock("tvbox-lan-sync");
                    multicastLock.setReferenceCounted(false);
                }
                if (!multicastLock.isHeld()) {
                    multicastLock.acquire();
                }
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private synchronized void releaseMulticastLock() {
        try {
            if (multicastLockRef > 0) {
                multicastLockRef--;
            }
            if (multicastLockRef <= 0 && multicastLock != null && multicastLock.isHeld()) {
                multicastLock.release();
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    private void post(Runnable r) {
        if (r != null) {
            mainHandler.post(r);
        }
    }

    /**
     * 把发送用的组播 socket 绑到 WiFi 网卡上。
     *
     * 不绑的话，组播包会跟着「默认路由」走 —— 手机同时开着移动数据时默认路由常常是 rmnet，
     * 包发到蜂窝网络里，同一个 WiFi 下的另一台设备永远收不到（旧实现里 beacon 绑不上网卡就是这个问题）。
     */
    private static void bindToLanInterface(MulticastSocket socket) {
        NetworkInterface nif = lanInterface();
        if (nif == null) {
            return;
        }
        try {
            socket.setNetworkInterface(nif);
        } catch (Exception ignore) {
        }
    }

    /** 逐个物理网卡加入组播组；都不支持时退回默认网卡 */
    private static void joinMulticast(MulticastSocket socket, InetAddress group) {
        boolean joined = false;
        try {
            InetSocketAddress addr = new InetSocketAddress(group, DISCOVERY_PORT);
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback() || !nif.supportsMulticast()) {
                    continue;
                }
                if (!looksLikePhysicalLan(nif.getName())) {
                    continue;
                }
                try {
                    socket.joinGroup(addr, nif);
                    joined = true;
                } catch (Exception ignore) {
                }
            }
        } catch (Exception ignore) {
        }
        if (!joined) {
            try {
                socket.joinGroup(group);
            } catch (Exception ignore) {
            }
        }
    }

    /** 本机 IP 所在的网卡（组播发送/加入组用它） */
    private static NetworkInterface lanInterface() {
        String ip;
        try {
            ip = getLocalIp();
        } catch (Exception e) {
            return null;
        }
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback()) {
                    continue;
                }
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (addr instanceof Inet4Address && ip.equals(addr.getHostAddress())) {
                        return nif;
                    }
                }
            }
        } catch (Exception ignore) {
        }
        return null;
    }

    private static void closeQuietly(MulticastSocket s) {
        if (s != null) {
            try {
                s.close();
            } catch (Exception ignore) {
            }
        }
    }

    /**
     * 本机用于局域网互通的 IPv4。
     *
     * 直接取「第一个私有地址」会拿到蜂窝数据、VPN、虚拟机网卡等地址（如 10.16.x.x），
     * 和真实路由器网段对不上，对方按这个地址连必然失败。这里优先挑看起来像物理网卡
     * （Wi-Fi / 以太网）的接口，避开 rmnet/tun/vEthernet/VMware 这些；挑不到再退回首个私有地址。
     */
    public static String getLocalIp() {
        String fallback = null;
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback()) {
                    continue;
                }
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (addr.isLoopbackAddress() || addr.isLinkLocalAddress()
                            || !(addr instanceof Inet4Address)) {
                        continue;
                    }
                    String ip = addr.getHostAddress();
                    if (!isPrivateIp(ip)) {
                        continue;
                    }
                    if (fallback == null) {
                        fallback = ip;
                    }
                    if (looksLikePhysicalLan(nif.getName())) {
                        return ip;
                    }
                }
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
        return fallback == null ? "127.0.0.1" : fallback;
    }

    private static boolean looksLikePhysicalLan(String ifaceName) {
        String n = ifaceName == null ? "" : ifaceName.toLowerCase(Locale.ROOT);
        String[] excluded = {
                "lo", "loopback",
                "rmnet", "ccmni", "ppp", "tun", "tap",       // 蜂窝数据 / VPN
                "vmnet", "vmware", "vbox", "virtualbox",      // 虚拟机
                "vethernet", "hyper-v", "hyperv", "docker",   // 虚拟交换机 / 容器
                "bluetooth", "bt-pan", "pan0",                // 蓝牙共享
                "zerotier", "tailscale", "wireguard", "openvpn"
        };
        for (String e : excluded) {
            if (n.contains(e)) {
                return false;
            }
        }
        return true;
    }

    private static boolean isPrivateIp(String ip) {
        if (ip.startsWith("192.168.")) {
            return true;
        }
        if (ip.startsWith("10.")) {
            return true;
        }
        if (ip.startsWith("172.")) {
            try {
                int second = Integer.parseInt(ip.split("\\.")[1]);
                return second >= 16 && second <= 31;
            } catch (Exception ignore) {
                return false;
            }
        }
        return false;
    }

    /** 设备名：型号 + 本次运行的 4 位随机数，用来在对端列表里区分同一型号的两台设备 */
    public static String getDeviceName() {
        String model = Build.MODEL == null ? "Android" : Build.MODEL.trim();
        if (model.isEmpty()) {
            model = "Android";
        }
        return model + "-" + SESSION_TAG;
    }
}
