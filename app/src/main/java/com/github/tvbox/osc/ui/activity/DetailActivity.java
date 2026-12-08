package com.github.tvbox.osc.ui.activity;

import android.annotation.SuppressLint;
import android.app.PendingIntent;
import android.app.PictureInPictureParams;
import android.app.RemoteAction;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.Rational;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.RequiresApi;
import androidx.appcompat.app.AlertDialog;
import androidx.core.content.ContextCompat;
import androidx.lifecycle.Observer;
import androidx.lifecycle.ViewModelProvider;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.blankj.utilcode.util.AppUtils;
import com.blankj.utilcode.util.ClipboardUtils;
import com.blankj.utilcode.util.LogUtils;
import com.blankj.utilcode.util.NotificationUtils;
import com.blankj.utilcode.util.ScreenUtils;
import com.blankj.utilcode.util.ServiceUtils;
import com.blankj.utilcode.util.ToastUtils;
import com.chad.library.adapter.base.BaseQuickAdapter;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.base.App;
import com.github.tvbox.osc.base.BaseVbActivity;
import com.github.tvbox.osc.bean.AbsXml;
import com.github.tvbox.osc.bean.Movie;
import com.github.tvbox.osc.bean.ParseBean;
import com.github.tvbox.osc.bean.SourceBean;
import com.github.tvbox.osc.bean.VodInfo;
import com.github.tvbox.osc.cache.RoomDataManger;
import com.github.tvbox.osc.constant.IntentKey;
import com.github.tvbox.osc.databinding.ActivityDetailBinding;
import com.github.tvbox.osc.event.RefreshEvent;
import com.github.tvbox.osc.receiver.BatteryReceiver;
import com.github.tvbox.osc.service.PlayService;
import com.github.tvbox.osc.ui.adapter.ParseAdapter;
import com.github.tvbox.osc.ui.adapter.SeriesAdapter;
import com.github.tvbox.osc.ui.adapter.SeriesFlagAdapter;
import com.github.tvbox.osc.ui.dialog.AllVodSeriesBottomDialog;
import com.github.tvbox.osc.ui.dialog.AllVodSeriesRightDialog;
import com.github.tvbox.osc.ui.dialog.CastDialog;
import com.github.tvbox.osc.ui.dialog.QuickSearchDialog;
import com.github.tvbox.osc.ui.dialog.VideoDetailDialog;
import com.github.tvbox.osc.ui.fragment.PlayFragment;
import com.github.tvbox.osc.ui.widget.GridSpacingItemDecoration;
import com.github.tvbox.osc.util.FastClickCheckUtil;
import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.PlayerHelper;
import com.github.tvbox.osc.util.ScreenShotListenManager;
import com.github.tvbox.osc.util.SearchHelper;
import com.github.tvbox.osc.util.SubtitleHelper;
import com.github.tvbox.osc.util.Utils;
import com.github.tvbox.osc.viewmodel.SourceViewModel;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.gyf.immersionbar.ImmersionBar;
import com.lxj.xpopup.XPopup;
import com.lxj.xpopup.core.BasePopupView;
import com.lxj.xpopup.enums.PopupPosition;
import com.lxj.xpopup.interfaces.OnSelectListener;
import com.lzy.okgo.OkGo;
import com.lzy.okgo.callback.AbsCallback;
import com.lzy.okgo.model.Response;
import com.orhanobut.hawk.Hawk;

import org.greenrobot.eventbus.EventBus;
import org.greenrobot.eventbus.Subscribe;
import org.greenrobot.eventbus.ThreadMode;
import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * @author pj567
 * @date :2020/12/22
 * @description:
 */

public class DetailActivity extends BaseVbActivity<ActivityDetailBinding> {
    private PlayFragment playFragment = null;
    private SourceViewModel sourceViewModel;
    private Movie.Video mVideo;
    private VodInfo vodInfo;
    private boolean isCollected = false;
    public SeriesFlagAdapter seriesFlagAdapter;
    public SeriesAdapter seriesAdapter;
    /**
     * 选集网格的间距装饰，列数变化时要跟着重建
     */
    private GridSpacingItemDecoration mSeriesSpacing;
    /**
     * 选集列表是否已经做过一次强制重排（防止兜底校验反复重排）
     */
    private boolean seriesRelayoutTried = false;
    /**
     * 本次「退出全屏」周期里是否已经重新挂载过选集适配器（保证强制重排只做一次）
     */
    private boolean seriesRebuildForcedThisCycle = false;
    public String vodId;
    public String sourceKey;
    /**
     * 列表页点海报时带过来的影片名。详情为空时用它直接去聚合搜索，
     * 避免停在一片“暂无数据”的白页上（源站拿不到详情的情况，比如只认特定 UA 的接口）。
     */
    private String pendingTitle = "";
    /**
     * 空态自动跳搜索只做一次，防止详情回调重复触发时反复跳转
     */
    private boolean autoSearchedOnEmpty = false;
    private View seriesFlagFocus = null;
    private boolean isReverse;
    private String preFlag = "";
    private HashMap<String, String> mCheckSources = null;
    BatteryReceiver mBatteryReceiver = new BatteryReceiver();
    //改为view模式无法自动响应返回键操作,onBackPress时手动dismiss
    private BasePopupView mAllSeriesRightDialog;
    private BasePopupView mAllSeriesBottomDialog;
    /**
     * Home键广播,用于触发后台服务
     */
    private BroadcastReceiver mHomeKeyReceiver;
    /**
     * 是否开启后台播放标记,不在广播开启,onPause根据标记开启
     */
    boolean openBackgroundPlay;
    private BroadcastReceiver mRemoteActionReceiver;

    /**
     * 截屏监听
     */
    ScreenShotListenManager screenShotListenManager;

    @Override
    protected void init() {
        initReceiver();
        initView();
        initViewModel();
        initData();
        ContextCompat.registerReceiver(this, mBatteryReceiver, new IntentFilter(Intent.ACTION_BATTERY_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED);
        ImmersionBar.with(this)
                .statusBarColor(R.color.black)
                .navigationBarColor(R.color.white)
                .fitsSystemWindows(true)
                .statusBarDarkFont(false)
                .init();
        toggleScreenShotListen(true);
    }

    @Override
    protected void onResume() {
        super.onResume();
        openBackgroundPlay = false;
        playServerSwitch(false);
        mBinding.ivPrivateBrowsing.postDelayed(NotificationUtils::cancelAll, 800);
        // 回到前台时兜一次：非全屏下「线路/选集」不该是隐藏状态
        restoreSeriesAreaIfHidden();
    }

    private void initView() {
        mBinding.ivPrivateBrowsing.setVisibility(Hawk.get(HawkConfig.PRIVATE_BROWSING, false) ? View.VISIBLE : View.GONE);
        mBinding.ivPrivateBrowsing.setOnClickListener(view -> ToastUtils.showShort("当前为无痕浏览"));
        mBinding.previewPlayerPlace.setVisibility(showPreview ? View.VISIBLE : View.GONE);

        // 选集改为「按屏宽动态列数」的网格：整页上下滚动查看，不再横向左右滑动。
        // 列表高度随内容撑开(wrap_content) 又嵌在 ScrollView 里，必须关掉自身嵌套滚动，
        // 否则 RecyclerView 会吞掉上下滑动手势，页面滚不动。
        mBinding.mGridView.setHasFixedSize(false);
        mBinding.mGridView.setNestedScrollingEnabled(false);
        mBinding.mGridView.setLayoutManager(new GridLayoutManager(this, 4));
        mSeriesSpacing = new GridSpacingItemDecoration(4, seriesGridSpacing(), true);
        mBinding.mGridView.addItemDecoration(mSeriesSpacing);
        mBinding.mGridView.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            // 宽度变化(旋转/分屏)时重算列数
            if (right - left != oldRight - oldLeft) {
                updateSeriesGridSpan();
            }
        });

        seriesAdapter = new SeriesAdapter(true);
        mBinding.mGridView.setAdapter(seriesAdapter);
        mBinding.mGridViewFlag.setHasFixedSize(true);
        seriesFlagAdapter = new SeriesFlagAdapter();
        mBinding.mGridViewFlag.setAdapter(seriesFlagAdapter);
        isReverse = false;
        preFlag = "";
        if (showPreview) {
            playFragment = new PlayFragment();
            getSupportFragmentManager().beginTransaction().add(R.id.previewPlayer, playFragment).commit();
            getSupportFragmentManager().beginTransaction().show(playFragment).commitAllowingStateLoss();
        }

