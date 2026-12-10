package com.github.tvbox.osc.ui.dialog;

import android.content.Context;
import android.content.DialogInterface;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;

import com.blankj.utilcode.util.ClipboardUtils;
import com.blankj.utilcode.util.ScreenUtils;
import com.blankj.utilcode.util.ToastUtils;
import com.github.tvbox.osc.R;
import com.hjq.bar.TitleBar;

import org.jetbrains.annotations.NotNull;

public class TipDialog extends BaseDialog {

    private TextView tipInfo;
    private ScrollView tipScroll;

    public TipDialog(@NonNull @NotNull Context context, String tip, String left, String right, OnListener listener) {
        super(context);
        setContentView(R.layout.dialog_tip);

        tipInfo = findViewById(R.id.tipInfo);
        tipScroll = findViewById(R.id.tipScroll);
        TextView leftBtn = findViewById(R.id.leftBtn);
        TextView rightBtn = findViewById(R.id.rightBtn);
        TitleBar titleBar = findViewById(R.id.title_bar);
        setTipText(tip);
        // 长按复制：源站拒绝说明这类提示经常要整段发出来排查
        tipInfo.setOnLongClickListener(v -> {
            ClipboardUtils.copyText(tipInfo.getText() == null ? "" : tipInfo.getText().toString());
            ToastUtils.showShort("提示内容已复制");
            return true;
        });
        leftBtn.setText(left);
        rightBtn.setText(right);
        leftBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                listener.left();
            }
        });
        rightBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                listener.right();
            }
        });
        setOnCancelListener(new OnCancelListener() {
            @Override
            public void onCancel(DialogInterface dialog) {
                listener.cancel();
            }
        });
        titleBar.getRightView().setOnClickListener(view -> {
            listener.onTitleClick();
        });
    }

    /**
     * 换一条提示。首页缓存了同一个实例，第二次的错误（可能更长）必须重新排版，
     * 否则会继续显示上一条的文本，或者沿用上一次算出来的高度把内容裁掉。
     */
    public void setTipText(String tip) {
        if (tipInfo == null || tipScroll == null) return;
        tipInfo.setText(tip == null ? "" : tip);
        ViewGroup.LayoutParams lp = tipScroll.getLayoutParams();
        lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
        tipScroll.setLayoutParams(lp);
        tipScroll.post(() -> {
            if (tipScroll.getChildCount() == 0) return;
            int contentHeight = tipScroll.getChildAt(0).getHeight();
            // 限制在屏高 45% 内滚动：再长也不会把按钮挤出屏幕，后面的字也不会看不见
            int maxHeight = (int) (ScreenUtils.getScreenHeight() * 0.45f);
            if (contentHeight > maxHeight) {
                ViewGroup.LayoutParams params = tipScroll.getLayoutParams();
                params.height = maxHeight;
                tipScroll.setLayoutParams(params);
            }
        });
    }

    public interface OnListener {
        void left();

        void right();

        void cancel();
        void onTitleClick();
    }
}
