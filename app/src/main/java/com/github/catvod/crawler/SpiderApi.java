package com.github.catvod.crawler;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 老版 catvod 的「宿主能力」接口。
 *
 * <p>2020 年前后的 csp.jar 里，爬虫不直接读宿主的 {@code com.github.catvod.Proxy}，
 * 而是让宿主把端口/地址这类信息通过 {@code Spider.initApi(SpiderApi)} 注入进来：</p>
 *
 * <pre>
 *   private static String port;
 *   public void initApi(SpiderApi api) { port = api.getPort(); }
 *   // 之后拼 m3u8 代理地址：api.getAddress(false) + "/proxy?do=m3u8&amp;url=..."
 * </pre>
 *
 * <p>新版 catvod / fongmi 已经删掉这个类，所以宿主里通常没有它。老 jar 一旦引用到就是
 * {@code NoClassDefFoundError}，表现为「源能加载、点进去没数据」或「能搜到剧、播放黑屏」。
 * 这里按 jar 里实际用到的 5 个成员补齐。</p>
 *
 * <p>刻意写成<b>普通类而非抽象类</b>：不同年份的 jar 对这个类的成员集合不完全一致，
 * 做成抽象类时宿主多出来的抽象方法会让 jar 里继承它的类 {@code AbstractMethodError}；
 * 普通类 + 默认实现则任何组合都不会崩。</p>
 */
public class SpiderApi {

    /** 本地服务基地址（不含 /proxy 路径），jar 里通常用它拼 {@code + "/proxy?do=xxx"} */
    public String getAddress(boolean local) {
        return com.github.catvod.Proxy.getBase(local);
    }

    /** 本地服务端口，jar 里可能直接拼 {@code 127.0.0.1:port} */
    public String getPort() {
        return String.valueOf(com.github.catvod.Proxy.getPort());
    }

    /** 0=横屏 1=竖屏，老 jar 用来决定播放器方向 */
    public int getScreenOrientation() {
        return 0;
    }

    public void log(String msg) {
        try {
            com.github.tvbox.osc.util.LOG.i("SpiderApi", String.valueOf(msg));
        } catch (Throwable ignored) {
        }
    }

    /**
     * lrc 歌词转 srt 字幕。老 jar 在 playerContent 里直接拿它当字幕内容用，
     * 原样返回 lrc 会让播放器解析出全零时间轴（字幕不出来），所以这里真做转换。
     */
    public String lrcToSrt(String lrc) {
        if (lrc == null || lrc.isEmpty()) return "";
        try {
            Pattern pattern = Pattern.compile("\\[(\\d{1,3}):(\\d{1,2})(?:[.:](\\d{1,3}))?]");
            String[] lines = lrc.split("\\r?\\n");
            List<long[]> starts = new ArrayList<>();
            List<String> texts = new ArrayList<>();
            for (String line : lines) {
                if (line == null) continue;
                Matcher m = pattern.matcher(line);
                long start = -1;
                int end = 0;
                while (m.find()) {
                    long min = Long.parseLong(m.group(1));
                    long sec = Long.parseLong(m.group(2));
                    String frac = m.group(3);
                    long ms = 0;
                    if (frac != null) {
                        if (frac.length() == 1) ms = Long.parseLong(frac) * 100;
                        else if (frac.length() == 2) ms = Long.parseLong(frac) * 10;
                        else ms = Long.parseLong(frac);
                    }
                    if (start < 0) start = min * 60000 + sec * 1000 + ms;
                    end = m.end();
                }
                if (start < 0) continue;
                String text = line.substring(end).trim();
                if (text.isEmpty()) continue;
                starts.add(new long[]{start});
                texts.add(text);
            }
            if (starts.isEmpty()) return "";
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < starts.size(); i++) {
                long from = starts.get(i)[0];
                long to = i + 1 < starts.size() ? starts.get(i + 1)[0] : from + 2000L;
                if (to <= from) to = from + 1000L;
                sb.append(i + 1).append('\n');
                sb.append(fmt(from)).append(" --> ").append(fmt(to)).append('\n');
                sb.append(texts.get(i)).append("\n\n");
            }
            return sb.toString();
        } catch (Throwable th) {
            return "";
        }
    }

    private static String fmt(long ms) {
        long h = ms / 3600000L;
        long m = (ms % 3600000L) / 60000L;
        long s = (ms % 60000L) / 1000L;
        long r = ms % 1000L;
        return String.format(java.util.Locale.US, "%02d:%02d:%02d,%03d", h, m, s, r);
    }
}
