package com.github.tvbox.osc.ui.activity;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import com.blankj.utilcode.util.AppUtils;
import com.blankj.utilcode.util.SizeUtils;
import com.blankj.utilcode.util.ToastUtils;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.base.BaseActivity;
import com.github.tvbox.osc.util.BackupManager;
import com.github.tvbox.osc.util.LanSyncManager;
import com.github.tvbox.osc.util.Utils;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.lxj.xpopup.XPopup;
import com.lxj.xpopup.interfaces.OnConfirmListener;

import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 设备同步（局域网搬配置）—— 独立页面版。
 *
 * 原来是弹窗，内容一多就得在一个小窗口里滚，输入 IP 时键盘还会把内容顶掉；
 * 改成页面后有标题栏可返回、内容区更大，共享期间自动保持屏幕常亮。
 *
 * 交互照 ZY-Player 的设备同步页做：
 * - 「开启共享」：勾选要共享的类别 → 起 HTTP 服务 + 组播广播自身，实时导出当前数据；
 * - 「连接同步」：自动发现局域网内正在共享的设备（组播 + 主动探测，刷新秒出），
 *   也可手输 IP；勾选要接收的类别后拉取合并，全程有阶段说明、进度条和取消按钮。
 *
 * 默认合并：收藏/历史按 updateTime 取较新的一条，订阅源只追加本机没有的条目，
 * 本机正在用的影视源保持不变；勾选「覆盖本机数据」才是换机时的整表覆盖。
 */
public class DeviceSyncActivity extends BaseActivity {

    /** 与布局里 chip 的顺序一一对应 */
    private static final String[] SCOPE_KEYS = {
            BackupManager.SCOPE_SUBSCRIPTIONS,
            BackupManager.SCOPE_SETTINGS,
            BackupManager.SCOPE_COLLECTS,
            BackupManager.SCOPE_RECORDS
    };
    private static final String[] SCOPE_LABELS = {"订阅源", "App 配置", "收藏", "历史记录"};

    private final LanSyncManager mSync = new LanSyncManager();
    private final Handler mMain = new Handler(Looper.getMainLooper());

    private final Set<String> shareScopes = new LinkedHashSet<>(Arrays.asList(SCOPE_KEYS));
    private final Set<String> pullScopes = new LinkedHashSet<>(Arrays.asList(SCOPE_KEYS));

    private LinearLayout contentWrap;
    private TextView tabShare;
    private TextView tabPull;
    private ScrollView scrollBody;
    private LinearLayout paneShare;
    private LinearLayout panePull;

    private TextView[] shareChips;
    private TextView[] pullChips;

    private TextView btnShare;
    private LinearLayout llShareInfo;
    private TextView tvShareState;
    private TextView tvShareName;
    private TextView tvShareIp;
    private TextView tvSharePort;
    private TextView tvShareHint;

    private TextView btnRefresh;
    private TextView tvDeviceEmpty;
    private LinearLayout llDevices;
    private EditText etIp;
    private EditText etPort;
    private TextView btnTest;
    private CheckBox cbOverwrite;
    private TextView btnSync;
    private TextView btnCancel;
    private LinearLayout llProgress;
    private TextView tvPhase;
    private ProgressBar pbSync;
    private LinearLayout llResult;
    private TextView tvResult;
    private TextView btnRelaunch;

    private boolean sharing = false;
    private boolean syncing = false;
    private volatile boolean cancelRequested = false;
    private LanSyncManager.Task currentTask;
    private long lastProgressAt = 0L;
    private String selectedDevice = null;

    @Override
    protected int getLayoutResID() {
        return R.layout.activity_device_sync;
    }

    @Override
    protected void init() {
        bindViews();
        shrinkContentOnTablet();
        setupTabs();
        setupScopes();
        setupActions();
        selectTab(true);
    }

