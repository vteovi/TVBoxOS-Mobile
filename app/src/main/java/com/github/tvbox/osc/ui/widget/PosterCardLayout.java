package com.github.tvbox.osc.ui.widget;

import android.content.Context;
import android.content.res.TypedArray;
import android.graphics.Outline;
import android.util.AttributeSet;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;

import com.github.tvbox.osc.R;
import com.github.tvbox.osc.util.PosterStyleHelper;

/**
 * 首页 / 搜索结果的海报卡片根布局：按比例定高 + GPU 圆角裁切。
 *
 * <p>为什么不用原来的 {@code ShadowLayout}：它的 {@code dispatchDraw()} 里每次绘制都会
 * {@code new Path()} + {@code Canvas.clipPath()}（软件裁剪）。一屏十几张卡片、每帧都要
 * 重建 Path 再做软件裁剪，快速滑动时是实打实的掉帧来源。
 *
 * <p>卡片其实并不需要阴影（item_grid 从未配置 shadow 属性），ShadowLayout 在这里只承担
 * 「圆角裁切」。改用 {@link #setClipToOutline(boolean)} + {@link ViewOutlineProvider}：
 * 圆角由 RenderThread 在 GPU 上裁切，几乎零成本，视觉与 clipPath 一致。
 *
 * <p>比例由 {@link PosterStyleHelper} 决定：竖向 2:3、横向 16:9。瀑布流模式下卡片高度交给
 * 图片自己（见 {@link PosterImageView}），由适配器调用 {@link #setRatioDisabled(boolean)} 关掉这里的定高。
 * 未适配瀑布流的页面（收藏 / 历史等）保持竖向兜底，不会因为样式切换而布局错乱。
 */
public class PosterCardLayout extends FrameLayout {

    private final float cornerRadius;

    /** true 表示高度交给子 View（瀑布流），这里不再按固定比例定高 */
    private boolean ratioDisabled = false;

    /**
     * 设置里切换海报样式后调用：样式本身由 {@link PosterStyleHelper} 缓存，这里只是让
     * 已创建的卡片重新测量一次。
     */
    public static void invalidateRatioCache() {
        PosterStyleHelper.invalidate();
    }

    public PosterCardLayout(Context context) {
        this(context, null);
    }

    public PosterCardLayout(Context context, AttributeSet attrs) {
        this(context, attrs, 0);
    }

    public PosterCardLayout(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        float radius = 0f;
        if (attrs != null) {
            TypedArray a = context.obtainStyledAttributes(
                    attrs, R.styleable.PosterCardLayout, defStyleAttr, 0);
            radius = a.getDimension(R.styleable.PosterCardLayout_pcCornerRadius, 0f);
            a.recycle();
        }
        cornerRadius = radius;
        if (cornerRadius > 0f) {
            setClipToOutline(true);
            setOutlineProvider(new ViewOutlineProvider() {
                @Override
                public void getOutline(View view, Outline outline) {
                    int w = view.getWidth();
                    int h = view.getHeight();
                    if (w <= 0 || h <= 0) {
                        // 尺寸未定时不提供 outline，系统会视为「无裁剪」，避免卡片被裁空
                        return;
                    }
                    // 半径不能超过短边一半，否则 outline 无效
                    float r = Math.min(cornerRadius, Math.min(w, h) / 2f);
                    outline.setRoundRect(0, 0, w, h, r);
                }
            });
            // 图片内容本身已覆盖整块区域，不需要额外背景
            setWillNotDraw(true);
        }
    }

    /**
     * 瀑布流：关闭「按固定比例定高」，高度由子 View（图片）决定。
     * 列表复用卡片时必须显式传 false 复位。
     */
    public void setRatioDisabled(boolean disabled) {
        if (ratioDisabled == disabled) return;
        ratioDisabled = disabled;
        requestLayout();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int widthMode = MeasureSpec.getMode(widthMeasureSpec);
        int widthSize = MeasureSpec.getSize(widthMeasureSpec);
        if (!ratioDisabled && widthSize > 0 && widthMode != MeasureSpec.UNSPECIFIED) {
            int height;
            if (PosterStyleHelper.isLandscape()) {
                // 横版 16:9：高 = 宽 * 9 / 16
                height = widthSize * 9 / 16;
            } else {
                // 竖版 2:3（瀑布流由适配器关闭定高，这里只是兜底）
                height = widthSize * 3 / 2;
            }
            super.onMeasure(widthMeasureSpec,
                    MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY));
        } else {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
        }
    }
}
