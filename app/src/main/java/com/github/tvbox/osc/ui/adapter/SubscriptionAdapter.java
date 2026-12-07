package com.github.tvbox.osc.ui.adapter;

import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import com.blankj.utilcode.util.ColorUtils;
import com.blankj.utilcode.util.LogUtils;
import com.bumptech.glide.Glide;
import com.bumptech.glide.load.engine.DiskCacheStrategy;
import com.chad.library.adapter.base.BaseQuickAdapter;
import com.chad.library.adapter.base.BaseViewHolder;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.api.SubscriptionChecker;
import com.github.tvbox.osc.bean.Subscription;
import com.github.tvbox.osc.bean.VideoFolder;
import com.github.tvbox.osc.bean.VideoInfo;

import java.util.Comparator;
import java.util.List;

public class SubscriptionAdapter extends BaseQuickAdapter<Subscription, BaseViewHolder> {
    /**
     * 正在切换/预取的那条订阅地址。行内状态优先显示「正在加载…」，
     * 免得被上一轮的检测结果盖住，看不出当前到底在加载哪一个。
     */
    private String loadingUrl;

    public SubscriptionAdapter() {
        super(R.layout.item_subscription);
    }

    public void setLoadingUrl(String url) {
        this.loadingUrl = url;
    }

    @Override
    protected void convert(BaseViewHolder helper, Subscription item) {
        helper.setText(R.id.tv_name,item.getName())
        .setText(R.id.tv_url,item.getUrl())
        .setChecked(R.id.cb,item.isChecked())
        .setVisible(R.id.iv_pushpin,item.isTop())
        .setVisible(R.id.iv_del,!item.isBuiltIn());

        if (!item.isBuiltIn()) {
            helper.addOnClickListener(R.id.iv_del);
        }
        TextView tvStatus = helper.getView(R.id.tv_status);
        if (loadingUrl != null && loadingUrl.equals(item.getUrl())) {
            tvStatus.setVisibility(View.VISIBLE);
            tvStatus.setText("正在加载…");
            tvStatus.setTextColor(ContextCompat.getColor(tvStatus.getContext(), R.color.colorPrimary));
        } else {
            applyCheckStatus(tvStatus, item.getUrl());
        }
    }

    /**
     * 行内检测状态：每行都要能看出「等待 / 检测中 / 可用 / 不可用」。
     * 检测过程中列表会不断 notifyDataSetChanged，所以每次 convert 都去检测器里取一次最新状态。
     */
    private void applyCheckStatus(TextView view, String url) {
        if (view == null) return;
        SubscriptionChecker.Item result = SubscriptionChecker.get().getItem(url);
        if (result == null || result.state == SubscriptionChecker.STATE_NONE) {
            view.setVisibility(View.GONE);
            return;
        }
        int colorRes;
        String text;
        if (result.state == SubscriptionChecker.STATE_WAITING) {
            text = "等待检测…";
            colorRes = R.color.text_sub_foreground;
        } else if (result.state == SubscriptionChecker.STATE_RUNNING) {
            text = "检测中…";
            colorRes = R.color.colorPrimary;
        } else if (result.ok) {
            text = result.detail != null && result.detail.startsWith("可用")
                    ? result.detail : "可用 · " + (result.detail == null ? "" : result.detail);
            colorRes = R.color.check_ok;
        } else {
            text = result.detail == null || result.detail.isEmpty()
                    ? "不可用" : "不可用 · " + result.detail;
            colorRes = R.color.red;
        }
        view.setText(text);
        view.setTextColor(ContextCompat.getColor(view.getContext(), colorRes));
        view.setVisibility(View.VISIBLE);
    }

    /**
     * 刷新列表时按置顶和选中状态排序。
     * @param data
     */
    @Override
    public void setNewData(@Nullable List<Subscription> data) {
        if (data!=null){
            data.sort(mComparator);
        }
        super.setNewData(data);
    }

    Comparator<Subscription> mComparator = (s1, s2) -> {
        if (s1.isTop() && !s2.isTop()) {
            return -1;
        } else if (!s1.isTop() && s2.isTop()) {
            return 1;
        } else if (s1.isChecked() && !s2.isChecked()) {
            return -1;
        } else if (!s1.isChecked() && s2.isChecked()) {
            return 1;
        } else {
            return 0;
        }
    };
}