    private void bindViews() {
        contentWrap = findViewById(R.id.contentWrap);
        tabShare = findViewById(R.id.tabShare);
        tabPull = findViewById(R.id.tabPull);
        scrollBody = findViewById(R.id.scrollBody);
        paneShare = findViewById(R.id.paneShare);
        panePull = findViewById(R.id.panePull);

        shareChips = new TextView[]{
                findViewById(R.id.chipShareSubs),
                findViewById(R.id.chipShareSettings),
                findViewById(R.id.chipShareCollects),
                findViewById(R.id.chipShareRecords)
        };
        pullChips = new TextView[]{
                findViewById(R.id.chipPullSubs),
                findViewById(R.id.chipPullSettings),
                findViewById(R.id.chipPullCollects),
                findViewById(R.id.chipPullRecords)
        };

        btnShare = findViewById(R.id.btnShare);
        llShareInfo = findViewById(R.id.llShareInfo);
        tvShareState = findViewById(R.id.tvShareState);
        tvShareName = findViewById(R.id.tvShareName);
        tvShareIp = findViewById(R.id.tvShareIp);
        tvSharePort = findViewById(R.id.tvSharePort);
        tvShareHint = findViewById(R.id.tvShareHint);

        btnRefresh = findViewById(R.id.btnRefresh);
        tvDeviceEmpty = findViewById(R.id.tvDeviceEmpty);
        llDevices = findViewById(R.id.llDevices);
        etIp = findViewById(R.id.etIp);
        etPort = findViewById(R.id.etPort);
        btnTest = findViewById(R.id.btnTest);
        cbOverwrite = findViewById(R.id.cbOverwrite);
        btnSync = findViewById(R.id.btnSync);
        btnCancel = findViewById(R.id.btnCancel);
        llProgress = findViewById(R.id.llProgress);
        tvPhase = findViewById(R.id.tvPhase);
        pbSync = findViewById(R.id.pbSync);
        llResult = findViewById(R.id.llResult);
        tvResult = findViewById(R.id.tvResult);
        btnRelaunch = findViewById(R.id.btnRelaunch);
    }

