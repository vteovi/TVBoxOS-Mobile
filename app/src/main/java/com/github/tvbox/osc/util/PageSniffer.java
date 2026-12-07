package com.github.tvbox.osc.util;

import android.text.TextUtils;

import com.lzy.okgo.OkGo;
import com.lzy.okgo.callback.AbsCallback;
import com.lzy.okgo.model.Response;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okio.BufferedSource;

/**
 * 播放页源码取直链。
 *
 * <p>为什么需要它：爬虫的 {@code playerContent} 返回 {@code parse=1} + 播放页地址时，
 * TVBox 生态的默认做法是把页面丢给「解析接口」（jx）或 WebView 嗅探。但很多站的播放页
 * HTML 里其实<b>直接写着 m3u8/mp4 地址</b>（{@code var url = "https://…/index.m3u8"}、
 * {@code <source src="…">}、{@code jwplayer().setup({file: "…"})}），
 * 一个 GET 就能拿到，既不用开网页给用户看广告，也不用依赖第三方解析接口是否还活着。</p>
 *
 * <p>抓取范围刻意收窄，避免瞎猜：</p>
 * <ul>
 *   <li>只认带媒体扩展名的绝对/协议相对地址（{@code m3u8/mp4/flv/m4v/mpd}）；</li>
 *   <li>页面里没有就再看最多 2 个同层 {@code <iframe>}（播放器常嵌在 iframe 里）；</li>
 *   <li>HTML 只读前 1MB，超时沿用全局 OkGo 配置；</li>
 *   <li>不做 JS 执行、不做加密/混淆还原——那是 WebView 嗅探的活，这里只负责「一眼能看见的」。</li>
 * </ul>
 */
public final class PageSniffer {

    /** 取消用的 tag：换集/退出时 {@code OkGo.cancelTag(TAG)} */
    public static final String TAG = "page_sniff";

    /** 最多跟两层 iframe */
    private static final int MAX_DEPTH = 1;
    /** 每层最多看 2 个 iframe */
    private static final int MAX_IFRAME = 2;
    /** HTML 只读前 1MB：播放页源码极少超过这个量级，超出的部分多半是内联脚本噪声 */
    private static final int MAX_HTML = 1024 * 1024;

    private static final Pattern MEDIA = Pattern.compile(
            "(?i)(?:https?:)?//[^\\s\"'\\\\<>()\\[\\]{}]+?\\.(?:m3u8|mp4|flv|m4v|mpd)"
                    + "(?:\\?[^\\s\"'\\\\<>()\\[\\]{}]*)?");

    private static final Pattern IFRAME = Pattern.compile(
            "(?i)<iframe[^>]+?src\\s*=\\s*[\"']([^\"']+)[\"']");

    private static final Pattern HREF = Pattern.compile(
            "(?i)href\\s*=\\s*[\"']([^\"']{2,300})[\"']");

    /**
     * 被 percent-encoding 的绝对地址：{@code https%3A%2F%2Fhost%2Findex.m3u8}。
     *
     * <p>苹果CMS 的播放页把真正的地址塞在 {@code var player_aaaa={"url":"…"}} 里，
     * 整串是编码过的，里面有 {@code .m3u8} 却没有 {@code //}，只看原文会漏掉。</p>
     */
    private static final Pattern ENCODED_URL = Pattern.compile(
            "(?i)https?%3A%2F%2F[\\w%\\-._~:/?#\\[\\]@!$&'()*+,;=]+");

    /** 一次发现最多试几个播放页，防止在导航链接上打转 */
    private static final int MAX_PLAY_PAGE = 4;

    private PageSniffer() {
    }

    public interface Callback {
        /**
         * 找到可播地址。
         *
         * @param mediaUrl 直链
         * @param headers  播放器请求这个直链时要带的头（Referer/UA），可能为空表
         */
        void onFound(String mediaUrl, HashMap<String, String> headers);

        /** 页面和它的 iframe 里都没找到直链；{@code reason} 只用于日志与诊断文案 */
        void onNone(String reason);
    }

    /**
     * 抓 {@code pageUrl} 的源码找直链。
     *
     * <p>回调可能在工作线程，调用方需要自己切回主线程。</p>
     *
     * @param pageUrl  播放页地址
     * @param userAgent 抓页面用的 UA（空则用接口 UA）
     * @param extra    额外的请求头（爬虫给的 header，可空）
     */
    public static void sniff(String pageUrl, String userAgent, HashMap<String, String> extra,
                             Callback callback) {
        if (TextUtils.isEmpty(pageUrl) || callback == null) {
            if (callback != null) callback.onNone("没有页面地址");
            return;
        }
        String ua = TextUtils.isEmpty(userAgent) ? com.github.tvbox.osc.api.ApiConfig.apiUserAgent() : userAgent;
        fetch(pageUrl, MAX_DEPTH, null, ua, extra, callback);
    }

