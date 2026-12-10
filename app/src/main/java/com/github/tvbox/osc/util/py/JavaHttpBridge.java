package com.github.tvbox.osc.util.py;

import android.text.TextUtils;
import android.util.Base64;

import org.json.JSONObject;

import java.io.IOException;
import java.util.Iterator;
import java.util.concurrent.TimeUnit;

import okhttp3.Headers;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * Python 爬虫的 HTTP 出口：由 Python 侧的 {@code requests} 适配器把请求交给这里，
 * 真正发请求的是 App 自己的 OkHttp 网络栈。
 *
 * <p>为什么需要它：Python 自带的 OpenSSL 直连目标站时，TLS 指纹、HTTP/2 行为、
 * 系统代理/私有 DNS 都与 App 里的 jar/js 爬虫不一致，不少站会直接回验证页或空页，
 * 表现就是「这个 .py 源识别不了」。走 OkHttp 后所有源的网络行为统一。</p>
 *
 * <p>请求/响应契约与原来的 JNI 桥一致（见 {@code android_runner._java_http_send}），
 * 只是把字节换成字符串，避免 Chaquopy 的 byte[] 转换歧义：</p>
 * <pre>
 * 请求: {"m":"GET","u":"https://...","h":{...},"b":"base64 body","t":20,"r":true}
 * 响应: {"s":200,"u":"最终地址","h":{...},"b":"base64 body"}
 * 失败: {"e":"错误描述"}
 * </pre>
 *
 * <p>Chaquopy 里 Python 直接 {@code jclass("...JavaHttpBridge").request(json)} 调用，
 * 不需要再写一层 C 扩展。</p>
 */
public final class JavaHttpBridge {

    /** 跟随重定向 / 不跟随，两套客户端共用连接池。 */
    private static final OkHttpClient CLIENT_FOLLOW = new OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build();

    private static final OkHttpClient CLIENT_NO_FOLLOW = CLIENT_FOLLOW.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build();

    /**
     * 不校验证书的 trust manager：源脚本写 {@code verify=False} 时套上去。
     *
     * <p>盗版站的证书十有八九是过期、自签或证书链不全的，fongmi 那套之所以能跑，
     * 就是因为脚本自己传了 verify=False。以前桥一律按系统证书校验，脚本说什么都没用，
     * 这些站全部走不通，表现为「源识别不了」。</p>
     */
    private static final javax.net.ssl.X509TrustManager TRUST_ALL = new javax.net.ssl.X509TrustManager() {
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

    private static javax.net.ssl.SSLSocketFactory trustAllFactory() {
        try {
            javax.net.ssl.SSLContext ctx = javax.net.ssl.SSLContext.getInstance("TLS");
            ctx.init(null, new javax.net.ssl.TrustManager[]{TRUST_ALL}, new java.security.SecureRandom());
            return ctx.getSocketFactory();
        } catch (Throwable th) {
            return (javax.net.ssl.SSLSocketFactory) javax.net.ssl.SSLSocketFactory.getDefault();
        }
    }

    private JavaHttpBridge() {
    }

    /**
     * 供 Python 调用：入参/出参都是 JSON 字符串。
     *
     * <p>任何异常都转成 {@code {"e": "..."}}，让 Python 侧按「桥失败」处理并回落到
     * 原生 requests，而不是把整个源弄崩。</p>
     */
    public static String request(String payloadJson) {
        JSONObject out = new JSONObject();
        try {
            JSONObject in = new JSONObject(payloadJson);
            String method = in.optString("m", "GET").toUpperCase();
            String url = in.optString("u", "");
            if (TextUtils.isEmpty(url)) throw new IOException("空地址");

            int seconds = in.optInt("t", 20);
            if (seconds <= 0) seconds = 20;

            Request.Builder builder = new Request.Builder().url(url);
            JSONObject headers = in.optJSONObject("h");
            if (headers != null) {
                Iterator<String> keys = headers.keys();
                while (keys.hasNext()) {
                    String name = keys.next();
                    // Accept-Encoding 交给 OkHttp 自己加：它才会顺手做 gzip 解压
                    if (name == null || "accept-encoding".equalsIgnoreCase(name)) continue;
                    String value = headers.optString(name, "");
                    if (value == null || value.isEmpty()) continue;
                    try {
                        builder.header(name, value);
                    } catch (Throwable ignored) {
                        // 个别非法头（含换行等）直接跳过，别让整次请求失败
                    }
                }
            }

            byte[] body = null;
            String bodyBase64 = in.optString("b", "");
            if (!TextUtils.isEmpty(bodyBase64)) {
                try {
                    body = Base64.decode(bodyBase64, Base64.DEFAULT);
                } catch (Throwable ignored) {
                    body = null;
                }
            }

            String contentType = headers == null ? "" : headers.optString("content-type", "");
            if ("GET".equals(method) || "HEAD".equals(method)) {
                builder.method(method, null);
            } else {
                MediaType type = TextUtils.isEmpty(contentType)
                        ? MediaType.parse("application/octet-stream")
                        : MediaType.parse(contentType);
                builder.method(method, RequestBody.create(type, body == null ? new byte[0] : body));
            }

            boolean follow = in.optBoolean("r", true);
            boolean verify = in.optBoolean("v", true);
            OkHttpClient.Builder clientBuilder =
                    (follow ? CLIENT_FOLLOW : CLIENT_NO_FOLLOW).newBuilder();
            if (!verify) {
                clientBuilder.sslSocketFactory(trustAllFactory(), TRUST_ALL)
                        .hostnameVerifier((hostname, session) -> true);
            }
            OkHttpClient client = clientBuilder
                    .connectTimeout(Math.max(5, seconds), TimeUnit.SECONDS)
                    .readTimeout(Math.max(5, seconds), TimeUnit.SECONDS)
                    .build();

            try (Response response = client.newCall(builder.build()).execute()) {
                ResponseBody responseBody = response.body();
                byte[] data = responseBody == null ? new byte[0] : responseBody.bytes();
                out.put("s", response.code());
                out.put("u", response.request().url().toString());
                out.put("h", headersToJson(response.headers()));
                out.put("b", Base64.encodeToString(data, Base64.NO_WRAP));
            }
        } catch (Throwable th) {
            try {
                String message = th.getMessage();
                out = new JSONObject();
                out.put("e", th.getClass().getSimpleName()
                        + (TextUtils.isEmpty(message) ? "" : ": " + message));
            } catch (Throwable ignored) {
                return "{\"e\":\"bridge failure\"}";
            }
        }
        return out.toString();
    }

    /** 同名多值头用 \n 连接：Python 侧 _BridgeRaw 会按 \n 拆回多条。 */
    private static JSONObject headersToJson(Headers headers) {
        JSONObject json = new JSONObject();
        try {
            for (String name : headers.names()) {
                StringBuilder sb = new StringBuilder();
                for (String value : headers.values(name)) {
                    if (sb.length() > 0) sb.append('\n');
                    sb.append(value);
                }
                json.put(name, sb.toString());
            }
        } catch (Throwable ignored) {
        }
        return json;
    }
}