        // 平板/大屏的播放页右侧已直接展示年份、演员、简介等信息，不再弹出详情窗；
        // 手机端布局空间有限，继续保留点标题弹详情的方式。
        if (!Utils.isTablet(this)) {
            findViewById(R.id.ll_title).setOnClickListener(view -> {
                new XPopup.Builder(this)
                        .isViewMode(true)
                        .hasNavigationBar(false)
                        .asCustom(new VideoDetailDialog(this, vodInfo))
                        .show();
            });
        }
        findViewById(R.id.tvDownload).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                use1DMDownload();
            }
        });
        mBinding.tvSort.setOnClickListener(new View.OnClickListener() {
            @SuppressLint("NotifyDataSetChanged")
            @Override
            public void onClick(View v) {
                sortSeries();
            }
        });
        mBinding.tvExternalPlay.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                FastClickCheckUtil.check(v);
                showExternalPlayerChooser();
            }
        });
        // 外部操作栏：投屏
        mBinding.tvCast.setOnClickListener(v -> {
            FastClickCheckUtil.check(v);
            if (playFragment != null) playFragment.openCast();
        });
        // 外部按钮：复制视频链接（手机与 sw600dp 布局都放了这个图标，逻辑同详情弹窗里的「复制」）
        mBinding.extCopyLink.setOnClickListener(v -> {
            FastClickCheckUtil.check(v);
            copyCurrentVodUrl();
        });
        // 外部按钮：画中画
        mBinding.extPip.setOnClickListener(v -> {
            FastClickCheckUtil.check(v);
            enterPip();
        });
        // 外部按钮：设置
        mBinding.extSetting.setOnClickListener(v -> {
            FastClickCheckUtil.check(v);
            if (playFragment != null && playFragment.getController() != null) {
                android.view.View settingBtn = playFragment.getController().findViewById(R.id.setting);
                if (settingBtn != null) settingBtn.performClick();
            }
        });
        // 外部按钮：全屏
        mBinding.extFullscreen.setOnClickListener(v -> {
            FastClickCheckUtil.check(v);
            toggleFullPreview();
        });
        mBinding.tvCollect.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (isCollected) {
                    RoomDataManger.deleteVodCollect(sourceKey, vodInfo);
                    Toast.makeText(DetailActivity.this, "已移除收藏夹", Toast.LENGTH_SHORT).show();
                    isCollected = false;
                } else {
                    RoomDataManger.insertVodCollect(sourceKey, vodInfo);
                    Toast.makeText(DetailActivity.this, "已加入收藏夹", Toast.LENGTH_SHORT).show();
                    isCollected = true;
                }
                updateCollectIcon();
            }
        });

        seriesFlagAdapter.setOnItemClickListener((adapter, view, position) -> {
            chooseFlag(position);
        });

        seriesAdapter.setOnItemClickListener(new BaseQuickAdapter.OnItemClickListener() {
            @Override
            public void onItemClick(BaseQuickAdapter adapter, View view, int position) {
                FastClickCheckUtil.check(view);
                chooseSeries(position, false);
            }
        });

        mBinding.tvAllSeries.setOnClickListener(view -> {
            showAllSeriesDialog();
        });

        mBinding.tvSite.setOnClickListener(view -> {
            startQuickSearch();
            QuickSearchDialog quickSearchDialog = new QuickSearchDialog(DetailActivity.this);
            EventBus.getDefault().post(new RefreshEvent(RefreshEvent.TYPE_QUICK_SEARCH, quickSearchData));
            EventBus.getDefault().post(new RefreshEvent(RefreshEvent.TYPE_QUICK_SEARCH_WORD, quickSearchWord));
            quickSearchDialog.show();
            if (pauseRunnable != null && pauseRunnable.size() > 0) {
                searchExecutorService = Executors.newFixedThreadPool(5);
                for (Runnable runnable : pauseRunnable) {
                    searchExecutorService.execute(runnable);
                }
                pauseRunnable.clear();
                pauseRunnable = null;
            }
            quickSearchDialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
                @Override
                public void onDismiss(DialogInterface dialog) {
                    try {
                        if (searchExecutorService != null) {
                            pauseRunnable = searchExecutorService.shutdownNow();
                            searchExecutorService = null;
                        }
                    } catch (Throwable th) {
                        th.printStackTrace();
                    }
                }
            });
        });
        mBinding.tvChangeLine.setOnClickListener(v -> {
            FastClickCheckUtil.check(v);
            quickLineChange();
        });
        setLoadSir(mBinding.llLayout);
        setupTabletPreview();
    }

    /**
     * 选集网格条目间距(8dp)。用 dp 而不是写死像素, 平板和大屏手机上观感才一致。
     */
    private int seriesGridSpacing() {
        return Math.round(getResources().getDisplayMetrics().density * 8f);
    }

    /**
     * 选集网格列数按 RecyclerView 的实际宽度重算（宽度变化=旋转/分屏；集名长度变化=换了线路）。
     */
    private void updateSeriesGridSpan() {
        if (mBinding == null || seriesAdapter == null || seriesAdapter.getData().isEmpty()) {
            // 还没有集数数据时不动列数，避免先按空数据算窄了再跳回来
            return;
        }
        RecyclerView rv = mBinding.mGridView;
        int width = rv.getWidth();
        if (width <= 0) {
            return;
        }
        int span = Utils.getSeriesGridSpanCount(this, width, seriesAdapter.getData());
        RecyclerView.LayoutManager lm = rv.getLayoutManager();
        if (lm instanceof GridLayoutManager && ((GridLayoutManager) lm).getSpanCount() == span) {
            return;
        }
        // 直接重建 LayoutManager 比 setSpanCount 干净：旧列数留下的布局状态不会影响新的一轮测量
        rv.setLayoutManager(new GridLayoutManager(this, span));
        // 间距装饰是按列数算边距的，列数变了必须换掉
        if (mSeriesSpacing != null) {
            rv.removeItemDecoration(mSeriesSpacing);
        }
        mSeriesSpacing = new GridSpacingItemDecoration(span, seriesGridSpacing(), true);
        rv.addItemDecoration(mSeriesSpacing);
    }

    /**
     * 兜底校验：ScrollView 里高度 wrap_content 的 RecyclerView 偶尔只排到可见高度就停，
     * 表现就是「选集只显示了一部分，点全部才看到全集」。
     * 这里确认最后一行确实排出来了，没有就强制重排一次。
     */
    private void ensureSeriesListFullyLaid() {
        if (mBinding == null || seriesAdapter == null) {
            return;
        }
        RecyclerView rv = mBinding.mGridView;
        rv.post(() -> {
            if (mBinding == null || rv.getLayoutManager() == null || rv.getAdapter() == null) {
                return;
            }
            int itemCount = rv.getAdapter().getItemCount();
            RecyclerView.LayoutManager lm = rv.getLayoutManager();
            if (itemCount == 0 || !(lm instanceof GridLayoutManager)) {
                return;
            }
            GridLayoutManager gridLm = (GridLayoutManager) lm;
            int lastLaid = gridLm.findLastVisibleItemPosition();
            if (lastLaid < 0) {
                // 还没完成这一轮布局，交给正常流程
                return;
            }
            if (lastLaid >= itemCount - 1) {
                return;
            }
            if (seriesRelayoutTried) {
                return;
            }
            seriesRelayoutTried = true;
            rv.setLayoutManager(new GridLayoutManager(this, gridLm.getSpanCount()));
            ensureSeriesListFullyLaid();
        });
    }

    /**
     * 选集列表跟随页面整体滚动后，RecyclerView 自身不能滚，
     * scrollToPosition 不再有效，改用 requestRectangleOnScreen 让外层 ScrollView 滚到该集。
     */
    private void scrollSeriesIntoView(int position) {
        if (mBinding == null || seriesAdapter == null) {
            return;
        }
        if (position < 0 || position >= seriesAdapter.getData().size()) {
            return;
        }
        RecyclerView rv = mBinding.mGridView;
        if (rv.getLayoutManager() == null) {
            return;
        }
        View child = rv.getLayoutManager().findViewByPosition(position);
        if (child != null) {
            child.requestRectangleOnScreen(new Rect(0, 0, child.getWidth(), child.getHeight()), false);
            return;
        }
        // 还没排版出来时等一帧再定位
        rv.post(() -> {
            if (mBinding == null || rv.getLayoutManager() == null) {
                return;
            }
            View item = rv.getLayoutManager().findViewByPosition(position);
            if (item != null) {
                item.requestRectangleOnScreen(new Rect(0, 0, item.getWidth(), item.getHeight()), false);
            }
        });
    }

    /**
     * 平板/大屏(sw600dp)的右侧信息栏直接展示影视详情，不再弹窗。
     * 手机布局没有这些控件，取不到就静默跳过。
     */
    private void fillTabletDetailInfo(VodInfo info) {
        if (info == null) {
            return;
        }
        TextView tvMeta = findViewById(R.id.tv_meta);
        TextView tvActor = findViewById(R.id.tv_actor);
        TextView tvDirector = findViewById(R.id.tv_director);
        TextView tvDes = findViewById(R.id.tv_des);
        if (tvMeta == null && tvActor == null && tvDirector == null && tvDes == null) {
            return;
        }
        if (tvMeta != null) {
            StringBuilder meta = new StringBuilder();
            if (info.year > 0) {
                meta.append(info.year);
            }
            appendMetaItem(meta, info.area);
            appendMetaItem(meta, info.type);
            appendMetaItem(meta, info.note);
            if (meta.length() == 0) {
                tvMeta.setVisibility(View.GONE);
            } else {
                tvMeta.setVisibility(View.VISIBLE);
                tvMeta.setText(meta.toString());
            }
        }
        if (tvActor != null) {
            bindInfoLine(tvActor, "主演：", info.actor);
        }
        if (tvDirector != null) {
            bindInfoLine(tvDirector, "导演：", info.director);
        }
        if (tvDes != null) {
            String des = stripHtmlTag(info.des);
            tvDes.setText(TextUtils.isEmpty(des) ? "暂无简介" : des);
        }
    }

    private void appendMetaItem(StringBuilder sb, String value) {
        if (TextUtils.isEmpty(value) || "未知".equals(value)) {
            return;
        }
        if (sb.length() > 0) {
            sb.append(" · ");
        }
        sb.append(value);
    }

    private void bindInfoLine(TextView tv, String label, String value) {
        if (TextUtils.isEmpty(value) || "未知".equals(value)) {
            tv.setVisibility(View.GONE);
        } else {
            tv.setVisibility(View.VISIBLE);
            tv.setText(label + value);
        }
    }

    /**
     * 简介里常夹着 &lt;br&gt;、&amp;nbsp; 之类的标签/实体，直接展示会变成乱码。
     */
    private String stripHtmlTag(String info) {
        if (TextUtils.isEmpty(info)) {
            return "";
        }
        String text = info.replaceAll("\\<.*?\\>", " ")
                .replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&quot;", "\"")
                .replace("&lt;", "<")
                .replace("&gt;", ">");
        return text.replaceAll("[\\r\\n]+", " ").replaceAll("[\\t ]{2,}", " ").trim();
    }

    /**
     * 平板/大屏(sw600dp)详情页顶部是「左播放器 + 右影视信息」的横向布局,
     * 播放器浮层尺寸需要按占位区的实际宽度动态计算, 这里挂上尺寸监听。
     */
    private void setupTabletPreview() {
        if (mBinding == null || !Utils.isTablet(this)) {
            return;
        }
        isTabletScreen = true;
        mBinding.previewPlayerPlace.addOnLayoutChangeListener((v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) -> {
            int width = right - left;
            // 宽度变化(旋转/分屏)要重算;宽度没变但高度不是 16:9 时(旋转回来的中间态)也要补算一次
            if (width != oldRight - oldLeft || !isTabletPreviewSizeMatched(width)) {
                // 布局回调里直接改 LayoutParams 容易触发重复 requestLayout, 挪到下一帧
                mBinding.previewPlayerPlace.post(this::applyTabletPreviewSize);
            }
        });
        mBinding.previewPlayerPlace.post(this::applyTabletPreviewSize);
    }

    /**
     * 占位区的高度是否已经是它当前宽度对应的 16:9。
     */
    private boolean isTabletPreviewSizeMatched(int width) {
        if (width <= 0 || mBinding == null || mBinding.previewPlayerPlace == null) {
            return true;
        }
        return mBinding.previewPlayerPlace.getHeight() == Math.round(width * 9f / 16f);
    }

    /**
     * 旋转时 Activity 不会重建(manifest 里声明了 configChanges), 这里主动补一次重算,
     * 否则播放器浮层和右侧信息栏会沿用旋转前的小尺寸。
     */
    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (mBinding == null) {
            return;
        }
        if (isTabletScreen) {
            tabletSizeRetry = 0;
            mBinding.previewPlayerPlace.post(this::applyTabletPreviewSize);
        }
        // 旋转后宽度/density 都变了，选集列数和排布要跟着重算，避免只显示一部分
        seriesRelayoutTried = false;
        mBinding.mGridView.post(() -> {
            updateSeriesGridSpan();
            ensureSeriesListFullyLaid();
            // 方向切换也可能把列表量成 0 宽/0 高，这里顺带校验一次（全屏时会自动跳过）
            verifySeriesAreaLaidOut(0);
        });
    }

    /**
     * 按占位区宽度算出 16:9 高度并写回, 然后重新定位播放器浮层。
     */
    private void applyTabletPreviewSize() {
        if (!isTabletScreen || mBinding == null || fullWindows) {
            return;
        }
        View place = mBinding.previewPlayerPlace;
        int width = place.getWidth();
        if (width <= 0) {
            // 宽度还没测量出来(GONE 恢复/首帧), 下一帧再试, 避免死循环只重试有限次
            if (tabletSizeRetry++ < 5) {
                place.post(this::applyTabletPreviewSize);
            }
            return;
        }
        tabletSizeRetry = 0;
        int height = Math.round(width * 9f / 16f);
        ViewGroup.LayoutParams lp = place.getLayoutParams();
        if (lp.height != height) {
            lp.height = height;
            place.setLayoutParams(lp);
        }
        //右侧信息栏(片名/元信息/简介)高度与播放器齐平;窄屏平板的 16:9 只有 160dp 左右,给个下限保证简介可见
        View infoColumn = findViewById(R.id.ll_info_column);
        if (infoColumn != null) {
            int minHeight = Math.round(getResources().getDisplayMetrics().density * 230f);
            int columnHeight = Math.max(height, minHeight);
            ViewGroup.LayoutParams ilp = infoColumn.getLayoutParams();
            if (ilp.height != columnHeight) {
                ilp.height = columnHeight;
                infoColumn.setLayoutParams(ilp);
            }
        }
        // 等这一帧布局走完再取位置, 否则拿到的是旧坐标
        place.post(this::layoutPreviewOverPlace);
        // 旋转过程中宽度可能还会变一帧, 下一帧发现宽度不同就再算一次
        place.post(() -> {
            if (!isTabletScreen || mBinding == null || fullWindows) {
                return;
            }
            if (place.getWidth() > 0 && place.getWidth() != width) {
                applyTabletPreviewSize();
            }
        });
    }

    /**
     * 把播放器浮层贴到占位区的位置上(占位区在左列, 浮层是根布局的直接子 View)。
     */
    private void layoutPreviewOverPlace() {
        if (!isTabletScreen || mBinding == null || fullWindows) {
            return;
        }
        View place = mBinding.previewPlayerPlace;
        int width = place.getWidth();
        int height = place.getHeight();
        if (width <= 0 || height <= 0) {
            return;
        }
        // 用窗口坐标做差, 不关心中间套了几层容器(LoadSir 会把 llLayout 再包一层)
        int[] placeLocation = new int[2];
        place.getLocationInWindow(placeLocation);
        int[] rootLocation = new int[2];
        mBinding.getRoot().getLocationInWindow(rootLocation);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(width, height);
        lp.leftMargin = placeLocation[0] - rootLocation[0];
        lp.topMargin = placeLocation[1] - rootLocation[1];
        mBinding.previewPlayer.setLayoutParams(lp);
        windowsPreview = lp;
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (openBackgroundPlay) {
            playServerSwitch(true);
        }
    }

    private void initReceiver() {
        // 注册广播接收器
        if (mHomeKeyReceiver == null) {
            mHomeKeyReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    String action = intent.getAction();
                    if (action != null && action.equals(Intent.ACTION_CLOSE_SYSTEM_DIALOGS)) {
                        openBackgroundPlay = Hawk.get(HawkConfig.BACKGROUND_PLAY_TYPE, 0) == 1 && playFragment.getPlayer() != null && playFragment.getPlayer().isPlaying();
                    }
                }
            };
            // Android 14+ 要求动态注册的接收器显式声明导出性, 否则抛 SecurityException
            ContextCompat.registerReceiver(this, mHomeKeyReceiver, new IntentFilter(Intent.ACTION_CLOSE_SYSTEM_DIALOGS), ContextCompat.RECEIVER_NOT_EXPORTED);
        }
    }

    /**
     * 排序(倒序)
     */
    public void sortSeries() {
        if (vodInfo != null && vodInfo.seriesMap.size() > 0) {
            vodInfo.reverseSort = !vodInfo.reverseSort;
            isReverse = !isReverse;
            vodInfo.reverse();
            vodInfo.playIndex = (vodInfo.seriesMap.get(vodInfo.playFlag).size() - 1) - vodInfo.playIndex;
//                    insertVod(sourceKey, vodInfo);

            seriesAdapter.notifyDataSetChanged();
        }
    }

    public void showAllSeriesDialog() {
        if (fullWindows) {
            mAllSeriesRightDialog = new XPopup.Builder(this)
                    .isViewMode(true)//隐藏导航栏(手势条)在dialog模式下会闪一下,改为view模式,但需处理onBackPress的隐藏,下方同理
                    .hasNavigationBar(false)
                    .popupHeight(ScreenUtils.getScreenHeight())
                    .popupPosition(PopupPosition.Right)
                    .enableDrag(false)//禁用拖拽,内部有横向rv
                    .asCustom(new AllVodSeriesRightDialog(this));
            mAllSeriesRightDialog.show();
        } else {
            mAllSeriesBottomDialog = new XPopup.Builder(this)
                    .isViewMode(true)
                    .hasNavigationBar(false)
                    .maxHeight(ScreenUtils.getScreenHeight() - (ScreenUtils.getScreenHeight() / 4))
                    .asCustom(new AllVodSeriesBottomDialog(this, seriesAdapter.getData(), (position, text) -> {
                        chooseSeries(position, false);
                    }));
            mAllSeriesBottomDialog.show();
        }
    }

    private void chooseFlag(int position) {
        //新选中的flag
        String newFlag = seriesFlagAdapter.getData().get(position).name;
        if (vodInfo != null && !vodInfo.playFlag.equals(newFlag)) {
            for (int i = 0; i < vodInfo.seriesFlags.size(); i++) {//遍历flag集合
                VodInfo.VodSeriesFlag flag = vodInfo.seriesFlags.get(i);
                if (flag.name.equals(vodInfo.playFlag)) {//取消当前播放的选中状态
                    flag.selected = false;
                    seriesFlagAdapter.notifyItemChanged(i);
                    break;
                }
            }
            //新选中的flag
            VodInfo.VodSeriesFlag flag = vodInfo.seriesFlags.get(position);
            flag.selected = true;
            //清除上一个线路集数的选中状态
            List<VodInfo.VodSeries> currentSeriesList = vodInfo.seriesMap.get(vodInfo.playFlag);
            if (currentSeriesList.size() > vodInfo.playIndex) {//有效集数
                currentSeriesList.get(vodInfo.playIndex).selected = false;
            }
            vodInfo.playFlag = newFlag;
            seriesFlagAdapter.notifyItemChanged(position);
            refreshList();
        }
    }

    private void chooseSeries(int position, boolean reloadWithChangeLine) {
        if (vodInfo != null && vodInfo.seriesMap.get(vodInfo.playFlag).size() > 0) {
            boolean reload = false;
            for (int j = 0; j < vodInfo.seriesMap.get(vodInfo.playFlag).size(); j++) {
                seriesAdapter.getData().get(j).selected = false;
                seriesAdapter.notifyItemChanged(j);
            }
            //解决倒叙不刷新
            if (vodInfo.playIndex != position) {
                seriesAdapter.getData().get(position).selected = true;
                seriesAdapter.notifyItemChanged(position);
                vodInfo.playIndex = position;

                reload = true;
            }
            //解决当前集不刷新的BUG
            if (!preFlag.isEmpty() && !vodInfo.playFlag.equals(preFlag)) {
                reload = true;
            }

            seriesAdapter.getData().get(vodInfo.playIndex).selected = true;
            seriesAdapter.notifyItemChanged(vodInfo.playIndex);

            //选集全屏 想选集不全屏的注释下面一行
            if (!showPreview || reload || reloadWithChangeLine) {
                jumpToPlay();
            }
        }
    }

    private void initCheckedSourcesForSearch() {
        mCheckSources = SearchHelper.getSourcesForSearch();
    }

    private List<Runnable> pauseRunnable = null;

    private void jumpToPlay() {
        if (vodInfo != null && vodInfo.seriesMap.get(vodInfo.playFlag).size() > 0) {
            preFlag = vodInfo.playFlag;
            //更新播放地址
            Bundle bundle = new Bundle();
            //保存历史
            insertVod(sourceKey, vodInfo);
            bundle.putString("sourceKey", sourceKey);
//            bundle.putSerializable("VodInfo", vodInfo);
            App.getInstance().setVodInfo(vodInfo);
            if (previewVodInfo == null) {
                try {
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    ObjectOutputStream oos = new ObjectOutputStream(bos);
                    oos.writeObject(vodInfo);
                    oos.flush();
                    oos.close();
                    ObjectInputStream ois = new ObjectInputStream(new ByteArrayInputStream(bos.toByteArray()));
                    previewVodInfo = (VodInfo) ois.readObject();
                } catch (Exception e) {
                    e.printStackTrace();
                }
            }
            if (previewVodInfo != null) {
                previewVodInfo.playerCfg = vodInfo.playerCfg;
                previewVodInfo.playFlag = vodInfo.playFlag;
                previewVodInfo.playIndex = vodInfo.playIndex;
                previewVodInfo.seriesMap = vodInfo.seriesMap;
//                    bundle.putSerializable("VodInfo", previewVodInfo);
                App.getInstance().setVodInfo(previewVodInfo);
            }
            playFragment.setData(bundle);

            //定位选集（网格 + 整页滚动，用外层 ScrollView 滚到当前集）
            scrollSeriesIntoView(vodInfo.playIndex);
        }
    }

    @SuppressLint("NotifyDataSetChanged")
    void refreshList() {
        int seriesSize = vodInfo.seriesMap.get(vodInfo.playFlag).size();
        if (seriesSize > 0 && seriesSize <= vodInfo.playIndex) {//当前集数大于新选线路的总集数,设置为最后一集
            vodInfo.playIndex = seriesSize - 1;
        }

        if (vodInfo.seriesMap.get(vodInfo.playFlag) != null) {
            boolean canSelect = true;
            for (int j = 0; j < vodInfo.seriesMap.get(vodInfo.playFlag).size(); j++) {
                if (vodInfo.seriesMap.get(vodInfo.playFlag).get(j).selected) {
                    canSelect = false;
                    break;
                }
            }
            if (canSelect)
                vodInfo.seriesMap.get(vodInfo.playFlag).get(vodInfo.playIndex).selected = true;
        }
        seriesAdapter.setNewData(vodInfo.seriesMap.get(vodInfo.playFlag));
        // 换了线路/数据源后集名长度可能变化，列数跟着重算
        seriesRelayoutTried = false;
        updateSeriesGridSpan();
        ensureSeriesListFullyLaid();
    }

    private void initViewModel() {
        sourceViewModel = new ViewModelProvider(this).get(SourceViewModel.class);
        sourceViewModel.detailResult.observe(this, new Observer<AbsXml>() {
            @Override
            public void onChanged(AbsXml absXml) {
                if (absXml != null && absXml.movie != null && absXml.movie.videoList != null && absXml.movie.videoList.size() > 0) {
                    showSuccess();
                    mVideo = absXml.movie.videoList.get(0);
                    vodInfo = new VodInfo();
                    vodInfo.setVideo(mVideo);
                    vodInfo.sourceKey = mVideo.sourceKey;

                    mBinding.tvName.setText(TextUtils.isEmpty(mVideo.name) ? "暂无信息" : mVideo.name);
                    String srcName = ApiConfig.get().getSource(mVideo.sourceKey).getName();
                    mBinding.tvSite.setText("来源：" + (TextUtils.isEmpty(srcName) ? "未知" : srcName));
                    // 平板右侧栏直接展示影视信息（无弹窗）
                    fillTabletDetailInfo(vodInfo);

                    if (vodInfo.seriesMap != null && vodInfo.seriesMap.size() > 0) {//线路
                        mBinding.mGridViewFlag.setVisibility(View.VISIBLE);
                        mBinding.mGridView.setVisibility(View.VISIBLE);
                        mBinding.mEmptyPlaylist.setVisibility(View.GONE);

                        VodInfo vodInfoRecord = RoomDataManger.getVodInfo(sourceKey, vodId);
                        // 读取历史记录
                        if (vodInfoRecord != null) {
                            vodInfo.playIndex = Math.max(vodInfoRecord.playIndex, 0);
                            vodInfo.playFlag = vodInfoRecord.playFlag;
                            vodInfo.playerCfg = vodInfoRecord.playerCfg;
                            vodInfo.reverseSort = vodInfoRecord.reverseSort;
                        } else {
                            vodInfo.playIndex = 0;
                            vodInfo.playFlag = null;
                            vodInfo.playerCfg = "";
                            vodInfo.reverseSort = false;
                        }

                        if (vodInfo.reverseSort) {
                            vodInfo.reverse();
                        }

                        if (vodInfo.playFlag == null || !vodInfo.seriesMap.containsKey(vodInfo.playFlag))
                            vodInfo.playFlag = (String) vodInfo.seriesMap.keySet().toArray()[0];

                        int flagScrollTo = 0;
                        for (int j = 0; j < vodInfo.seriesFlags.size(); j++) {
                            VodInfo.VodSeriesFlag flag = vodInfo.seriesFlags.get(j);
                            if (flag.name.equals(vodInfo.playFlag)) {
                                flagScrollTo = j;
                                flag.selected = true;
                            } else
                                flag.selected = false;
                        }
//                        setTextShow(tvPlayUrl, "播放地址：", vodInfo.seriesMap.get(vodInfo.playFlag).get(0).url);
                        //设置线路数据
                        seriesFlagAdapter.setNewData(vodInfo.seriesFlags);
                        mBinding.mGridViewFlag.scrollToPosition(flagScrollTo);

                        refreshList();
                        if (showPreview) {
                            jumpToPlay();
                            mBinding.previewPlayer.setVisibility(View.VISIBLE);
                            toggleSubtitleTextSize();
                        }
                        // startQuickSearch();
                    } else {//空布局
                        mBinding.mGridViewFlag.setVisibility(View.GONE);
                        mBinding.mGridView.setVisibility(View.GONE);
                        mBinding.mEmptyPlaylist.setVisibility(View.VISIBLE);
                    }
                } else {
                    showEmpty();
                    mBinding.previewPlayer.setVisibility(View.GONE);
                    autoSearchOnEmpty();
                }
            }
        });
    }

    private String getHtml(String label, String content) {
        if (content == null) {
            content = "";
        }
        return label + "<font color=\"#FFFFFF\">" + content + "</font>";
    }

    private void initData() {
        Intent intent = getIntent();
        if (intent != null && intent.getExtras() != null) {
            Bundle bundle = intent.getExtras();
            // 列表页点海报时带过来的片名，详情取不到时用它兜底去聚合搜索
            pendingTitle = bundle.getString("title", "");
            loadDetail(bundle.getString("id", null), bundle.getString("sourceKey", ""));
        }
    }

    private void loadDetail(String vid, String key) {
        if (vid != null) {
            vodId = vid;
            sourceKey = key;
            showLoading();
            sourceViewModel.getDetail(sourceKey, vodId);
            boolean isVodCollect = RoomDataManger.isVodCollect(sourceKey, vodId);
            isCollected = isVodCollect;
            updateCollectIcon();
        }
    }

    /**
     * 详情为空时的兜底：当前数据源取不到详情（源站鉴权 / 接口变动），直接把片名交给聚合搜索，
     * 去其它源里找同名影片，而不是停在一片“暂无数据”的白页上。
     */
    private void autoSearchOnEmpty() {
        if (autoSearchedOnEmpty || TextUtils.isEmpty(pendingTitle)) return;
        autoSearchedOnEmpty = true;
        ToastUtils.showShort("当前数据源暂无详情，已为你聚合搜索");
        Bundle bundle = new Bundle();
        bundle.putString("title", pendingTitle);
        jumpActivity(FastSearchActivity.class, bundle);
        finish();
    }

    private void updateCollectIcon() {
        int color = isCollected ? 0xFFFF4081 : getResources().getColor(R.color.text_foreground);
        mBinding.tvCollect.setColorFilter(color);
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void refresh(RefreshEvent event) {
        if (event.type == RefreshEvent.TYPE_REFRESH) {
            if (event.obj != null) {
                if (event.obj instanceof Integer) {
                    int index = (int) event.obj;
                    for (int j = 0; j < vodInfo.seriesMap.get(vodInfo.playFlag).size(); j++) {
                        seriesAdapter.getData().get(j).selected = false;
                        seriesAdapter.notifyItemChanged(j);
                    }
                    seriesAdapter.getData().get(index).selected = true;
                    seriesAdapter.notifyItemChanged(index);
                    //mBinding.mGridView.setSelection(index);
                    vodInfo.playIndex = index;
                    //保存历史
                    insertVod(sourceKey, vodInfo);
                } else if (event.obj instanceof JSONObject) {
                    vodInfo.playerCfg = ((JSONObject) event.obj).toString();
                    //保存历史
                    insertVod(sourceKey, vodInfo);
                }

            }
        } else if (event.type == RefreshEvent.TYPE_QUICK_SEARCH_SELECT) {
            if (event.obj != null) {
                Movie.Video video = (Movie.Video) event.obj;
                loadDetail(video.id, video.sourceKey);
            }
        } else if (event.type == RefreshEvent.TYPE_QUICK_SEARCH_WORD_CHANGE) {
            if (event.obj != null) {
                String word = (String) event.obj;
                switchSearchWord(word);
            }
        } else if (event.type == RefreshEvent.TYPE_QUICK_SEARCH_RESULT) {
            try {
                searchData(event.obj == null ? null : (AbsXml) event.obj);
            } catch (Exception e) {
                searchData(null);
            }
        }
    }

    private String searchTitle = "";
    private boolean hadQuickStart = false;
    private final List<Movie.Video> quickSearchData = new ArrayList<>();
    private final List<String> quickSearchWord = new ArrayList<>();
    private ExecutorService searchExecutorService = null;

    private void switchSearchWord(String word) {
        OkGo.getInstance().cancelTag("quick_search");
        quickSearchData.clear();
        searchTitle = word;
        searchResult();
    }

    private void startQuickSearch() {
        initCheckedSourcesForSearch();
        if (hadQuickStart)
            return;
        hadQuickStart = true;
        OkGo.getInstance().cancelTag("quick_search");
        quickSearchWord.clear();
        searchTitle = mVideo.name;
        quickSearchData.clear();
        quickSearchWord.addAll(SearchHelper.splitWords(searchTitle));
        // 分词
        OkGo.<String>get("http://api.pullword.com/get.php?source=" + URLEncoder.encode(searchTitle) + "&param1=0&param2=0&json=1")
                .tag("fenci")
                .execute(new AbsCallback<String>() {
                    @Override
                    public String convertResponse(okhttp3.Response response) throws Throwable {
                        if (response.body() != null) {
                            return response.body().string();
                        } else {
                            throw new IllegalStateException("网络请求错误");
                        }
                    }

                    @Override
                    public void onSuccess(Response<String> response) {
                        String json = response.body();
                        try {
                            for (JsonElement je : new Gson().fromJson(json, JsonArray.class)) {
                                quickSearchWord.add(je.getAsJsonObject().get("t").getAsString());
                            }
                        } catch (Throwable th) {
                            th.printStackTrace();
                        }
                        List<String> words = new ArrayList<>(new HashSet<>(quickSearchWord));
                        EventBus.getDefault().post(new RefreshEvent(RefreshEvent.TYPE_QUICK_SEARCH_WORD, words));
                    }

                    @Override
                    public void onError(Response<String> response) {
                        super.onError(response);
                    }
                });

        searchResult();
    }

    private void searchResult() {
        try {
            if (searchExecutorService != null) {
                searchExecutorService.shutdownNow();
                searchExecutorService = null;
            }
        } catch (Throwable th) {
            th.printStackTrace();
        }
        searchExecutorService = Executors.newFixedThreadPool(5);
        List<SourceBean> searchRequestList = new ArrayList<>();
        searchRequestList.addAll(ApiConfig.get().getSourceBeanList());
        SourceBean home = ApiConfig.get().getHomeSourceBean();
        searchRequestList.remove(home);
        searchRequestList.add(0, home);

        ArrayList<String> siteKey = new ArrayList<>();
        for (SourceBean bean : searchRequestList) {
            if (!bean.isSearchable() || !bean.isQuickSearch()) {
                continue;
            }
            if (mCheckSources != null && !mCheckSources.containsKey(bean.getKey())) {
                continue;
            }
            siteKey.add(bean.getKey());
        }
        for (String key : siteKey) {
            searchExecutorService.execute(new Runnable() {
                @Override
                public void run() {
                    sourceViewModel.getQuickSearch(key, searchTitle);
                }
            });
        }
    }

    private void searchData(AbsXml absXml) {
        if (absXml != null && absXml.movie != null && absXml.movie.videoList != null && absXml.movie.videoList.size() > 0) {
            List<Movie.Video> data = new ArrayList<>();
            for (Movie.Video video : absXml.movie.videoList) {
                // 去除当前相同的影片
                if (video.sourceKey.equals(sourceKey) && video.id.equals(vodId))
                    continue;
                data.add(video);
            }
            quickSearchData.addAll(data);
            EventBus.getDefault().post(new RefreshEvent(RefreshEvent.TYPE_QUICK_SEARCH, data));
        }
    }

    private void insertVod(String sourceKey, VodInfo vodInfo) {
        if (Hawk.get(HawkConfig.PRIVATE_BROWSING, false)) {//无痕浏览
            return;
        }
        try {
            vodInfo.playNote = vodInfo.seriesMap.get(vodInfo.playFlag).get(vodInfo.playIndex).name;
        } catch (Throwable th) {
            vodInfo.playNote = "";
        }
        RoomDataManger.insertVodRecord(sourceKey, vodInfo);
        EventBus.getDefault().post(new RefreshEvent(RefreshEvent.TYPE_HISTORY_REFRESH));
    }

    @Override
    protected void onDestroy() {
        // 销毁阶段任何异常都会被包装成 RuntimeException 直接崩溃，这里的注销一律容错：
        // 接收器可能因页面异常提前结束而从未注册成功，重复注销会抛 IllegalArgumentException
        try {
            registerActionReceiver(false);
        } catch (Throwable th) {
            th.printStackTrace();
        }
        super.onDestroy();
        try {
            unregisterReceiver(mBatteryReceiver);
        } catch (Throwable th) {
            th.printStackTrace();
        }
        // 注销广播接收器
        if (mHomeKeyReceiver != null) {
            try {
                unregisterReceiver(mHomeKeyReceiver);
            } catch (Throwable th) {
                th.printStackTrace();
            }
            mHomeKeyReceiver = null;
        }

        try {
            if (searchExecutorService != null) {
                searchExecutorService.shutdownNow();
                searchExecutorService = null;
            }
        } catch (Throwable th) {
            th.printStackTrace();
        }
        OkGo.getInstance().cancelTag("fenci");
        OkGo.getInstance().cancelTag("detail");
        OkGo.getInstance().cancelTag("quick_search");
        toggleScreenShotListen(false);
    }

    @Override
    public void onBackPressed() {
        if (mAllSeriesRightDialog != null && mAllSeriesRightDialog.isShow()) {
            mAllSeriesRightDialog.dismiss();
            return;
        }
        if (mAllSeriesBottomDialog != null && mAllSeriesBottomDialog.isShow()) {
            mAllSeriesBottomDialog.dismiss();
            return;
        }
        if (playFragment.hideAllDialogSuccess()) {//fragment有弹窗隐藏并拦截返回
            return;
        }
        if (fullWindows) {
            toggleFullPreview();
            // 焦点还给选集：等到下一帧、且列表真的可见时再要，
            // 否则 ScrollView 会把一个还没测出尺寸的列表当成焦点目标，把页面滚到空白处
            mBinding.mGridView.post(() -> {
                if (mBinding != null && mBinding.mGridView.getVisibility() == View.VISIBLE) {
                    mBinding.mGridView.requestFocus();
                }
            });
            return;
        }
        super.onBackPressed();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event != null && playFragment != null && fullWindows) {
            if (playFragment.dispatchKeyEvent(event)) {
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    // preview
    VodInfo previewVodInfo = null;
    boolean showPreview = Hawk.get(HawkConfig.SHOW_PREVIEW, true);
    ; // true 开启 false 关闭
    boolean fullWindows = false;
    /**
     * 平板/大屏(sw600dp): 非全屏时顶部为左视频 + 右信息的横向布局, 播放器需要按占位区动态定位
     */
    private boolean isTabletScreen = false;
    /**
     * 占位区宽度为 0 时的重试次数(上限 5 帧, 防止死循环)
     */
    private int tabletSizeRetry = 0;
    ViewGroup.LayoutParams windowsPreview = null;
    ViewGroup.LayoutParams windowsFull = null;

    public void toggleFullPreview() {
        if (windowsPreview == null) {
            windowsPreview = mBinding.previewPlayer.getLayoutParams();
        }
        if (windowsFull == null) {//全屏尺寸
            windowsFull = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        }
        fullWindows = !fullWindows;

        // 先恢复/隐藏页面主体的「线路」「选集」，而且这里只能用 INVISIBLE，不能用 GONE：
        // 全屏时播放器是 MATCH_PARENT 的浮层，页面主体本来就被完全盖住，隐藏只是"保险"。
        // 用 GONE 会让这两个 RecyclerView 退出布局流程，退出全屏再从 GONE 恢复时，
        // 它们经常被量成 0 宽/0 高（条目一个都画不出来，看起来就是「选集标题下面一片空白」），
        // 光 requestLayout 还修不回来。INVISIBLE 保留布局，全屏进出不会造成重新测量，从根上避开这个问题。
        mBinding.mGridView.setVisibility(fullWindows ? View.INVISIBLE : View.VISIBLE);
        mBinding.mGridViewFlag.setVisibility(fullWindows ? View.INVISIBLE : View.VISIBLE);

        //交由fragment处理播放器全屏逻辑
        playFragment.changedLandscape(fullWindows);
        //activity处理预览尺寸(全屏/非全屏预览)
        if (fullWindows) {
            mBinding.previewPlayer.setLayoutParams(windowsFull);
        } else if (isTabletScreen) {
            //平板的预览尺寸是算出来的, 旋转后可能变化, 退出全屏时重算一次
            mBinding.previewPlayer.setLayoutParams(windowsPreview);
            applyTabletPreviewSize();
        } else {
            mBinding.previewPlayer.setLayoutParams(windowsPreview);
        }
        if (!fullWindows) {
            relayoutSeriesAreaAfterFullscreen();
        }

        //全屏下禁用详情页几个按键的焦点 防止上键跑过来
        mBinding.tvSort.setFocusable(!fullWindows);
        mBinding.tvCollect.setFocusable(!fullWindows);
        mBinding.tvExternalPlay.setFocusable(!fullWindows);
        toggleSubtitleTextSize();
    }

    /**
     * 退出全屏后把「线路 + 选集」区域重新排一遍。
     *
     * <p>全屏进出会伴随屏幕方向切换（切回来时宽度、密度都变了）和沉浸栏切换，
     * 这个过程中 RecyclerView 很容易被量成 0 宽/0 高 —— 表现出来就是「选集标题下面一片空白，页面到底了」。
     * 只 post 一帧去算列数是不可靠的（那一刻方向可能还没切完），所以分三拍：
     * 下一帧算列数、150ms 后校验、600ms 再校验；校验发现条目没排出来就重新挂一次适配器强排。
     */
    private void relayoutSeriesAreaAfterFullscreen() {
        if (mBinding == null) {
            return;
        }
        final RecyclerView rv = mBinding.mGridView;
        seriesRelayoutTried = false;
        seriesRebuildForcedThisCycle = false;
        rv.post(() -> {
            if (!canRelayoutSeriesArea()) {
                return;
            }
            updateSeriesGridSpan();
            verifySeriesAreaLaidOut(0);
        });
        rv.postDelayed(() -> {
            if (!canRelayoutSeriesArea()) {
                return;
            }
            updateSeriesGridSpan();
            ensureSeriesListFullyLaid();
            verifySeriesAreaLaidOut(1);
        }, 150);
        rv.postDelayed(() -> {
            if (!canRelayoutSeriesArea()) {
                return;
            }
            updateSeriesGridSpan();
            verifySeriesAreaLaidOut(2);
            if (seriesRebuildForcedThisCycle || seriesAdapter == null || seriesAdapter.getItemCount() == 0) {
                return;
            }
            // 检测看不出问题也要强制重排一次：RecyclerView 有可能"内部尺寸看着正常、实际一个条目都没画出来"，
            // 这种情况只能靠重新挂一次适配器保证排出正确结果。整个退出全屏只做一次，不会反复闪。
            rebuildSeriesLists();
            rv.postDelayed(() -> verifySeriesAreaLaidOut(0), 250);
        }, 600);
    }

    /**
     * 只有页面在前台、且不在全屏时才允许动这两个列表（全屏下它们本就是隐藏的）
     */
    private boolean canRelayoutSeriesArea() {
        return mBinding != null && !isFinishing() && !isDestroyed() && !fullWindows;
    }

    /**
     * 校验「选集」是不是真的排出来了：有数据却一个条目都没有、或者条目被量成 0 高/推到可视区外，
     * 都算坏状态，重新挂一次适配器从零排。最多自愈 2 轮，避免死循环。
     */
    private void verifySeriesAreaLaidOut(int attempt) {
        if (!canRelayoutSeriesArea() || seriesAdapter == null) {
            return;
        }
        final RecyclerView rv = mBinding.mGridView;
        int itemCount = seriesAdapter.getItemCount();
        if (itemCount == 0) {
            // 有集数数据、列表却是空的：把数据重新灌一遍
            if (vodInfo != null && vodInfo.seriesMap != null && vodInfo.playFlag != null) {
                List<VodInfo.VodSeries> series = vodInfo.seriesMap.get(vodInfo.playFlag);
                if (series != null && !series.isEmpty()) {
                    seriesAdapter.setNewData(series);
                    seriesAdapter.notifyDataSetChanged();
                    rv.requestLayout();
                }
            }
            return;
        }
        // 显隐被别的路径改坏了（比如空态回调），顺手纠正
        if (rv.getVisibility() != View.VISIBLE || mBinding.mGridViewFlag.getVisibility() != View.VISIBLE) {
            mBinding.mGridViewFlag.setVisibility(View.VISIBLE);
            rv.setVisibility(View.VISIBLE);
            mBinding.mEmptyPlaylist.setVisibility(View.GONE);
        }
        boolean broken = rv.getChildCount() == 0
                || rv.getWidth() <= 0
                || rv.getHeight() <= 0
                || isSeriesChildCollapsed(rv);
        if (!broken || attempt > 2) {
            return;
        }
        rebuildSeriesLists();
        rv.postDelayed(() -> verifySeriesAreaLaidOut(attempt + 1), 200);
    }

    /**
     * 第一个有宽度的条目是不是「画不出来」：高度为 0（被量扁）或被推到列表可视区右侧之外
     */
    private boolean isSeriesChildCollapsed(RecyclerView rv) {
        for (int i = 0; i < rv.getChildCount(); i++) {
            View child = rv.getChildAt(i);
            if (child != null && child.getWidth() > 0) {
                return child.getHeight() <= 0 || child.getLeft() >= rv.getWidth();
            }
        }
        return false;
    }

    /**
     * 把「线路」「选集」两个列表整个重新挂载一遍。
     *
     * <p>RecyclerView 从 GONE 恢复/方向切换被打断之后，内部可能留着「条目位置都对、尺寸全是 0」的布局状态，
     * 这种状态 requestLayout 修不回来（它会认为布局已经是最新的），只能断一次适配器强制从零排。
     */
    private void rebuildSeriesLists() {
        if (mBinding == null) {
            return;
        }
        seriesRebuildForcedThisCycle = true;
        RecyclerView rv = mBinding.mGridView;
        int width = rv.getWidth();
        if (width <= 0) {
            width = mBinding.llLayout.getWidth();
        }
        List<VodInfo.VodSeries> data = seriesAdapter == null ? null : seriesAdapter.getData();
        int span = Utils.getSeriesGridSpanCount(this, width, data);
        rv.setAdapter(null);
        rv.setLayoutManager(new GridLayoutManager(this, span));
        // 间距装饰是按列数算边距的，重建列表要一起换掉
        if (mSeriesSpacing != null) {
            rv.removeItemDecoration(mSeriesSpacing);
        }
        mSeriesSpacing = new GridSpacingItemDecoration(span, seriesGridSpacing(), true);
        rv.addItemDecoration(mSeriesSpacing);
        if (seriesAdapter != null) {
            rv.setAdapter(seriesAdapter);
            seriesAdapter.notifyDataSetChanged();
        }
        RecyclerView flagRv = mBinding.mGridViewFlag;
        if (seriesFlagAdapter != null) {
            flagRv.setAdapter(null);
            flagRv.setAdapter(seriesFlagAdapter);
            seriesFlagAdapter.notifyDataSetChanged();
        }
        // 高度是 wrap_content 的列表重排了，外层也要重新量一次
        if (rv.getParent() instanceof View) {
            ((View) rv.getParent()).requestLayout();
        }
        mBinding.llLayout.requestLayout();
    }

    /**
     * 保底：非全屏状态下「线路」「选集」不该是 GONE。
     * 万一哪条路径（退出全屏、空态回调、方向切换）把显隐状态留在了错误的一侧，回到页面前台时纠正回来。
     */
    private void restoreSeriesAreaIfHidden() {
        if (mBinding == null || fullWindows || vodInfo == null
                || vodInfo.seriesMap == null || vodInfo.seriesMap.isEmpty()) {
            return;
        }
        if (mBinding.mGridView.getVisibility() != View.VISIBLE
                || mBinding.mGridViewFlag.getVisibility() != View.VISIBLE) {
            mBinding.mGridViewFlag.setVisibility(View.VISIBLE);
            mBinding.mGridView.setVisibility(View.VISIBLE);
            mBinding.mEmptyPlaylist.setVisibility(View.GONE);
            relayoutSeriesAreaAfterFullscreen();
        }
    }

    void toggleSubtitleTextSize() {
        int subtitleTextSize = SubtitleHelper.getTextSize(this);
        if (!fullWindows) {
            subtitleTextSize *= 0.6;
        }
        EventBus.getDefault().post(new RefreshEvent(RefreshEvent.TYPE_SUBTITLE_SIZE_CHANGE, subtitleTextSize));
    }

    public void use1DMDownload() {
        if (vodInfo != null && vodInfo.seriesMap.get(vodInfo.playFlag).size() > 0) {
            VodInfo.VodSeries vod = vodInfo.seriesMap.get(vodInfo.playFlag).get(vodInfo.playIndex);
            String url = TextUtils.isEmpty(playFragment.getFinalUrl()) ? vod.url : playFragment.getFinalUrl();
            // 创建Intent对象，启动1DM App
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            intent.setDataAndType(Uri.parse(url), "video/mp4");
            intent.putExtra("title", vodInfo.name + " " + vod.name); // 传入文件保存名
//            intent.setClassName("idm.internet.download.manager.plus", "idm.internet.download.manager.MainActivity");
            intent.setClassName("idm.internet.download.manager.plus", "idm.internet.download.manager.Downloader");
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);

            // 检查1DM App是否已安装
            PackageManager pm = getPackageManager();
            List<ResolveInfo> activities = pm.queryIntentActivities(intent, 0);
            boolean isIntentSafe = activities.size() > 0;

            if (isIntentSafe) {
                startActivity(intent); // 启动1DM App
            } else {
                // 如果1DM App未安装，提示用户安装1DM App
                AlertDialog.Builder builder = new AlertDialog.Builder(this);
                builder.setTitle("请先安装1DM+下载管理器");
                builder.setMessage("为了下载视频，请先安装1DM+下载管理器。是否现在安装？");
                builder.setPositiveButton("立即下载", new DialogInterface.OnClickListener() {

                    public void onClick(DialogInterface dialog, int which) {
                        // 跳转到下载链接
                        Intent downloadIntent = new Intent(Intent.ACTION_VIEW, Uri.parse("https://od.lk/d/MzRfMTg0NTcxMDdf/1DM _v15.6.apk"));
                        startActivity(downloadIntent);
                    }
                });
                builder.setNegativeButton("取消", null);
                builder.show();
            }
        } else {
            ToastUtils.showShort("资源异常,请稍后重试");
        }
    }

    /**
     * 用外部播放器打开当前集数。
     * 设置里指定了默认外部播放器（如 MX / VLC）时直接拉起该播放器；
     * 没指定（默认「每次询问」）时仍通过 ACTION_VIEW 拉起系统"用以下应用打开"面板，
     * 面板内已包含系统播放器 / MX 播放器 / VLC 等，由用户自行选择。
     */
    private void showExternalPlayerChooser() {
        if (playFragment == null) {
            ToastUtils.showShort("请开启预览后再用外部播放器");
            return;
        }
        int preferType = Hawk.get(HawkConfig.EXTERNAL_PLAYER, 0);
        if (preferType >= 10 && PlayerHelper.getPlayerExist(preferType)) {
            playFragment.playExternal(preferType);
            return;
        }
        playFragment.playExternal(0);
    }

    /**
     * 画中画模式
     */
    public void enterPip() {
        if (Utils.supportsPiPMode()) {
            // 预览播放器可能还没创建好或已经销毁，这里直接挡住，避免后面一连串 getPlayer() 抛 NPE
            if (playFragment == null || playFragment.getPlayer() == null || playFragment.getController() == null) {
                ToastUtils.showShort("播放器尚未就绪");
                return;
            }
            // 创建一个Intent对象，模拟按下Home键
            Intent intent = new Intent(Intent.ACTION_MAIN);
            intent.addCategory(Intent.CATEGORY_HOME);
            startActivity(intent);

            // Calculate Video Resolution
            int vWidth = playFragment.getPlayer().getVideoSize()[0];
            int vHeight = playFragment.getPlayer().getVideoSize()[1];
            Rational ratio;
            if (vWidth != 0) {
                if ((((double) vWidth) / ((double) vHeight)) > 2.39) {
                    vHeight = (int) (((double) vWidth) / 2.35);
                }
                ratio = new Rational(vWidth, vHeight);
            } else {
                ratio = new Rational(16, 9);
            }
            List<RemoteAction> actions = new ArrayList<>();
            actions.add(generateRemoteAction(android.R.drawable.ic_media_previous, IntentKey.BROADCAST_ACTION_PREV, "Prev", "Play Previous"));
            actions.add(generateRemoteAction(android.R.drawable.ic_media_play, IntentKey.BROADCAST_ACTION_PLAYPAUSE, "Play", "Play/Pause"));
            actions.add(generateRemoteAction(android.R.drawable.ic_media_next, IntentKey.BROADCAST_ACTION_NEXT, "Next", "Play Next"));
            // 截图源区域：只取视频画面，避免把顶栏/其它 UI 一起缩进画中画
            Rect sourceRect = new Rect();
            int[] location = new int[2];
            playFragment.getPlayer().getLocationInWindow(location);
            sourceRect.set(location[0], location[1], location[0] + playFragment.getPlayer().getWidth(), location[1] + playFragment.getPlayer().getHeight());
            PictureInPictureParams params = new PictureInPictureParams.Builder()
                    .setAspectRatio(ratio)
                    .setSourceRectHint(sourceRect)
                    .setActions(actions).build();
            playFragment.getPlayer().postDelayed(() -> {//代码模拟home键时会立即执行,toggleFullPreview中竖屏有切换横屏操作,
                if (!fullWindows) {
                    toggleFullPreview();
                }
            }, 300);
            enterPictureInPictureMode(params);
            playFragment.getController().hideBottom();

            playFragment.getPlayer().postDelayed(() -> {
                // 延时期间页面可能已经销毁（playFragment 的视图被回收，getPlayer() 为 null）
                if (playFragment != null && playFragment.getPlayer() != null
                        && playFragment.getController() != null
                        && !playFragment.getPlayer().isPlaying()) {
                    playFragment.getController().togglePlay();
                }
            }, 400);
        }
    }

    @RequiresApi(api = Build.VERSION_CODES.O)
    private RemoteAction generateRemoteAction(int iconResId, int actionCode, String title, String desc) {
        final PendingIntent intent =
                PendingIntent.getBroadcast(
                        DetailActivity.this,
                        actionCode,
                        new Intent(IntentKey.BROADCAST_ACTION).putExtra("action", actionCode),
                        // targetSdk>=31 时 PendingIntent 必须显式声明可变性, 否则抛 IllegalArgumentException
                        PendingIntent.FLAG_IMMUTABLE);
        final Icon icon = Icon.createWithResource(DetailActivity.this, iconResId);
        return (new RemoteAction(icon, title, desc, intent));
    }

    /**
     * 事件接收广播(画中画/后台播放点击事件)
     * @param isRegister 注册/注销
     */
    private void registerActionReceiver(boolean isRegister) {
        if (isRegister) {
            mRemoteActionReceiver = new BroadcastReceiver() {

                @Override
                public void onReceive(Context context, Intent intent) {
                    if (intent == null || !intent.getAction().equals(IntentKey.BROADCAST_ACTION)
                            || playFragment == null || playFragment.getController() == null) {
                        return;
                    }

                    int currentStatus = intent.getIntExtra("action", 1);
                    if (currentStatus == IntentKey.BROADCAST_ACTION_PREV) {
                        playFragment.playPrevious();
                    } else if (currentStatus == IntentKey.BROADCAST_ACTION_PLAYPAUSE) {
                        playFragment.getController().togglePlay();
                    } else if (currentStatus == IntentKey.BROADCAST_ACTION_NEXT) {
                        playFragment.playNext(false);
                    } else if (currentStatus == IntentKey.BROADCAST_ACTION_CLOSE) {
                        playServerSwitch(false);
                        finish();
                        NotificationUtils.cancelAll();
                    }
                }
            };
            ContextCompat.registerReceiver(this, mRemoteActionReceiver, new IntentFilter(IntentKey.BROADCAST_ACTION), ContextCompat.RECEIVER_NOT_EXPORTED);
        } else {
            if (mRemoteActionReceiver != null) {
                try {
                    unregisterReceiver(mRemoteActionReceiver);
                } catch (Throwable th) {
                    // 已经被系统注销过(如页面销毁过程重复调用)时这里会抛 IllegalArgumentException
                    th.printStackTrace();
                }
                mRemoteActionReceiver = null;
            }
            // 退出画中画时暂停播放(画中画的全屏也会触发,但全屏后会自动播放)。
            // 这里必须全部判空：onDestroy / onResume / 旋转都会走到这条分支，
            // 此时 PlayFragment 的视图可能已经销毁(mVideoView 被 release 并置空)，
            // 或 add 的 fragment 事务还没执行(视图从未创建)，getPlayer() 会返回 null。
            // 之前直接 playFragment.getPlayer().isPlaying() 会在 Activity 销毁过程中抛 NPE，
            // 表现为「退出详情页/播放页偶尔闪退」。
            if (playFragment != null && playFragment.getPlayer() != null
                    && playFragment.getController() != null
                    && playFragment.getPlayer().isPlaying()) {
                playFragment.getController().togglePlay();
            }
        }
    }

    @Override
    public void onPictureInPictureModeChanged(boolean isInPictureInPictureMode) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode);
        registerActionReceiver(Utils.supportsPiPMode() && isInPictureInPictureMode);
    }

    /**
     * 后台播放服务开关,开启时注册操作广播,关闭时注销
     */
    private void playServerSwitch(boolean open) {
        if (open) {
            VodInfo.VodSeries vod = vodInfo.seriesMap.get(vodInfo.playFlag).get(vodInfo.playIndex);
            PlayService.start(playFragment.getPlayer(), vodInfo.name + "&&" + vod.name);
            registerActionReceiver(true);
        } else {
            if (ServiceUtils.isServiceRunning(PlayService.class)) {
                PlayService.stop();
                registerActionReceiver(false);
            }
        }
    }

    public String getCurrentVodUrl() {
        return playFragment == null ? "" : playFragment.getFinalUrl();
    }

    /**
     * 复制当前播放地址。手机端「点标题弹详情窗」和大屏右侧信息栏的复制按钮都走这里。
     * 解析源在播放器拿到真实地址前 getFinalUrl() 是空串，此时给出提示而不是复制空内容。
     */
    public void copyCurrentVodUrl() {
        String url = getCurrentVodUrl();
        if (TextUtils.isEmpty(url)) {
            ToastUtils.showLong("播放地址还没准备好，稍后再试");
            return;
        }
        ClipboardUtils.copyText(url);
        ToastUtils.showLong("已复制");
    }

    public void quickLineChange() {
        List<VodInfo.VodSeriesFlag> flags = seriesFlagAdapter.getData();
        if (flags.size() > 1) {
            int currentIndex = 0;
            for (int i = 0; i < flags.size(); i++) {
                if (flags.get(i).selected) {
                    currentIndex = i;
                }
            }
            currentIndex += 1;
            if (currentIndex >= flags.size()) {
                currentIndex = 0;
            }
            mBinding.mGridViewFlag.smoothScrollToPosition(currentIndex);
            chooseFlag(currentIndex);
            mBinding.mGridView.postDelayed(() -> chooseSeries(vodInfo.playIndex, true), 300);
        }
    }

    public void showParseRoot(boolean show, ParseAdapter adapter) {
        mBinding.rvParse.setAdapter(adapter);
        int defaultIndex = 0;
        for (int i = 0; i < adapter.getData().size(); i++) {
            if (adapter.getData().get(i).isDefault()) {
                defaultIndex = i;
                break;
            }
        }
        if (defaultIndex != 0) {
            mBinding.rvParse.scrollToPosition(defaultIndex);
        }
        mBinding.parseRoot.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    private void toggleScreenShotListen(boolean open) {
        if (open){
            if (screenShotListenManager == null){
                screenShotListenManager = ScreenShotListenManager.newInstance(this);
            }
            screenShotListenManager.setListener(imagePath -> {

                if (playFragment.getPlayer().isInPlaybackState())return;

                new XPopup.Builder(this)
                        .isDarkTheme(Utils.isDarkTheme())
                        .asCenterList("",new String[]{"跳转阿狸","跳转优汐","跳转夸父","关闭"}, null, (position, text) -> {
                            String pkg = "";
                            String cls = "";
                            switch (position){
                                case 0:
                                    pkg = "com.alicloud.databox";
                                    cls = "com.alicloud.databox.launcher.splash.SplashActivity";
                                    break;
                                case 1:
                                    pkg = "com.UCMobile";
                                    cls = "com.uc.browser.InnerUCMobile";
                                    break;
                                case 2:
                                    pkg = "com.quark.browser";
                                    cls = "com.ucpro.MainActivity";
                                    break;
                                case 3:
                                    return;
                            }
                            try {
                                startActivity(new Intent().setComponent(new ComponentName(pkg, cls)));
                            }catch (Exception e){
                                ToastUtils.showShort("未找到应用");
                            }
                        })
                        .show();
            });
            screenShotListenManager.startListen();
        }else {
            if (screenShotListenManager != null) {
                screenShotListenManager.stopListen();
            }
        }
    }
}
