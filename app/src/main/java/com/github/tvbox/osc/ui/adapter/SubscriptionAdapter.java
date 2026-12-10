package com.github.tvbox.osc.ui.adapter;

import android.text.TextUtils;
import android.view.View;
import android.widget.TextView;

import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import com.chad.library.adapter.base.BaseQuickAdapter;
import com.chad.library.adapter.base.BaseViewHolder;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.api.SubsCacheManager;
import com.github.tvbox.osc.api.SubscriptionChecker;
import com.github.tvbox.osc.bean.Subscription;
import com.github.tvbox.osc.util.SubsCache;

import java.util.Comparator;
import java.util.List;

public class SubscriptionAdapter extends BaseQuickAdapter<Subscription, BaseViewHolder> {
    /**
     * 正在切换/预取的那条订阅地址与它的当前阶段（「正在下载订阅配置…」之类）。
     * 行内状态优先显示这一段，免得被上一轮的检测结果盖住，也代替了以前顶部那条进度条。
     */
    private String loadingUrl;
    private String loadingStage;

    public SubscriptionAdapter() {
        super(R.layout.item_subscription);
    }

    /**
     * 设置「这张卡正在加载」的标记。
     * @param url   正在加载的订阅地址，null = 没有加载中的卡片
     * @param stage 当前阶段文案（可为空，空了就只显示「正在加载…」）
     */
    public void setLoading(String url, String stage) {
        this.loadingUrl = url;
        this.loadingStage = stage;
    }

    @Override
    protected void convert(BaseViewHolder helper, Subscription item) {
        helper.setText(R.id.tv_name,item.getName())
        .setText(R.id.tv_url,item.getUrl())
        .setVisible(R.id.iv_pushpin,item.isTop());

        // 卡片描边跟随「当前使用中的订阅」（背景是 selector，靠 selected 状态切换）
        helper.itemView.setSelected(item.isChecked());

        bindCache(helper, item);
        helper.addOnClickListener(R.id.tv_check_action);

        TextView tvStatus = helper.getView(R.id.tv_status);
        if (loadingUrl != null && loadingUrl.equals(item.getUrl())) {
            tvStatus.setVisibility(View.VISIBLE);
            tvStatus.setText(TextUtils.isEmpty(loadingStage) ? "正在加载…" : "正在加载… · " + loadingStage);
            tvStatus.setTextColor(ContextCompat.getColor(tvStatus.getContext(), R.color.colorPrimary));
        } else {
            applyCheckStatus(tvStatus, item.getUrl());
        }
    }

    /**
     * 缓存状态与「缓存 / 重新缓存」按钮。
     * 内置/本地订阅（assets、clan 本地文件）没有下载成本，不显示缓存按钮。
     */
    private void bindCache(BaseViewHolder helper, Subscription item) {
        TextView info = helper.getView(R.id.tv_cache_info);
        TextView action = helper.getView(R.id.tv_cache_action);
        if (info == null || action == null) return;

        String url = item.getUrl();
        if (!SubsCache.canCache(url)) {
            info.setText("");
            action.setVisibility(View.GONE);
            return;
        }
        action.setVisibility(View.VISIBLE);
        helper.addOnClickListener(R.id.tv_cache_action);

        // 每个订阅各自一条任务，可以同时缓存多个；这里只读自己那条
        SubsCacheManager.Job job = SubsCacheManager.get().getJob(url);
        if (job != null && job.isRunning()) {
            String stage = job.stage == null ? "" : job.stage.trim();
            info.setText(stage.isEmpty() ? "正在缓存…（可随时停止）" : stage);
            info.setTextColor(ContextCompat.getColor(info.getContext(), R.color.colorPrimary));
            // 可点：点了就是停止。后台继续下 + 明确的停止入口
            action.setText("停止");
            action.setAlpha(1f);
            action.setEnabled(true);
            return;
        }
        action.setEnabled(true);
        action.setAlpha(1f);
        String desc = SubsCache.describe(url);
        if (TextUtils.isEmpty(desc)) {
            info.setText("未缓存 · 切换时自动下载");
            info.setTextColor(ContextCompat.getColor(info.getContext(), R.color.text_sub_foreground));
            action.setText("缓存");
        } else {
            info.setText(desc);
            info.setTextColor(ContextCompat.getColor(info.getContext(), R.color.text_sub_foreground));
            action.setText("重新缓存");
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
