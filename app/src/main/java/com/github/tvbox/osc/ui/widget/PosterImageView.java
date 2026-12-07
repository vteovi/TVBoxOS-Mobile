package com.github.tvbox.osc.ui.widget;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.drawable.Drawable;
import android.util.AttributeSet;
import android.view.ViewGroup;
import android.widget.ImageView;

import androidx.annotation.Nullable;

/**
 * 海报专用 ImageView：拦截「替换图片」引起的 requestLayout 冒泡。
 *
 * <p>{@code ImageView.setImageDrawable/setImageBitmap/setImageResource} 内部都会调用
 * {@code requestLayout()}，哪怕自身宽高是由父布局决定的（match_parent）也照样向上冒泡，
 * 最终让 RecyclerView 在下一帧做一次**整屏** measure/layout（所有可见 item 重新测量）。
 *
 * <p>滑动时海报是异步加载完成的，这次整屏布局恰好插在滑动的某一帧里，表现就是
 * 「图片刚加载出来那一刻掉帧」，而已加载过的内容回看时（内存缓存同步命中、布局在 bind
 * 期间一起完成）反而顺滑。
 *
 * <p>这里在 setImage* 调用期间忽略 requestLayout（只重绘）：替换图片不会改变 ImageView
 * 的尺寸，无需重新布局。宽或高为 WRAP_CONTENT 时不拦截，避免影响自适应场景。
 */
public class PosterImageView extends ImageView {

    /** 瀑布流：按图片原始比例定高，不再由父布局按 2:3 / 16:9 裁切 */
    private boolean waterfall = false;
    /** 瀑布流下的「高 / 宽」比例；未知时按竖版 3:2 占位，图片加载完再由适配器校正 */
    private float waterfallRatio = 1.5f;

    private boolean suppressLayoutRequest;

    public PosterImageView(Context context) {
        super(context);
    }

    public PosterImageView(Context context, @Nullable AttributeSet attrs) {
        super(context, attrs);
    }

    public PosterImageView(Context context, @Nullable AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
    }

    @Override
    public void setImageDrawable(@Nullable Drawable drawable) {
        suppressLayoutRequest = true;
        try {
            super.setImageDrawable(drawable);
        } finally {
            suppressLayoutRequest = false;
        }
    }

    @Override
    public void setImageBitmap(Bitmap bm) {
        suppressLayoutRequest = true;
        try {
            super.setImageBitmap(bm);
        } finally {
            suppressLayoutRequest = false;
        }
    }

    @Override
    public void setImageResource(int resId) {
        suppressLayoutRequest = true;
        try {
            super.setImageResource(resId);
        } finally {
            suppressLayoutRequest = false;
        }
    }

    /**
     * 切换是否按原始比例显示。
     *
     * @param waterfall true 瀑布流：高度由图片比例决定，卡片不裁切
     * @param ratio     高/宽 比例，0 表示未知（先按竖版占位）
     */
    public void applyWaterfall(boolean waterfall, float ratio) {
        this.waterfall = waterfall;
        if (ratio > 0.05f) this.waterfallRatio = ratio;

        int targetHeight = waterfall
                ? ViewGroup.LayoutParams.WRAP_CONTENT
                : ViewGroup.LayoutParams.MATCH_PARENT;
        ViewGroup.LayoutParams lp = getLayoutParams();
        if (lp != null && lp.height != targetHeight) {
            lp.height = targetHeight;
            setLayoutParams(lp);
        }
        // 瀑布流不能裁切：FIT_CENTER 完整显示整张图；顺排仍铺满裁切
        setScaleType(waterfall ? ScaleType.FIT_CENTER : ScaleType.CENTER_CROP);
        requestLayout();
    }

    /** 图片加载完成后校正比例（瀑布流下高度会随之微调） */
    public void setWaterfallRatio(float ratio) {
        if (!waterfall || ratio <= 0.05f) return;
        if (Math.abs(ratio - waterfallRatio) < 0.02f) return;
        waterfallRatio = ratio;
        requestLayout();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        if (waterfall) {
            int width = MeasureSpec.getSize(widthMeasureSpec);
            if (width > 0) {
                // 宽度由列宽决定，高度按原始比例算：不裁切、不变形
                int height = Math.max(1, Math.round(width * waterfallRatio));
                setMeasuredDimension(width, height);
                return;
            }
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
    }

    @Override
    public void requestLayout() {
        if (suppressLayoutRequest && sizeFixedByParent()) {
            // 尺寸不受图片影响，只重绘即可
            invalidate();
            return;
        }
        super.requestLayout();
    }

    /**
     * 宽高都不是 WRAP_CONTENT 时，说明尺寸由父布局或固定值决定，替换图片不会改变尺寸。
     */
    private boolean sizeFixedByParent() {
        // 瀑布流的高度依赖图片本身，必须放行 requestLayout 让卡片跟着图片重新测量
        if (waterfall) return false;
        ViewGroup.LayoutParams lp = getLayoutParams();
        return lp == null
                || (lp.width != ViewGroup.LayoutParams.WRAP_CONTENT
                && lp.height != ViewGroup.LayoutParams.WRAP_CONTENT);
    }
}
