package com.github.tvbox.osc.ui.adapter;

import android.content.Context;
import android.graphics.drawable.Drawable;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.recyclerview.widget.StaggeredGridLayoutManager;

import com.chad.library.adapter.base.BaseQuickAdapter;
import com.chad.library.adapter.base.BaseViewHolder;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.bean.Movie;
import com.github.tvbox.osc.ui.widget.PosterCardLayout;
import com.github.tvbox.osc.ui.widget.PosterImageView;
import com.github.tvbox.osc.util.DefaultConfig;
import com.github.tvbox.osc.util.PosterStyleHelper;
import com.github.tvbox.osc.util.Utils;
import com.squareup.picasso.Callback;
import com.squareup.picasso.Picasso;

import java.util.ArrayList;

/**
 * @author pj567
 * @date :2020/12/21
 * @description:
 */
public class GridAdapter extends BaseQuickAdapter<Movie.Video, BaseViewHolder> {

    /**
     * 记录 ImageView 当前已绑定的图片地址，复用到同一个地址时直接跳过请求。
     */
    private static final int TAG_PIC_URL = R.id.ivThumb;

    /** 海报解码尺寸（按屏幕宽度与列数算，首次计算后缓存） */
    private static int sDecodeW;
    private static int sDecodeH;

    public GridAdapter() {
        super(R.layout.item_grid, new ArrayList<>());

    }

    /**
     * 计算海报解码尺寸。
     *
     * <p>注意这里用 {@code resize} 而不是 {@code fit()}：{@code fit()} 依赖 ImageView 的实时尺寸，
     * 在 RecyclerView 里复用 item 时会反复触发布局与重新请求，滚动时表现为画面抖动；
     * 而完全不指定尺寸又会按原图整张解码，大屏一屏十几张高分辨率海报会明显掉帧。
     * 用「屏宽 / 列数」估算卡片宽度并显式 resize，是两者之间最稳的做法。
     */
    private static void ensureDecodeSize(Context context) {
        if (sDecodeW > 0 && sDecodeH > 0) return;
        int span = Math.max(1, Utils.getPosterSpanCount(context));
        int screenW = context.getResources().getDisplayMetrics().widthPixels;
        int w = Math.max(1, screenW / span);
        sDecodeW = w;
        if (PosterStyleHelper.isWaterfall()) {
            // 瀑布流只约束宽度，高度留给图片原始比例（resize 时传 0 表示不限制）
            sDecodeH = 0;
        } else {
            sDecodeH = PosterStyleHelper.isLandscape()
                    ? Math.max(1, w * 9 / 16) : Math.max(1, w * 3 / 2);
        }
    }

    /**
     * 设置里改了海报尺寸 / 横版比例后调用，让解码尺寸按新布局重新计算。
     */
    public static void resetDecodeSize() {
        sDecodeW = 0;
        sDecodeH = 0;
    }

    /**
     * 瀑布流：按原始比例显示海报（不裁切）。
     *
     * <p>宽度只约束到列宽，高度交给原图比例；已知比例的地址直接用缓存提前定高，
     * 首次加载完成后把比例记下来，滑动回来就不会再跳。
     */
    private void bindWaterfall(PosterImageView ivThumb, String pic, String picTag) {
        float ratio = PosterStyleHelper.getCachedRatio(pic);
        ivThumb.applyWaterfall(true, ratio);
        Picasso.get()
                .load(pic)
                .resize(Math.max(1, sDecodeW), 0)
                .onlyScaleDown()
                .noFade()
                .placeholder(R.drawable.img_loading_placeholder)
                .error(R.drawable.img_loading_placeholder)
                .into(ivThumb, new Callback() {
                    @Override
                    public void onSuccess() {
                        // 复用后地址可能已经变了，回调里必须再确认一次
                        if (!picTag.equals(ivThumb.getTag(TAG_PIC_URL))) return;
                        Drawable d = ivThumb.getDrawable();
                        if (d == null || d.getIntrinsicWidth() <= 0) return;
                        float real = (float) d.getIntrinsicHeight() / d.getIntrinsicWidth();
                        PosterStyleHelper.putCachedRatio(pic, real);
                        ivThumb.setWaterfallRatio(real);
                    }

                    @Override
                    public void onError(Exception e) {
                    }
                });
    }