    /** 取消所有还在跑的页面抓取 */
    public static void cancel() {
        try {
            OkGo.getInstance().cancelTag(TAG);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 从「详情页 / 站点首页」这类<b>非播放页</b>出发找直链：先找播放页，再抓播放页源码。
     *
     * <p>为什么需要它：Python 爬虫的 {@code detailContent} 解析播放列表失败时，
     * 常常把每一集的地址直接写成 {@code self.host}（站点根地址），{@code playerContent}
     * 拿着这个地址再去请求一次首页，同样解析不出来，最后返回的还是根地址。
     * 这种源在播放器里只会得到「返回的是网页」。此时脚本已经没救了，但页面本身是真的 ——
     * 用 App 自己的 OkHttp 把「详情页 → 播放页 → m3u8」这条路走一遍，往往能直接播。</p>
     *
     * @param seedUrl 起点页面（详情页最好；退而求其次用爬虫返回的地址）
     * @param vodId   影片 id，用来在页面里认领「属于这一部片」的播放链接，可空
     */
    public static void discover(String seedUrl, String vodId, String userAgent,
                                HashMap<String, String> extra, final Callback callback) {
        if (TextUtils.isEmpty(seedUrl) || callback == null) {
            if (callback != null) callback.onNone("没有可用的页面地址");
            return;
        }
        final String ua = TextUtils.isEmpty(userAgent) ? com.github.tvbox.osc.api.ApiConfig.apiUserAgent() : userAgent;
        loadHtml(seedUrl, ua, extra, new HtmlCallback() {
            @Override
            public void onHtml(String html) {
                List<String> found = scan(html, seedUrl);
                if (!found.isEmpty()) {
                    callback.onFound(found.get(0), mediaHeaders(seedUrl, ua));
                    return;
                }
                List<String> pages = playPages(html, seedUrl, vodId);
                if (pages.isEmpty()) {
                    callback.onNone("页面里没有播放页链接");
                    return;
                }
                tryPages(pages, 0, ua, extra, callback);
            }

            @Override
            public void onFail(String reason) {
                callback.onNone(reason);
            }
        });
    }

    /** 逐个试播放页，第一个扫到直链就返回 */
    private static void tryPages(final List<String> pages, final int index, final String ua,
                                 final HashMap<String, String> extra, final Callback callback) {
        if (index >= pages.size()) {
            callback.onNone("播放页里没有直链");
            return;
        }
        sniff(pages.get(index), ua, extra, new Callback() {
            @Override
            public void onFound(String mediaUrl, HashMap<String, String> headers) {
                callback.onFound(mediaUrl, headers);
            }

            @Override
            public void onNone(String reason) {
                tryPages(pages, index + 1, ua, extra, callback);
            }
        });
    }

    private interface HtmlCallback {
        void onHtml(String html);

        void onFail(String reason);
    }

    /** 只取 HTML，不做分析：discover 的第一步 */
    private static void loadHtml(final String url, final String ua,
                                 final HashMap<String, String> extra, final HtmlCallback callback) {
        final HashMap<String, String> headers = new HashMap<>();
        if (extra != null) headers.putAll(extra);
        if (!TextUtils.isEmpty(ua)) headers.put("User-Agent", ua);
        try {
            OkGo.<String>get(url)
                    .tag(TAG)
                    .headers(toHttpHeaders(headers))
                    .execute(new AbsCallback<String>() {
                        @Override
                        public String convertResponse(okhttp3.Response response) throws Throwable {
                            if (response.body() == null) return "";
                            BufferedSource source = response.body().source();
                            try {
                                source.request(MAX_HTML);
                                return source.buffer().snapshot().utf8();
                            } finally {
                                try {
                                    source.close();
                                } catch (Throwable ignored) {
                                }
                            }
                        }

                        @Override
                        public void onSuccess(Response<String> response) {
                            callback.onHtml(response.body() == null ? "" : response.body());
                        }

                        @Override
                        public void onError(Response<String> response) {
                            super.onError(response);
                            Throwable th = response.getException();
                            callback.onFail("页面请求失败：" + (th == null ? "未知" : String.valueOf(th.getMessage())));
                        }
                    });
        } catch (Throwable th) {
            callback.onFail("页面请求异常：" + th.getMessage());
        }
    }

    /**
     * 从详情页 HTML 里挑出候选播放页。
     *
     * <p>不追求精确：站点模板千差万别，先用「像播放页的名字」筛一遍
     * （vodplay / play / player / -1-1.html / vid=），再用影片 id 兜一层，
     * 剩下的交给 {@link #scan(String, String)} 判断页面里有没有 m3u8。</p>
     */
    static List<String> playPages(String html, String baseUrl, String vodId) {
        List<String> result = new ArrayList<>();
        if (TextUtils.isEmpty(html)) return result;
        String id = TextUtils.isEmpty(vodId) ? "" : vodId.trim().toLowerCase(Locale.ROOT);
        LinkedHashSet<String> set = new LinkedHashSet<>();
        Matcher matcher = HREF.matcher(html);
        while (matcher.find() && set.size() < MAX_PLAY_PAGE) {
            String abs = resolve(baseUrl, matcher.group(1));
            if (TextUtils.isEmpty(abs)) continue;
            String lower = abs.toLowerCase(Locale.ROOT);
            if (!lower.startsWith("http")) continue;
            if (abs.equalsIgnoreCase(baseUrl)) continue;
            // 详情页自己、静态资源：都不是播放页
            if (lower.contains("voddetail") || lower.contains("/detail")
                    || lower.endsWith(".css") || lower.endsWith(".js") || lower.endsWith(".jpg")
                    || lower.endsWith(".png") || lower.endsWith(".gif") || lower.endsWith(".ico")) {
                continue;
            }
            boolean named = lower.contains("vodplay") || lower.contains("/play")
                    || lower.contains("player") || lower.contains("-1-1.")
                    || lower.contains("vid=");
            boolean idHit = !id.isEmpty() && lower.contains(id);
            if (!named && !idHit) continue;
            set.add(abs);
        }
        result.addAll(set);
        // 名字最像播放页的排前面：m3u8 多半就在第一个
        result.sort((a, b) -> pageRank(b) - pageRank(a));
        return result;
    }

    private static int pageRank(String url) {
        String lower = url.toLowerCase(Locale.ROOT);
        int score = 0;
        if (lower.contains(".m3u8")) score += 100;
        if (lower.contains("vodplay")) score += 10;
        if (lower.contains("/play")) score += 5;
        return score;
    }

    private static void fetch(final String url, final int depth, final String referer,
                              final String ua, final HashMap<String, String> extra,
                              final Callback callback) {
        final HashMap<String, String> headers = new HashMap<>();
        if (extra != null) headers.putAll(extra);
        if (!TextUtils.isEmpty(referer)) headers.put("Referer", referer);
        if (!TextUtils.isEmpty(ua)) headers.put("User-Agent", ua);
        try {
            OkGo.<String>get(url)
                    .tag(TAG)
                    .headers(toHttpHeaders(headers))
                    .execute(new AbsCallback<String>() {
                        @Override
                        public String convertResponse(okhttp3.Response response) throws Throwable {
                            if (response.body() == null) return "";
                            // 只取前 1MB：播放页源码都很小，超大页面读全了也没用还占内存
                            BufferedSource source = response.body().source();
                            try {
                                source.request(MAX_HTML);
                                return source.buffer().snapshot().utf8();
                            } finally {
                                try {
                                    source.close();
                                } catch (Throwable ignored) {
                                }
                            }
                        }

                        @Override
                        public void onSuccess(Response<String> response) {
                            String html = response.body() == null ? "" : response.body();
                            List<String> found = scan(html, url);
                            if (!found.isEmpty()) {
                                callback.onFound(found.get(0), mediaHeaders(url, ua));
                                return;
                            }
                            if (depth <= 0) {
                                callback.onNone("页面源码里没有直链");
                                return;
                            }
                            List<String> frames = frames(html, url);
                            if (frames.isEmpty()) {
                                callback.onNone("页面源码里没有直链");
                                return;
                            }
                            fetchFrames(frames, 0, depth - 1, url, ua, extra, callback);
                        }

                        @Override
                        public void onError(Response<String> response) {
                            super.onError(response);
                            Throwable th = response.getException();
                            callback.onNone("页面请求失败：" + (th == null ? "未知" : String.valueOf(th.getMessage())));
                        }
                    });
        } catch (Throwable th) {
            callback.onNone("页面请求异常：" + th.getMessage());
        }
    }

    private static com.lzy.okgo.model.HttpHeaders toHttpHeaders(HashMap<String, String> source) {
        com.lzy.okgo.model.HttpHeaders headers = new com.lzy.okgo.model.HttpHeaders();
        if (source != null) {
            for (java.util.Map.Entry<String, String> entry : source.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    headers.put(entry.getKey(), entry.getValue());
                }
            }
        }
        return headers;
    }

    /** 逐个试 iframe，第一个拿到直链就返回 */
    private static void fetchFrames(final List<String> frames, final int index, final int depth,
                                    final String referer, final String ua,
                                    final HashMap<String, String> extra, final Callback callback) {
        if (index >= frames.size()) {
            callback.onNone("页面和它的 iframe 里都没有直链");
            return;
        }
        fetch(frames.get(index), depth, referer, ua, extra, new Callback() {
            @Override
            public void onFound(String mediaUrl, HashMap<String, String> headers) {
                callback.onFound(mediaUrl, headers);
            }

            @Override
            public void onNone(String reason) {
                fetchFrames(frames, index + 1, depth, referer, ua, extra, callback);
            }
        });
    }

    /** 从 HTML 里扫媒体地址，m3u8 排最前 */
    static List<String> scan(String html, String baseUrl) {
        List<String> result = new ArrayList<>();
        if (TextUtils.isEmpty(html)) return result;
        // JSON 里的斜杠常被转义成 \/，HTML 里的查询串常带 &amp;，不还原就会扫出半截地址
        String text = html.replace("\\/", "/").replace("&amp;", "&");
        LinkedHashSet<String> set = new LinkedHashSet<>();
        Matcher matcher = MEDIA.matcher(text);
        while (matcher.find()) {
            String abs = resolve(baseUrl, matcher.group());
            if (TextUtils.isEmpty(abs)) continue;
            if (abs.equalsIgnoreCase(baseUrl)) continue;
            set.add(abs);
        }
        // 编码过的地址还原后再扫一遍（苹果CMS 的 player_aaaa 就长这样）
        Matcher encoded = ENCODED_URL.matcher(text);
        while (encoded.find() && set.size() < 8) {
            try {
                String decoded = java.net.URLDecoder.decode(encoded.group(), "UTF-8");
                Matcher inner = MEDIA.matcher(decoded);
                if (!inner.find()) continue;
                String abs = resolve(baseUrl, inner.group());
                if (TextUtils.isEmpty(abs)) continue;
                if (abs.equalsIgnoreCase(baseUrl)) continue;
                set.add(abs);
            } catch (Throwable ignored) {
            }
        }
        result.addAll(set);
        result.sort((a, b) -> rank(a) - rank(b));
        return result;
    }

    private static int rank(String url) {
        String lower = url.toLowerCase(Locale.ROOT);
        if (lower.contains(".m3u8")) return 0;
        if (lower.contains(".mp4")) return 1;
        if (lower.contains(".mpd")) return 2;
        return 3;
    }

    private static List<String> frames(String html, String baseUrl) {
        List<String> result = new ArrayList<>();
        if (TextUtils.isEmpty(html)) return result;
        Matcher matcher = IFRAME.matcher(html);
        while (matcher.find() && result.size() < MAX_IFRAME) {
            String src = matcher.group(1) == null ? "" : matcher.group(1).trim();
            if (TextUtils.isEmpty(src)) continue;
            String lower = src.toLowerCase(Locale.ROOT);
            if (lower.startsWith("javascript:") || lower.startsWith("about:")
                    || lower.startsWith("data:") || lower.startsWith("blob:")) {
                continue;
            }
            String abs = resolve(baseUrl, src);
            if (!TextUtils.isEmpty(abs) && !abs.equalsIgnoreCase(baseUrl)) result.add(abs);
        }
        return result;
    }

    /** 相对地址 / 协议相对地址 → 绝对地址 */
    private static String resolve(String baseUrl, String ref) {
        if (TextUtils.isEmpty(ref)) return null;
        String value = ref.trim();
        if (value.startsWith("//")) return "https:" + value;
        String lower = value.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://") || lower.startsWith("https://")) return value;
        if (lower.startsWith("data:") || lower.startsWith("blob:") || lower.startsWith("javascript:")) {
            return null;
        }
        try {
            return new java.net.URI(baseUrl).resolve(value).toString();
        } catch (Throwable th) {
            return null;
        }
    }

    /**
     * 播放直链时要带的头。
     *
     * <p>Referer 必须给：大部分站对 m3u8 做防盗链，只认从自己播放页来的请求；
     * 不带 Referer 的表现是播放器报 403，看起来像「地址不对」。</p>
     */
    private static HashMap<String, String> mediaHeaders(String pageUrl, String ua) {
        HashMap<String, String> headers = new HashMap<>();
        headers.put("Referer", pageUrl);
        if (!TextUtils.isEmpty(ua)) headers.put("User-Agent", ua);
        return headers;
    }
}
