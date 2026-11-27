package com.github.tvbox.osc.ui.dialog;

import android.content.Context;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.github.tvbox.osc.R;
import com.github.tvbox.osc.bean.Source;
import com.github.tvbox.osc.ui.adapter.SourceAdapter;
import com.google.android.material.button.MaterialButton;
import com.lxj.xpopup.core.BottomPopupView;

import java.util.List;

/**
 * 多仓源选择（多选）。
 *
 * <p>早期是单选：点一项就把这个源加进订阅，仓里的源得一个一个点。
 * 现在默认全选、可以单独取消，一次把整仓导入；按钮上实时显示已选数量。</p>
 */
public class ChooseSourceDialog extends BottomPopupView {

    public interface OnSelectListener {
        /**
         * @param sources 用户勾选的源，至少一个
         */
        void onSelect(List<Source> sources);
    }

    private final List<Source> mSources;
    private final String mStoreName;
    private final OnSelectListener mListener;

    private SourceAdapter mAdapter;
    private MaterialButton mBtnImport;
    private TextView mBtnSelectAll;
    private TextView mTvSummary;

    public ChooseSourceDialog(@NonNull Context context, List<Source> sources, String storeName, OnSelectListener listener) {
        super(context);
        mSources = sources;
        mStoreName = storeName;
        mListener = listener;
    }

    @Override
    protected int getImplLayoutId() {
        return R.layout.dialog_sources;
    }

    @Override
    protected void onCreate() {
        super.onCreate();
        TextView title = findViewById(R.id.title);
        if (mStoreName != null && mStoreName.length() > 0) {
            title.setText(mStoreName + " · 选择要导入的源");
        }

        mTvSummary = findViewById(R.id.tv_summary);
        mBtnSelectAll = findViewById(R.id.btn_select_all);
        mBtnImport = findViewById(R.id.btn_import);

        RecyclerView rv = findViewById(R.id.rv);
        rv.setLayoutManager(new LinearLayoutManager(getActivity()));
        mAdapter = new SourceAdapter();
        rv.setAdapter(mAdapter);
        mAdapter.setNewData(mSources);
        // 大仓可能有几十个源, 最多显示 6 行, 超出滚动, 否则弹窗会被顶出屏幕
        int perItem = dp(84);
        int want = Math.max(1, Math.min(mSources.size(), 6)) * perItem;
        int maxHeight = (int) (getResources().getDisplayMetrics().heightPixels * 0.55f);
        rv.getLayoutParams().height = Math.min(want, maxHeight);
        rv.requestLayout();

        mAdapter.setOnItemClickListener((adapter, view, position) -> {
            mAdapter.toggle(position);
            updateSummary();
        });
        mBtnSelectAll.setOnClickListener(v -> {
            mAdapter.setAllChecked(!mAdapter.isAllChecked());
            updateSummary();
        });
        mBtnImport.setOnClickListener(v -> {
            final List<Source> selected = mAdapter.getCheckedSources();
            if (selected.isEmpty()) return;
            dismissWith(() -> {
                if (mListener != null) {
                    mListener.onSelect(selected);
                }
            });
        });
        updateSummary();
    }

    private void updateSummary() {
        int total = mSources.size();
        int count = mAdapter.getCheckedCount();
        mTvSummary.setText("共 " + total + " 个源，已选 " + count + " 个");
        mBtnImport.setEnabled(count > 0);
        mBtnImport.setText(count > 0 ? ("导入选中 (" + count + ")") : "请选择源");
        mBtnSelectAll.setText(mAdapter.isAllChecked() ? "取消全选" : "全选");
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }
}