    /** 平板 / 大屏上把内容收窄居中，避免一行文字横跨整块屏幕 */
    private void shrinkContentOnTablet() {
        if (!Utils.isTablet(this)) {
            return;
        }
        DisplayMetrics dm = getResources().getDisplayMetrics();
        int width = (int) Math.min(dm.widthPixels * 0.82f, SizeUtils.dp2px(680));
        ViewGroup.LayoutParams raw = contentWrap.getLayoutParams();
        if (raw instanceof LinearLayout.LayoutParams) {
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) raw;
            lp.width = width;
            lp.gravity = Gravity.CENTER_HORIZONTAL;
            contentWrap.setLayoutParams(lp);
        }
    }

    // ============================ 页签 / 类别 ============================

    private void setupTabs() {
        tabShare.setOnClickListener(v -> selectTab(true));
        tabPull.setOnClickListener(v -> selectTab(false));
    }

    private void selectTab(boolean shareTab) {
        tabShare.setSelected(shareTab);
        tabPull.setSelected(!shareTab);
        paneShare.setVisibility(shareTab ? View.VISIBLE : View.GONE);
        panePull.setVisibility(shareTab ? View.GONE : View.VISIBLE);
        scrollBody.scrollTo(0, 0);
        if (shareTab) {
            mSync.stopListening();
            renderDevices(null);
        } else {
            // 切到「连接同步」就开始收组播；顺手探测一次，不用等对方下一轮广播。
            // 本机正在共享时不监听：同一个设备既发又收没有意义，还会和广播抢 19528 端口。
            if (mSync.isServerRunning()) {
                renderDevices(null);
                tvDeviceEmpty.setVisibility(View.VISIBLE);
                tvDeviceEmpty.setText("本机正在共享，先点「停止共享」才能接收其他设备的数据。");
            } else {
                startListening();
            }
        }
    }

    private void setupScopes() {
        for (int i = 0; i < SCOPE_KEYS.length; i++) {
            final String key = SCOPE_KEYS[i];
            final TextView shareChip = shareChips[i];
            final TextView pullChip = pullChips[i];
            shareChip.setSelected(shareScopes.contains(key));
            pullChip.setSelected(pullScopes.contains(key));
            shareChip.setOnClickListener(v -> {
                toggleScope(shareScopes, key);
                shareChip.setSelected(shareScopes.contains(key));
            });
            pullChip.setOnClickListener(v -> {
                toggleScope(pullScopes, key);
                pullChip.setSelected(pullScopes.contains(key));
            });
        }
    }

    private void toggleScope(Set<String> set, String key) {
        if (syncing || sharing) {
            ToastUtils.showShort("请先停止当前操作再修改范围");
            refreshChips();
            return;
        }
        if (set.contains(key)) {
            set.remove(key);
        } else {
            set.add(key);
        }
    }

    private void refreshChips() {
        for (int i = 0; i < SCOPE_KEYS.length; i++) {
            shareChips[i].setSelected(shareScopes.contains(SCOPE_KEYS[i]));
            pullChips[i].setSelected(pullScopes.contains(SCOPE_KEYS[i]));
        }
    }

    private void setupActions() {
        btnShare.setOnClickListener(v -> toggleShare());
        btnRefresh.setOnClickListener(v -> refreshDevices());
        btnTest.setOnClickListener(v -> testConnection());
        btnSync.setOnClickListener(v -> doSync());
        btnCancel.setOnClickListener(v -> requestCancel());
        btnRelaunch.setOnClickListener(v -> {
            ToastUtils.showShort("正在重启…");
            AppUtils.relaunchApp(true);
        });
        etIp.setOnFocusChangeListener((v, hasFocus) -> {
            if (hasFocus) {
                selectedDevice = null;
                renderDevices(mSync.getDevices());
            }
        });
    }

    // ============================ 共享端 ============================

    private void toggleShare() {
        if (sharing) {
            stopShare();
            return;
        }
        if (shareScopes.isEmpty()) {
            ToastUtils.showShort("请至少勾选一类数据");
            return;
        }
        btnShare.setEnabled(false);
        btnShare.setText("正在启动…");
        tvShareHint.setText("正在启动共享服务…");
        mSync.startServer(new LinkedHashSet<>(shareScopes), new LanSyncManager.ServerListener() {
            @Override
            public void onStarted(final String localIp, final int port) {
                if (!isAlive()) {
                    return;
                }
                sharing = true;
                updateKeepScreenOn();
                btnShare.setEnabled(true);
                btnShare.setText("停止共享");
                tvShareHint.setText("共享已开启，等待对方连接。离开本页会停止共享。");
                tvShareState.setText("正在共享，等待其他设备连接…");
                tvShareName.setText("本机名称：" + LanSyncManager.getDeviceName());
                final String ip = "127.0.0.1".equals(localIp)
                        ? "未获取到局域网地址（请检查 WiFi）" : localIp;
                tvShareIp.setText("本机 IP：" + ip);
                tvSharePort.setText("端口：" + port);
                llShareInfo.setVisibility(View.VISIBLE);
                refreshChips();
            }

            @Override
            public void onSent(String remoteIp) {
                if (!isAlive() || !sharing) {
                    return;
                }
                tvShareState.setText("已发送给 " + remoteIp + "，仍在等待其他设备…");
            }

            @Override
            public void onError(final String msg) {
                if (!isAlive()) {
                    return;
                }
                sharing = false;
                updateKeepScreenOn();
                btnShare.setEnabled(true);
                btnShare.setText("开启共享");
                tvShareHint.setText("开启失败：" + msg + "\n请确认本机已连上 WiFi 后重试。");
                llShareInfo.setVisibility(View.GONE);
            }
        });
    }

    private void stopShare() {
        mSync.stopServer();
        sharing = false;
        updateKeepScreenOn();
        btnShare.setEnabled(true);
        btnShare.setText("开启共享");
        llShareInfo.setVisibility(View.GONE);
        tvShareHint.setText("已停止共享。");
        refreshChips();
    }

    /** 共享时别让屏幕灭掉：息屏后系统会冻结后台网络，对方会一直等到超时 */
    private void updateKeepScreenOn() {
        if (sharing) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    // ============================ 接收端：发现 ============================

    private void startListening() {
        mSync.startListening(new LanSyncManager.DeviceListener() {
            @Override
            public void onDevicesChanged(List<LanSyncManager.Device> devices) {
                renderDevices(devices);
            }
        });
        mSync.probe();
    }

    private void refreshDevices() {
        if (mSync.isServerRunning()) {
            ToastUtils.showShort("本机正在共享，无法同时接收");
            return;
        }
        btnRefresh.setEnabled(false);
        btnRefresh.setText("扫描中…");
        if (!mSync.isListening()) {
            startListening();
        } else {
            mSync.probe();
        }
        mMain.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!isAlive()) {
                    return;
                }
                btnRefresh.setEnabled(true);
                btnRefresh.setText("刷新");
                renderDevices(mSync.getDevices());
            }
        }, 1200);
    }

    private void renderDevices(List<LanSyncManager.Device> devices) {
        if (llDevices == null || !isAlive()) {
            return;
        }
        llDevices.removeAllViews();
        if (devices == null || devices.isEmpty()) {
            tvDeviceEmpty.setVisibility(View.VISIBLE);
            tvDeviceEmpty.setText("暂无发现。请确认对方已点「开启共享」，且两台设备连的是同一个 WiFi。");
            return;
        }
        tvDeviceEmpty.setVisibility(View.GONE);
        for (final LanSyncManager.Device d : devices) {
            llDevices.addView(buildDeviceItem(d));
        }
    }

    private View buildDeviceItem(final LanSyncManager.Device device) {
        boolean sel = device.ip.equals(selectedDevice);
        TextView item = new TextView(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = SizeUtils.dp2px(8);
        item.setLayoutParams(lp);
        item.setText(device.name + "\n" + device.ip + ":" + device.port);
        item.setGravity(Gravity.CENTER_VERTICAL);
        item.setPadding(SizeUtils.dp2px(12), SizeUtils.dp2px(9),
                SizeUtils.dp2px(12), SizeUtils.dp2px(9));
        item.setTextSize(12.5f);
        item.setLineSpacing(SizeUtils.dp2px(2), 1f);
        item.setTextColor(getResources().getColor(
                sel ? R.color.color_FFFFFF : R.color.text_foreground));
        item.setBackgroundResource(sel
                ? R.drawable.bg_r_common_solid_primary : R.drawable.bg_sync_chip);
        item.setSelected(sel);
        item.setFocusable(true);
        item.setOnClickListener(v -> {
            selectedDevice = device.ip;
            etIp.setText(device.ip);
            etPort.setText(String.valueOf(device.port));
            renderDevices(mSync.getDevices());
            hideKeyboard(v);
        });
        return item;
    }

    private void hideKeyboard(View v) {
        try {
            InputMethodManager imm =
                    (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                imm.hideSoftInputFromWindow(v.getWindowToken(), 0);
            }
        } catch (Exception ignore) {
        }
    }

    // ============================ 接收端：测试 / 同步 ============================

    private void testConnection() {
        final String host = textOf(etIp);
        final int port = portOf(etPort);
        if (host.isEmpty() || port <= 0) {
            ToastUtils.showShort("请先填对方 IP 和端口");
            return;
        }
        hideKeyboard(etIp);
        btnTest.setEnabled(false);
        btnTest.setText("测试中…");
        hideResult();
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    final long ms = LanSyncManager.ping(host, port);
                    mMain.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!isAlive()) {
                                return;
                            }
                            btnTest.setEnabled(true);
                            btnTest.setText("测试连接（只探测端口，不导入数据）");
                            showResult("连接正常：" + host + ":" + port + " 可达（" + ms
                                    + " ms），可以同步。", true, false);
                        }
                    });
                } catch (final Throwable e) {
                    mMain.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!isAlive()) {
                                return;
                            }
                            btnTest.setEnabled(true);
                            btnTest.setText("测试连接（只探测端口，不导入数据）");
                            showResult(LanSyncManager.describeError(e, host, port), false, false);
                        }
                    });
                }
            }
        }, "lan-sync-ping").start();
    }

    private void doSync() {
        if (syncing) {
            return;
        }
        if (pullScopes.isEmpty()) {
            ToastUtils.showShort("请至少勾选一类数据");
            return;
        }
        final String host = textOf(etIp);
        final int port = portOf(etPort);
        if (host.isEmpty() || port <= 0) {
            ToastUtils.showShort("请先填对方 IP 和端口");
            return;
        }
        hideKeyboard(etIp);
        hideResult();
        setSyncing(true);
        cancelRequested = false;
        showProgress(true, "正在连接 " + host + ":" + port + "…", true);
        currentTask = new LanSyncManager.Task();
        mSync.fetch(host, port, new LinkedHashSet<>(pullScopes), currentTask,
                new LanSyncManager.FetchCallback() {
                    @Override
                    public void onProgress(int received, int total) {
                        if (!syncing || cancelRequested) {
                            return;
                        }
                        long now = System.currentTimeMillis();
                        if (now - lastProgressAt < 80) {
                            return;
                        }
                        lastProgressAt = now;
                        String text = total > 0
                                ? "正在接收数据… " + LanSyncManager.sizeText(received)
                                  + " / " + LanSyncManager.sizeText(total)
                                : "正在接收数据… " + LanSyncManager.sizeText(received);
                        showProgress(true, text, total <= 0);
                        if (total > 0) {
                            pbSync.setIndeterminate(false);
                            pbSync.setProgress((int) (received * 100L / total));
                        }
                    }

                    @Override
                    public void onSuccess(JsonObject data) {
                        importData(data, host, port);
                    }

                    @Override
                    public void onError(final Throwable error) {
                        if (!isAlive()) {
                            return;
                        }
                        setSyncing(false);
                        showProgress(false, "", true);
                        String msg = LanSyncManager.describeError(error, host, port);
                        boolean cancelled = error instanceof LanSyncManager.CancelledException;
                        if (cancelled) {
                            showResult(msg, R.color.text_foreground, false);
                        } else {
                            showResult("同步失败：" + msg, false, false);
                        }
                        if (!cancelled) {
                            ToastUtils.showShort("同步失败");
                        }
                    }
                });
    }

    private void importData(JsonObject data, String host, int port) {
        if (!isAlive()) {
            return;
        }
        int incoming = countEntries(data);
        if (incoming == 0) {
            setSyncing(false);
            showProgress(false, "", true);
            showResult("对方在勾选范围内没有数据可同步。\n可能对方共享时没勾这几类，或者对方也是空库。",
                    R.color.text_foreground, false);
            return;
        }
        final boolean overwrite = cbOverwrite.isChecked();
        showProgress(true, "对方共 " + incoming + " 条，正在写入…", false);
        pbSync.setIndeterminate(false);
        pbSync.setProgress(0);
        final Set<String> scopes = new LinkedHashSet<>(pullScopes);
        new Thread(new Runnable() {
            @Override
            public void run() {
                final BackupManager.ImportResult result = BackupManager.importScoped(
                        (JsonObject) data, scopes,
                        overwrite ? BackupManager.ImportMode.REPLACE : BackupManager.ImportMode.MERGE,
                        new BackupManager.ImportProgress() {
                            @Override
                            public void onProgress(final String scope, final int done, final int total) {
                                long now = System.currentTimeMillis();
                                if (now - lastProgressAt < 80 && done < total) {
                                    return;
                                }
                                lastProgressAt = now;
                                mMain.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        if (!syncing || !isAlive()) {
                                            return;
                                        }
                                        tvPhase.setText("正在写入" + labelOf(scope) + " " + done
                                                + "/" + total + " 条…");
                                        pbSync.setIndeterminate(false);
                                        pbSync.setProgress(total <= 0 ? 0 : (int) (done * 100L / total));
                                    }
                                });
                            }

                            @Override
                            public boolean isCancelled() {
                                return cancelRequested;
                            }
                        });
                mMain.post(new Runnable() {
                    @Override
                    public void run() {
                        onImportDone(result);
                    }
                });
            }
        }, "lan-sync-import").start();
    }

    private void onImportDone(BackupManager.ImportResult r) {
        if (!isAlive()) {
            return;
        }
        setSyncing(false);
        showProgress(false, "", true);
        boolean needRestart = r.settingsApplied || r.subAdded > 0;
        if (r.failed) {
            showResult("写入失败：数据可能已损坏，本机原有数据没有被清空。", false, false);
            return;
        }
        if (r.cancelled || cancelRequested) {
            String detail = r.summary.isEmpty() ? "没有写入任何数据。" : ("已写入：\n" + r.summary);
            showResult("已取消导入。\n" + detail + "\n剩下的没有导入，再同步一次可以补齐。",
                    R.color.text_foreground, needRestart);
            return;
        }
        boolean nothing = r.totalChanged() == 0 && !r.settingsApplied;
        if (nothing) {
            showResult("数据已是最新，没有需要更新的条目。", true, false);
            return;
        }
        String head = cbOverwrite.isChecked()
                ? "同步完成（已覆盖本机勾选的数据）：\n"
                : "同步完成（已合并，本机原有记录保留）：\n";
        showResult(head + (r.summary.isEmpty() ? "本机数据已按对方配置写入。" : r.summary)
                + (needRestart ? "\n重启应用后设置与订阅源才会完全生效。" : ""), true, needRestart);
        ToastUtils.showShort("同步完成");
    }

    private void requestCancel() {
        if (!syncing) {
            return;
        }
        cancelRequested = true;
        btnCancel.setEnabled(false);
        btnCancel.setText("取消中…");
        tvPhase.setText("正在停止…");
        if (currentTask != null) {
            currentTask.cancel();
        }
    }

    private void setSyncing(boolean on) {
        syncing = on;
        btnSync.setEnabled(!on);
        btnSync.setText(on ? "同步中…" : "开始同步");
        btnCancel.setVisibility(on ? View.VISIBLE : View.GONE);
        btnCancel.setEnabled(on);
        btnCancel.setText("取消");
        btnRefresh.setEnabled(!on);
        btnTest.setEnabled(!on);
        tabShare.setEnabled(!on);
        if (!on) {
            currentTask = null;
            refreshChips();
        }
    }

    // ============================ 小工具 ============================

    private void showProgress(boolean show, String phase, boolean indeterminate) {
        llProgress.setVisibility(show ? View.VISIBLE : View.GONE);
        if (show) {
            tvPhase.setText(phase);
            pbSync.setIndeterminate(indeterminate);
            if (indeterminate) {
                pbSync.setProgress(0);
            }
        }
    }

    private void hideResult() {
        llResult.setVisibility(View.GONE);
        btnRelaunch.setVisibility(View.GONE);
    }

    private void showResult(String text, boolean ok, boolean showRestart) {
        showResult(text, ok ? R.color.check_ok : R.color.color_FF0057, showRestart);
    }

    private void showResult(String text, int colorRes, boolean showRestart) {
        llResult.setVisibility(View.VISIBLE);
        tvResult.setText(text);
        tvResult.setTextColor(getResources().getColor(colorRes));
        btnRelaunch.setVisibility(showRestart ? View.VISIBLE : View.GONE);
        scrollBody.post(new Runnable() {
            @Override
            public void run() {
                scrollBody.fullScroll(View.FOCUS_DOWN);
            }
        });
    }

    private static String textOf(EditText et) {
        return et.getText() == null ? "" : et.getText().toString().trim();
    }

    private static int portOf(EditText et) {
        try {
            return Integer.parseInt(textOf(et));
        } catch (Exception e) {
            return 0;
        }
    }

    private static String labelOf(String scope) {
        for (int i = 0; i < SCOPE_KEYS.length; i++) {
            if (SCOPE_KEYS[i].equals(scope)) {
                return SCOPE_LABELS[i];
            }
        }
        return "数据";
    }

    /** 粗略统计对方给过来的条目数，用于「对方没有数据」的判断与提示 */
    private static int countEntries(JsonObject data) {
        int n = 0;
        JsonElement collects = data.get(BackupManager.SCOPE_COLLECTS);
        if (collects != null && collects.isJsonArray()) {
            n += collects.getAsJsonArray().size();
        }
        JsonElement records = data.get(BackupManager.SCOPE_RECORDS);
        if (records != null && records.isJsonArray()) {
            n += records.getAsJsonArray().size();
        }
        JsonElement settings = data.get(BackupManager.SCOPE_SETTINGS);
        if (settings != null && settings.isJsonObject()) {
            JsonObject s = settings.getAsJsonObject();
            JsonElement subs = s.get(com.github.tvbox.osc.util.HawkConfig.SUBSCRIPTIONS);
            if (subs != null && subs.isJsonPrimitive()) {
                try {
                    JsonArray arr = com.google.gson.JsonParser
                            .parseString(subs.getAsString()).getAsJsonArray();
                    n += arr.size();
                } catch (Exception ignore) {
                }
            }
            // 有别的设置项也算有数据
            if (s.entrySet().size() > (subs != null ? 1 : 0)) {
                n += 1;
            }
        }
        return n;
    }

    private boolean isAlive() {
        return !isFinishing() && !isDestroyed();
    }

    /** 页签切换/页面切走时都要重新开始监听，所以这里记住当前是不是「连接同步」页签 */
    private boolean isPullTab() {
        return panePull != null && panePull.getVisibility() == View.VISIBLE;
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 从后台回来（或从别的应用切回来）时，组播监听已经在 onStop 停了，这里补上。
        // 后台期间可能有设备下线，先把列表清掉，免得点到一个已经不可用的地址上。
        if (!sharing && !syncing && isPullTab() && !mSync.isListening()) {
            renderDevices(null);
            tvDeviceEmpty.setText("正在查找局域网内的设备…");
            startListening();
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        // 页面不可见就没必要一直收组播：同步过程中除外（同步走 HTTP，与监听无关，但别打断界面状态）
        if (!syncing) {
            mSync.stopListening();
        }
    }

    /** 标题栏返回键也走「正在同步/共享」的确认，别让用户点一下就静默中断 */
    @Override
    public void onLeftClick(com.hjq.bar.TitleBar titleBar) {
        onBackPressed();
    }

    @Override
    public void onBackPressed() {
        if (syncing) {
            new XPopup.Builder(this)
                    .asConfirm("正在同步", "返回会中断本次同步，已经写入的部分会保留。确定离开？",
                            new OnConfirmListener() {
                                @Override
                                public void onConfirm() {
                                    requestCancel();
                                    finish();
                                }
                            })
                    .show();
            return;
        }
        if (sharing) {
            new XPopup.Builder(this)
                    .asConfirm("正在共享", "返回会停止本机的共享服务，对方将无法继续拉取数据。确定离开？",
                            new OnConfirmListener() {
                                @Override
                                public void onConfirm() {
                                    finish();
                                }
                            })
                    .show();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        cancelRequested = true;
        if (currentTask != null) {
            currentTask.cancel();
            currentTask = null;
        }
        mSync.stopServer();
        mSync.stopListening();
        sharing = false;
        syncing = false;
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        mMain.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
