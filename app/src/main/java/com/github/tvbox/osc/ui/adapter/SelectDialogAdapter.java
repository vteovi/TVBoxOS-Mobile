package com.github.tvbox.osc.ui.adapter;

import android.annotation.SuppressLint;
import android.graphics.Color;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.DiffUtil;
import androidx.recyclerview.widget.ListAdapter;
import androidx.recyclerview.widget.RecyclerView;

import com.blankj.utilcode.util.ColorUtils;
import com.blankj.utilcode.util.ConvertUtils;
import com.github.tvbox.osc.R;
import com.google.android.material.checkbox.MaterialCheckBox;

import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.List;

public class SelectDialogAdapter<T> extends ListAdapter<T, SelectDialogAdapter.SelectViewHolder> {

    class SelectViewHolder extends RecyclerView.ViewHolder {

        public SelectViewHolder(@NonNull @NotNull View itemView) {
            super(itemView);
        }
    }

    public interface SelectDialogInterface<T> {
        void click(T value, int pos);

        String getDisplay(T val);

        /**
         * 可选项右侧的类型角标文字（如「JS爬虫」「采集站」）。返回 null / 空则不显示。
         * 用 default 方法，其他使用本适配器的弹窗（设置、播放器选集等）无需实现。
         */
        default String getBadge(T val) {
            return null;
        }

        /** 角标背景色（ARGB）；返回 0 时用默认主题色。 */
        default int getBadgeColor(T val) {
            return 0;
        }
    }


    public static DiffUtil.ItemCallback<String> stringDiff = new DiffUtil.ItemCallback<String>() {

        @Override
        public boolean areItemsTheSame(@NonNull @NotNull String oldItem, @NonNull @NotNull String newItem) {
            return oldItem.equals(newItem);
        }

        @Override
        public boolean areContentsTheSame(@NonNull @NotNull String oldItem, @NonNull @NotNull String newItem) {
            return oldItem.equals(newItem);
        }
    };


    private ArrayList<T> data = new ArrayList<>();

    private int select = 0;

    private SelectDialogInterface dialogInterface;

    public SelectDialogAdapter(SelectDialogInterface dialogInterface, DiffUtil.ItemCallback diffCallback) {
        super(diffCallback);
        this.dialogInterface = dialogInterface;
    }

    public void setData(List<T> newData, int defaultSelect) {
        data.clear();
        data.addAll(newData);
        select = defaultSelect;
        notifyDataSetChanged();
    }

    @Override
    public int getItemCount() {
        return data.size();
    }


    @Override
    public SelectDialogAdapter.SelectViewHolder onCreateViewHolder(@NonNull @NotNull ViewGroup parent, int viewType) {
        return new SelectDialogAdapter.SelectViewHolder(LayoutInflater.from(parent.getContext()).inflate(R.layout.item_dialog_select, parent, false));
    }

    @Override
    public void onBindViewHolder(@NonNull @NotNull SelectDialogAdapter.SelectViewHolder holder, @SuppressLint("RecyclerView") int position) {
        T value = data.get(position);
        MaterialCheckBox view = holder.itemView.findViewById(R.id.tvName);
        view.setChecked(position == select);
        view.setText(dialogInterface.getDisplay(value));
        // 可选类型角标：只有调用方覆写了 getBadge 且有值时才显示，其它弹窗不受影响
        android.widget.TextView badge = holder.itemView.findViewById(R.id.tvBadge);
        if (badge != null) {
            String badgeText;
            try {
                badgeText = dialogInterface.getBadge(value);
            } catch (Throwable t) {
                badgeText = null;
            }
            if (badgeText == null || badgeText.isEmpty()) {
                badge.setVisibility(View.GONE);
            } else {
                badge.setVisibility(View.VISIBLE);
                badge.setText(badgeText);
                int color = 0;
                try {
                    color = dialogInterface.getBadgeColor(value);
                } catch (Throwable ignored) {
                }
                if (color != 0) {
                    android.graphics.drawable.GradientDrawable gd = new android.graphics.drawable.GradientDrawable();
                    gd.setCornerRadius(ConvertUtils.dp2px(3));
                    gd.setColor(color);
                    badge.setBackground(gd);
                }
            }
        }
        holder.itemView.setOnClickListener(v -> {
            if (position == select)
                return;
            notifyItemChanged(select);
            select = position;
            notifyItemChanged(select);
            dialogInterface.click(value, position);
        });
    }
}