    /**
     * 瀑布流的「加载更多」footer 要占满整行，否则只会挤在某一列下面。
     * StaggeredGridLayoutManager 不支持 spanSizeLookup，只能在这里按位置 setFullSpan。
     */
    @Override
    public void onBindViewHolder(BaseViewHolder holder, int position) {
        super.onBindViewHolder(holder, position);
        ViewGroup.LayoutParams lp = holder.itemView.getLayoutParams();
        if (lp instanceof StaggeredGridLayoutManager.LayoutParams) {
            ((StaggeredGridLayoutManager.LayoutParams) lp)
                    .setFullSpan(position >= getData().size());
        }
    }

    @Override
    protected void convert(BaseViewHolder helper, Movie.Video item) {

        TextView tvYear = helper.getView(R.id.tvYear);
        if (item.year <= 0) {
            tvYear.setVisibility(View.GONE);
        } else {
            tvYear.setText(String.valueOf(item.year));
            tvYear.setVisibility(View.VISIBLE);
        }

        if (TextUtils.isEmpty(item.note)) {
            helper.setVisible(R.id.tvNote, false);
        } else {
            helper.setVisible(R.id.tvNote, true);
            helper.setText(R.id.tvNote, item.note);
        }
        helper.setText(R.id.tvName, item.name);

        ImageView ivThumb = helper.getView(R.id.ivThumb);
        PosterImageView posterIv = helper.getView(R.id.ivThumb);
        PosterCardLayout card = helper.getView(R.id.posterCard);
        // 瀑布流：卡片不再按固定比例定高，改由图片原始比例决定（不裁切）
        boolean waterfall = PosterStyleHelper.isWaterfall();
        card.setRatioDisabled(waterfall);
        if (!waterfall) {
            posterIv.applyWaterfall(false, 0f);
        }

        if (!TextUtils.isEmpty(item.pic)) {
            item.pic = item.pic.trim();
            String pic = DefaultConfig.checkReplaceProxy(item.pic);
            ensureDecodeSize(ivThumb.getContext());
            // 标记里带上解码尺寸：切换海报样式/尺寸后宽高变了，同一个地址也要按新尺寸重新解码，
            // 否则横版整行的大卡片会继续用竖版的小图，看着一片糊
            String picTag = pic + "@" + sDecodeW + "x" + sDecodeH;
            // 复用池里同一个 View 再次绑同一张图（且尺寸没变）时无需重新请求
            if (!picTag.equals(ivThumb.getTag(TAG_PIC_URL))) {
                ivThumb.setTag(TAG_PIC_URL, picTag);
                if (waterfall) {
                    bindWaterfall(posterIv, pic, picTag);
                } else {
                    //由于部分电视机使用glide报错
                    Picasso.get()
                            .load(pic)
                            // 按估算的显示尺寸解码，避免整张高分辨率原图解码占内存；
                            // onlyScaleDown 很关键：原图本来就比显示尺寸小时保持原样，
                            // 否则 resize 会把小图放大解码（大屏少列数时单张能涨到 4MB），反而更吃内存
                            .resize(sDecodeW, sDecodeH)
                            .onlyScaleDown()
                            .centerCrop()
                            // 关掉 Picasso 默认的 200ms 淡入：一屏十几张海报同时做 alpha 混合动画，
                            // 滑动时每帧都要额外合成，正是“图片刚加载出来那一刻掉帧”的来源之一
                            .noFade()
                            .placeholder(R.drawable.img_loading_placeholder)
                            .error(R.drawable.img_loading_placeholder)
                            .into(ivThumb);
                }
            } else if (waterfall) {
                // 复用到同一张图：比例沿用缓存，避免高度闪一下
                posterIv.applyWaterfall(true, PosterStyleHelper.getCachedRatio(pic));
            }
        } else {
            ivThumb.setTag(TAG_PIC_URL, null);
            if (waterfall) {
                posterIv.applyWaterfall(true, 1.5f);
            }
            ivThumb.setImageResource(R.drawable.img_loading_placeholder);
        }
    }
}
