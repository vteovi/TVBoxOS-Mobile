package com.github.tvbox.osc.ui.widget;

import android.content.Context;
import android.util.AttributeSet;

import com.github.tvbox.osc.util.PosterStyleHelper;
import com.lihang.ShadowLayout;

/**
 * 首页海报卡片根布局：按比例自动计算高度。
 *
 * 默认 2:3 竖版海报（宽:高 = 2:3）。海报样式为「横向」时全局使用
 * 16:9 横版比例（竖屏/横屏都生效）。在 onMeasure 阶段直接根据宽度定高度，
 * 避免 inflate 后先按 XML 默认高度绘制、再纠正导致的"海报弹高"闪烁。
 */
public class RatioShadowLayout extends ShadowLayout {

    /**
     * 设置里切换海报样式后调用，让下一次 measure 重新读取最新设置
     * （样式缓存由 {@link PosterStyleHelper} 负责，这里只是语义入口）。
     */
    public static void invalidateRatioCache() {
        PosterStyleHelper.invalidate();
    }

    public RatioShadowLayout(Context context) {
        super(context);
    }

    public RatioShadowLayout(Context context, AttributeSet attrs) {
        super(context, attrs);
    }

    public RatioShadowLayout(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int widthMode = MeasureSpec.getMode(widthMeasureSpec);
        int widthSize = MeasureSpec.getSize(widthMeasureSpec);
        if (widthSize > 0 && widthMode != MeasureSpec.UNSPECIFIED) {
            int height;
            if (PosterStyleHelper.isLandscape()) {
                // 横版 16:9：高 = 宽 * 9 / 16
                height = widthSize * 9 / 16;
            } else {
                // 竖版 2:3（瀑布流由适配器接管高度，这里只是兜底）
                height = widthSize * 3 / 2;
            }
            super.onMeasure(widthMeasureSpec,
                    MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY));
        } else {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        }
    }

}
