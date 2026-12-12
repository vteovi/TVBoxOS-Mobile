package com.github.tvbox.osc.util;

import android.text.TextUtils;

import com.github.tvbox.osc.bean.SourceBean;

/**
 * 数据源类型判定与角标文案。
 *
 * <p>判定顺序刻意与 {@code ApiConfig.getCSP()} 保持一致：js → py → jar → type，
 * 保证角标上写的类型就是实际加载蜘蛛时走的那条分支，不会出现「标着 Python 实际跑 jar」。</p>
 */
public final class SourceTypeUtil {

    private SourceTypeUtil() {
    }

    /** 角标短文案，尽量短以免挤占源名称（窄屏列表每列仅约 160dp）。 */
    public static String label(SourceBean source) {
        if (source == null) return "";
        switch (kind(source)) {
            case KIND_JS:
                return "JS";
            case KIND_PY:
                return "Python";
            case KIND_JAR:
                return "Java";
            case KIND_SPIDER:
                return "爬虫";
            case KIND_XML:
                return "XML采集";
            case KIND_JSON:
                return "JSON采集";
            default:
                return "采集站";
        }
    }

    /** 角标背景色（实色，白字），深浅主题下都能看清。返回 0 表示用默认色。 */
    public static int color(SourceBean source) {
        if (source == null) return 0;
        switch (kind(source)) {
            case KIND_JS:
                return 0xFFC79100; // 琥珀
            case KIND_PY:
                return 0xFF2D7DD2; // 蓝
            case KIND_JAR:
                return 0xFFC0392B; // 红
            case KIND_SPIDER:
                return 0xFF7B5EC7; // 紫
            case KIND_XML:
                return 0xFF3D8C5B; // 绿
            case KIND_JSON:
                return 0xFF00838F; // 青
            default:
                return 0xFF757575; // 灰
        }
    }

    private static final int KIND_JS = 1;
    private static final int KIND_PY = 2;
    private static final int KIND_JAR = 3;
    private static final int KIND_SPIDER = 4;
    private static final int KIND_XML = 5;
    private static final int KIND_JSON = 6;
    private static final int KIND_COLLECT = 7;

    private static int kind(SourceBean source) {
        String api = source.getApi();
        // 与 ApiConfig.getCSP 完全同序
        if (!TextUtils.isEmpty(api)) {
            if (api.endsWith(".js") || api.contains(".js?")) return KIND_JS;
            if (com.github.tvbox.osc.util.py.PyLoader.isPython(api)) return KIND_PY;
        }
        if (!TextUtils.isEmpty(source.getJar())) return KIND_JAR;
        int type = source.getType();
        if (type == 3) return KIND_SPIDER; // Spider 但没写 jar：走全局 csp.jar
        if (type == 0) return KIND_XML;
        if (type == 1) return KIND_JSON;
        return KIND_COLLECT;
    }
}
