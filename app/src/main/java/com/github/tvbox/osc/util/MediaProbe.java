package com.github.tvbox.osc.util;

import com.github.tvbox.osc.api.ApiConfig;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * 播放失败时的地址探测。
 *
 * <p>Exo 的 3002 / IJK 的 -10000 都只是「内核没认出这份数据」，光看错误码分不清到底是
 * 「容器没有解析器」还是「地址返回的其实是网页/JSON」。这里按播放器同样的 UA 和请求头
 * 只取前 512 字节，看文件头就能定性，弹窗里直接写出来。</p>
 *
 * <p>只在容器/内核类失败时调用，且只读 512 字节就断开，不会把整个视频拉下来。</p>
 */
public final class MediaProbe {

    private static final int MAX_BYTES = 512;

    /** 判定为「网页」的结论。播放器看到这个结论就不再换内核，改走网页嗅探 */
    public static final String VERDICT_WEB_PAGE =
            "返回的是网页，不是视频文件（这个地址本身是个网页播放页，或源站回了错误页/验证页）";

    private MediaProbe() {
    }

    /** 探测结果：{@link #text} 给人看，{@link #webPage} 给播放器决定要不要走网页嗅探 */
    public static final class Result {
        public final int httpCode;
        public final String contentType;
        /** true = 这个地址返回的是 HTML/XML，交给播放内核永远放不出来 */
        public final boolean webPage;
        public final String text;

        Result(int httpCode, String contentType, boolean webPage, String text) {
            this.httpCode = httpCode;
            this.contentType = contentType;
            this.webPage = webPage;
            this.text = text;
        }
    }

    public static boolean canProbe(String url) {
        return url != null && (url.startsWith("http://") || url.startsWith("https://"));
    }

    /**
     * 抓取地址开头的内容并给出一句判断。必须在子线程调用。
     */
    public static String describe(String url, Map<String, String> headers) {
        return probe(url, headers).text;
    }

