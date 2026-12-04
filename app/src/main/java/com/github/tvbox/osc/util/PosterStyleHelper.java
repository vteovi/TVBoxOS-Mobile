package com.github.tvbox.osc.util;

import java.util.HashMap;
import java.util.Map;

import com.github.tvbox.osc.ui.adapter.GridAdapter;
import com.orhanobut.hawk.Hawk;

/**
 * 海报样式（替代旧的「横版海报」开关）。
 *
 * <ul>
 *     <li>{@link #STYLE_PORTRAIT}：竖向 2:3，居中裁切铺满卡片（默认）</li>
 *     <li>{@link #STYLE_LANDSCAPE}：横向 16:9，居中裁切铺满卡片</li>
 *     <li>{@link #STYLE_WATERFALL}：瀑布流，按图片原始比例显示、不裁切，卡片高度随图片变化</li>
 * </ul>
 *
 * <p>卡片布局（{@code PosterCardLayout}/{@code RatioShadowLayout}）在 measure 阶段会被高频调用，
 * 所以样式在内存里缓存一份，切换时统一失效；旧版本的 {@code LANDSCAPE_CARD} 在首次读取时自动迁移。
 */
public final class PosterStyleHelper {

    public static final int STYLE_PORTRAIT = 0;
    public static final int STYLE_LANDSCAPE = 1;
    public static final int STYLE_WATERFALL = 2;

    /** -1 表示尚未读取 */
    private static volatile int sStyle = -1;

    /**
     * 样式版本号：每切换一次 +1。
     *
     * <p>网列表据此判断自己是不是还停在旧样式上——切换时只立即重排当前可见的分栏，
     * 其余分栏等切过去（onFragmentResume）再按新样式重建，免得一次点击把所有分栏的
     * 卡片都重新绑定、重新解码，点下去要顿一下。
     */
    private static volatile int sGeneration = 0;

    /**
     * 瀑布流：图片地址 → 高/宽 比例。
     *
     * <p>瀑布流需要提前知道卡片高度，否则图片加载完高度一变，列表要重排、观感很跳。
     * 这里把第一次加载得到的比例记下来，滑动复用同一部片子时直接用。
     */
    private static final Map<String, Float> sRatioCache = new HashMap<>();

    private PosterStyleHelper() {
    }

    public static int getStyle() {
        int style = sStyle;
        if (style >= 0) return style;
        style = loadStyle();
        sStyle = style;
        return style;
    }

    private static int loadStyle() {
        if (Hawk.contains(HawkConfig.POSTER_STYLE)) {
            int style = Hawk.get(HawkConfig.POSTER_STYLE, STYLE_PORTRAIT);
            return style >= STYLE_PORTRAIT && style <= STYLE_WATERFALL ? style : STYLE_PORTRAIT;
        }
        // 老版本只有「横版海报」开关，读一次就迁移成新键
        int style = Hawk.get(HawkConfig.LANDSCAPE_CARD, false) ? STYLE_LANDSCAPE : STYLE_PORTRAIT;
        Hawk.put(HawkConfig.POSTER_STYLE, style);
        return style;
    }

    public static void setStyle(int style) {
        if (style < STYLE_PORTRAIT || style > STYLE_WATERFALL) style = STYLE_PORTRAIT;
        Hawk.put(HawkConfig.POSTER_STYLE, style);
        // 兼容旧键：备份恢复、外部读取等处还在用
        Hawk.put(HawkConfig.LANDSCAPE_CARD, style == STYLE_LANDSCAPE);
        invalidate();
    }

    /** 清掉内存缓存，让下一次读取重新走 Hawk（备份恢复、切换样式后调用） */
    public static void invalidate() {
        sStyle = -1;
        sGeneration++;
        GridAdapter.resetDecodeSize();
    }

    /** 当前样式版本号，用于判断某个列表是否需要按新样式重排 */
    public static int styleGeneration() {
        return sGeneration;
    }

    /** 视图切换按钮：竖向 → 横向 → 瀑布流 → 竖向 */
    public static int nextStyle(int style) {
        return (style + 1) % 3;
    }

    public static boolean isWaterfall() {
        return getStyle() == STYLE_WATERFALL;
    }

    public static boolean isLandscape() {
        return getStyle() == STYLE_LANDSCAPE;
    }

    public static String name(int style) {
        switch (style) {
            case STYLE_LANDSCAPE:
                return "横向";
            case STYLE_WATERFALL:
                return "瀑布流";
            default:
                return "竖向";
        }
    }

    public static int iconRes(int style) {
        switch (style) {
            case STYLE_LANDSCAPE:
                return com.github.tvbox.osc.R.drawable.ic_poster_landscape;
            case STYLE_WATERFALL:
                return com.github.tvbox.osc.R.drawable.ic_poster_waterfall;
            default:
                return com.github.tvbox.osc.R.drawable.ic_poster_portrait;
        }
    }

    /** 取已记录的图片比例（高/宽），没有则返回 0 */
    public static float getCachedRatio(String url) {
        if (url == null) return 0f;
        Float ratio = sRatioCache.get(url);
        return ratio == null ? 0f : ratio;
    }

    /** 记录图片比例（高/宽），用于瀑布流提前定高 */
    public static void putCachedRatio(String url, float ratio) {
        if (url == null || ratio <= 0.05f || ratio > 10f) return;
        if (sRatioCache.size() > 800) sRatioCache.clear();
        sRatioCache.put(url, ratio);
    }
}
