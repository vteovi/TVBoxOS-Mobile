package com.github.tvbox.osc.ui.adapter;

import androidx.annotation.Nullable;

import com.chad.library.adapter.base.BaseQuickAdapter;
import com.chad.library.adapter.base.BaseViewHolder;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.bean.Source;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * @author pj567
 * @date :2020/12/22
 * @description: 多仓源列表（多选）。默认全选，点击行切换选中状态。
 */
public class SourceAdapter extends BaseQuickAdapter<Source, BaseViewHolder> {
    private final Set<Integer> mChecked = new LinkedHashSet<>();

    public SourceAdapter() {
        super(R.layout.item_source, new ArrayList<>());
    }

    @Override
    public void setNewData(@Nullable List<Source> data) {
        super.setNewData(data);
        mChecked.clear();
        if (data != null) {
            for (int i = 0; i < data.size(); i++) {
                mChecked.add(i);
            }
        }
        notifyDataSetChanged();
    }

    @Override
    protected void convert(BaseViewHolder helper, Source item) {
        helper.setText(R.id.tv_name, item.getSourceName())
                .setText(R.id.tv_url, item.getSourceUrl())
                .setChecked(R.id.cb, mChecked.contains(helper.getAdapterPosition()));
    }

    public void toggle(int position) {
        if (!mChecked.remove(position)) {
            mChecked.add(position);
        }
        notifyItemChanged(position);
    }

    public int getCheckedCount() {
        return mChecked.size();
    }

    public boolean isAllChecked() {
        return !getData().isEmpty() && mChecked.size() == getData().size();
    }

    public void setAllChecked(boolean checked) {
        mChecked.clear();
        if (checked) {
            for (int i = 0; i < getData().size(); i++) {
                mChecked.add(i);
            }
        }
        notifyDataSetChanged();
    }

    public List<Source> getCheckedSources() {
        List<Source> list = new ArrayList<>();
        for (int i = 0; i < getData().size(); i++) {
            if (mChecked.contains(i)) {
                list.add(getData().get(i));
            }
        }
        return list;
    }
}