    /**
     * 抓取地址开头的内容，并给出结构化结论。必须在子线程调用。
     */
    public static Result probe(String url, Map<String, String> headers) {
        if (!canProbe(url)) return new Result(-1, "", false, "地址探测：不是 http(s) 地址，跳过");
        // 本地代理返回的是解析页/聚合页，不是视频，探测结果要单独说明
        boolean localProxy = url.contains("/proxy?go=") || url.contains("/proxy?do=");
        OkHttpClient client = OkGoHelper.getDefaultClient().newBuilder()
                .connectTimeout(6, TimeUnit.SECONDS)
                .readTimeout(6, TimeUnit.SECONDS)
                .build();
        Request.Builder builder = new Request.Builder()
                .url(url)
                .header("Range", "bytes=0-" + (MAX_BYTES - 1))
                // 和播放器现在用的 UA 保持一致，这样探测结果能直接说明「我们被怎么对待了」
                .header("User-Agent", ApiConfig.apiUserAgent());
        if (headers != null) {
            for (Map.Entry<String, String> entry : headers.entrySet()) {
                String k = entry.getKey();
                String v = entry.getValue();
                if (k == null || v == null) continue;
                try {
                    builder.header(k, v);
                } catch (Throwable ignored) {
                }
            }
        }
        Response response = null;
        try {
            response = client.newCall(builder.build()).execute();
            int code = response.code();
            ResponseBody body = response.body();
            String contentType = body == null || body.contentType() == null ? "" : body.contentType().toString();
            byte[] head = readHead(body);

            StringBuilder sb = new StringBuilder("地址探测：HTTP ").append(code);
            if (code == 401 || code == 403) {
                sb.append("（被拒绝：需要 Referer/UA，或链接已过期）");
            } else if (code == 404) {
                sb.append("（地址不存在）");
            } else if (code >= 500) {
                sb.append("（源站错误）");
            }
            if (!contentType.isEmpty()) sb.append(" · ").append(contentType);
            sb.append(" · 开头「").append(printable(head, 40)).append("」");
            String verdict = verdict(head);
            if (verdict != null) sb.append("\n判定：").append(verdict);
            if (localProxy) {
                sb.append("\n说明：这是 App 自己的代理地址（/proxy?go=...），它返回的是解析页，")
                        .append("换播放内核没有用，需要走网页嗅探/解析取直链");
            }
            // 本地代理页由 App 自己生成，再拿去嗅探只会打转，不算「该嗅探的网页」
            boolean webPage = VERDICT_WEB_PAGE.equals(verdict) && !localProxy;
            return new Result(code, contentType, webPage, sb.toString());
        } catch (Throwable th) {
            String msg = th.getMessage() == null ? th.getClass().getSimpleName() : th.getMessage();
            return new Result(-1, "", false, "地址探测：请求失败（" + msg + "）");
        } finally {
            if (response != null) {
                try {
                    response.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static byte[] readHead(ResponseBody body) {
        if (body == null) return new byte[0];
        InputStream in = null;
        try {
            in = body.byteStream();
            byte[] buf = new byte[MAX_BYTES];
            int read = 0;
            while (read < buf.length) {
                int n = in.read(buf, read, buf.length - read);
                if (n <= 0) break;
                read += n;
            }
            byte[] head = new byte[read];
            System.arraycopy(buf, 0, head, 0, read);
            return head;
        } catch (Throwable th) {
            return new byte[0];
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static String verdict(byte[] head) {
        if (head == null || head.length == 0) return "没有拿到任何内容";
        String text = new String(head, 0, Math.min(head.length, 128), StandardCharsets.ISO_8859_1)
                .toLowerCase();
        if (text.contains("#extm3u")) {
            return "这是 HLS 清单（m3u8）。清单能拿到，失败多在分片或解密密钥上";
        }
        if (text.contains("<!doctype") || text.contains("<html") || text.contains("<head")
                || text.contains("<body") || text.contains("<?xml")) {
            return VERDICT_WEB_PAGE;
        }
        if (text.startsWith("{") || text.startsWith("[")) {
            return "返回的是 JSON 文本，不是视频（接口报错或链接已过期）";
        }
        if (text.startsWith("riff") && head.length > 11
                && "AVI ".equals(new String(head, 8, 4, StandardCharsets.ISO_8859_1))) {
            return "这是 AVI 文件（Exo 没有 AVI 解析器；IJK 也失败说明内置内核缺这个编码）";
        }
        if (text.startsWith(".rmf")) {
            return "这是 RMVB/RM 文件（Exo 不支持；IJK 需要软件解码）";
        }
        if (head.length > 4 && head[0] == 0x1A && head[1] == 0x45 && head[2] == (byte) 0xDF && head[3] == (byte) 0xA3) {
            return "这是 MKV/WebM 文件";
        }
        if (text.startsWith("flv")) {
            return "这是 FLV 文件";
        }
        if (head.length > 12 && "ftyp".equals(new String(head, 4, 4, StandardCharsets.ISO_8859_1))) {
            return "这是 MP4/MOV 文件（容器没问题，失败原因在编码或请求上）";
        }
        if (head.length > 1 && (head[0] & 0xFF) == 0x47) {
            return "这是 MPEG-TS 流";
        }
        if (head.length > 4 && head[0] == 'P' && head[1] == 'K' && head[2] == 3 && head[3] == 4) {
            return "返回的是 zip 压缩包，不是可播地址";
        }
        return null;
    }

    private static String printable(byte[] head, int max) {
        if (head == null) return "";
        StringBuilder sb = new StringBuilder();
        int limit = Math.min(head.length, max);
        for (int i = 0; i < limit; i++) {
            int b = head[i] & 0xFF;
            if (b >= 32 && b <= 126) {
                sb.append((char) b);
            } else if (b == '\n' || b == '\r') {
                sb.append(' ');
            } else {
                sb.append('·');
            }
        }
        return sb.toString();
    }
}
