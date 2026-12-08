package com.github.tvbox.osc.ui.fragment;

import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.app.Activity;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.http.SslError;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Message;
import android.os.SystemClock;
import android.text.TextUtils;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.ConsoleMessage;
import android.webkit.CookieManager;
import android.webkit.JsPromptResult;
import android.webkit.JsResult;
import android.webkit.SslErrorHandler;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebResourceError;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.lifecycle.Observer;
import androidx.lifecycle.ViewModelProvider;
import androidx.recyclerview.widget.DiffUtil;

import com.github.tvbox.osc.util.MediaProbe;
import com.github.tvbox.osc.util.PageSniffer;
import com.github.tvbox.osc.util.SniffRule;
import com.github.tvbox.osc.util.SniffRules;
import com.github.tvbox.osc.util.Utils;
import com.blankj.utilcode.util.LogUtils;
import com.blankj.utilcode.util.RegexUtils;
import com.blankj.utilcode.util.ScreenUtils;
import com.blankj.utilcode.util.SpanUtils;
import com.blankj.utilcode.util.ToastUtils;
import com.github.catvod.crawler.Spider;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.base.App;
import com.github.tvbox.osc.base.BaseLazyFragment;
import com.github.tvbox.osc.bean.ParseBean;
import com.github.tvbox.osc.bean.SourceBean;
import com.github.tvbox.osc.bean.Subtitle;
import com.github.tvbox.osc.bean.VodInfo;
import com.github.tvbox.osc.cache.CacheManager;
import com.github.tvbox.osc.event.RefreshEvent;
import com.github.tvbox.osc.player.EXOmPlayer;
import com.github.tvbox.osc.player.IjkMediaPlayer;
import com.github.tvbox.osc.player.MyVideoView;
import com.github.tvbox.osc.player.TrackInfo;
import com.github.tvbox.osc.player.TrackInfoBean;
import com.github.tvbox.osc.player.controller.VodController;
import com.github.tvbox.osc.server.RemoteServer;
import com.github.tvbox.osc.ui.activity.DetailActivity;
import com.github.tvbox.osc.ui.adapter.ParseAdapter;
import com.github.tvbox.osc.ui.adapter.SelectDialogAdapter;
import com.github.tvbox.osc.ui.dialog.CastDialog;
import com.github.tvbox.osc.ui.dialog.PlayingControlDialog;
import com.github.tvbox.osc.ui.dialog.PlayingControlRightDialog;
import com.github.tvbox.osc.ui.dialog.SearchSubtitleDialog;
import com.github.tvbox.osc.ui.dialog.SelectDialog;
import com.github.tvbox.osc.ui.dialog.SubtitleDialog;
import com.github.tvbox.osc.util.AdBlocker;
import com.github.tvbox.osc.util.parser.SuperParse;
import com.github.tvbox.osc.util.DefaultConfig;
import com.github.tvbox.osc.util.ExternalPlayerHelper;
import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.LOG;
import com.github.tvbox.osc.util.MD5;
import com.github.tvbox.osc.util.PlayerHelper;
import com.github.tvbox.osc.util.VideoParseRuler;
import com.github.tvbox.osc.util.thunder.Jianpian;
import com.github.tvbox.osc.util.thunder.Thunder;
import com.github.tvbox.osc.viewmodel.SourceViewModel;
import com.google.android.exoplayer2.Player;
import com.google.android.exoplayer2.text.Cue;
import com.gyf.immersionbar.BarHide;
import com.gyf.immersionbar.ImmersionBar;
import com.lxj.xpopup.XPopup;
import com.lxj.xpopup.core.BasePopupView;
import com.lxj.xpopup.enums.PopupPosition;
import com.lzy.okgo.OkGo;
import com.lzy.okgo.callback.AbsCallback;
import com.lzy.okgo.model.HttpHeaders;
import com.lzy.okgo.model.Response;
import com.obsez.android.lib.filechooser.ChooserDialog;
import com.orhanobut.hawk.Hawk;

import org.apache.commons.lang3.StringUtils;
import org.greenrobot.eventbus.EventBus;
import org.greenrobot.eventbus.Subscribe;
import org.greenrobot.eventbus.ThreadMode;
import org.jetbrains.annotations.NotNull;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import me.jessyan.autosize.AutoSize;
import tv.danmaku.ijk.media.player.IMediaPlayer;
import tv.danmaku.ijk.media.player.IjkTimedText;
import xyz.doikki.videoplayer.player.PlayerError;
import xyz.doikki.videoplayer.player.AbstractPlayer;
import xyz.doikki.videoplayer.player.ProgressManager;

public class PlayFragment extends BaseLazyFragment {
    private MyVideoView mVideoView;
    private TextView mPlayLoadTip;
    private ImageView mPlayLoadErr;
    private View mPlayLoading;
    private VodController mController;
    private SourceViewModel sourceViewModel;
    private Handler mHandler;

    private final long videoDuration = -1;
    /**
     * 记录当前播放url
     */
    private String mCurrentUrl;
    /**
     * 当前播放地址对应的请求头，外部播放器要用
     */
    private HashMap<String, String> mCurrentHeaders;
    /**
     * 最后一次播放失败的详情（播放器 + 错误码 + 地址），点提示可再次查看
     */
    private String lastPlayErrorDetail = "";
    /**
     * 失败弹窗是否已经在显示，避免连续的错误回调叠出多个弹窗
     */
    private boolean playErrorDialogShowing = false;
    private boolean mFullWindows;
    /**
     * 非全屏下的设置弹窗
     */
    private BasePopupView mPlayingControlDialog;
    /**
     * 全屏下的设置弹窗
     */
    private BasePopupView mPlayingControlRightDialog;
    @Override
    protected int getLayoutResID() {
        return R.layout.activity_play;
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void refresh(RefreshEvent event) {
        if (event.type == RefreshEvent.TYPE_SUBTITLE_SIZE_CHANGE) {
            mController.mSubtitleView.setTextSize((int) event.obj);
        } else if (event.type == RefreshEvent.TYPE_BATTERY_CHANGE && mController.mMyBatteryView!=null){
            mController.mMyBatteryView.updateBattery((int) event.obj);
        }
    }

    @Override
    protected void init() {
        initView();
        initViewModel();
        initData();
    }

    public long getSavedProgress(String url) {
        int st = 0;
        try {
            st = mVodPlayerCfg.getInt("st");
        } catch (JSONException e) {
            e.printStackTrace();
        }
        long skip = st * 1000L;
        Object theCache=CacheManager.getCache(MD5.string2MD5(url));
        if (theCache == null) {
            return skip;
        }
        long rec = 0;
        if (theCache instanceof Long) {
            rec = (Long) theCache;
        } else if (theCache instanceof String) {
            try {
                rec = Long.parseLong((String) theCache);
            } catch (NumberFormatException e) {
                System.out.println("String value is not a valid long.");
            }
        } else {
            System.out.println("Value cannot be converted to long.");
        }
        return Math.max(rec, skip);
    }

    private void initView() {
        EventBus.getDefault().register(this);
        mHandler = new Handler(new Handler.Callback() {
            @Override
            public boolean handleMessage(@NonNull Message msg) {
                switch (msg.what) {
                    case 100:
                        stopParse();
                        errorWithRetry("嗅探错误", false);
                        break;
                    case MSG_SNIFF_TIMEOUT:
                        sniffTimeoutTask.run();
                        break;
                    case MSG_SNIFF_COLLECT:
                        runSniffScript(SNIFF_COLLECT_JS, true);
                        break;
                    case MSG_SUPERPARSE_WEB:
                        // json 解析器到这个点还没出结果就报错，不再打开 web 解析器聚合页。
                        // 那个聚合页里全是各家的解析站页面（多数满屏广告），
                        // 打开了还得用户自己去点播放按钮，点了也未必对 —— 不如直接说清楚。
                        if (isAdded() && !playErrorDialogShowing) {
                            showPlaybackErrorDialog("所有解析接口都没有解析出可播地址。\n"
                                    + "常见原因：解析接口失效、站点换了取流方式，或者这个站的播放页需要特定解析器。");
                        }
                        break;
                    case MSG_SNIFF_GIVEUP:
                        sniffGiveUpTask.run();
                        break;
                }
                return false;
            }
        });
        mVideoView = findViewById(R.id.mVideoView);
        mPlayLoadTip = findViewById(R.id.play_load_tip);
        // 提示文字本身也能点开详情弹窗，避免弹窗被误关后再也看不到错误原因
        mPlayLoadTip.setOnClickListener(v -> {
            if (!TextUtils.isEmpty(lastPlayErrorDetail)) showPlaybackErrorDialog(lastPlayErrorDetail);
        });
        mPlayLoading = findViewById(R.id.play_loading);
        mPlayLoadErr = findViewById(R.id.play_load_error);
        mController = new VodController(requireContext());
        mController.showParse(false);
        mController.setCanChangePosition(true);
        mController.setEnableInNormal(true);
        mController.setGestureEnabled(true);
        ProgressManager progressManager = new ProgressManager() {
            @Override
            public void saveProgress(String url, long progress) {
                CacheManager.save(MD5.string2MD5(url), progress);
            }

            @Override
            public long getSavedProgress(String url) {
                return PlayFragment.this.getSavedProgress(url);
            }
        };
        mVideoView.setProgressManager(progressManager);
        mController.setListener(new VodController.VodControlListener() {
            final DetailActivity activity = (DetailActivity) mActivity;
            @Override
            public void chooseSeries() {
                //activity中已处理
                activity.showAllSeriesDialog();
            }

            @Override
            public void playNext(boolean rmProgress) {
                String preProgressKey = progressKey;
                PlayFragment.this.playNext(rmProgress);
                if (rmProgress && preProgressKey != null)
                    CacheManager.delete(MD5.string2MD5(preProgressKey), 0);
            }

            @Override
            public void playPre() {
                PlayFragment.this.playPrevious();
            }

            @Override
            public void changeParse(ParseBean pb) {
                autoRetryCount = 0;
                doParse(pb);
            }

            @Override
            public void updatePlayerCfg() {
                mVodInfo.playerCfg = mVodPlayerCfg.toString();
                EventBus.getDefault().post(new RefreshEvent(RefreshEvent.TYPE_REFRESH, mVodPlayerCfg));
            }

            @Override
            public void replay(boolean replay) {
                autoRetryCount = 0;
                // 用户主动重播：清掉「同一集短时间去重」的记录，否则点重播可能被合并掉
                lastPlayUrl = null;
                play(replay);
            }

            @Override
            public void errReplay() {
                // Exo 认不出容器时先换 IJK（FFmpeg 内核）再放一次：AVI/RMVB/WMV/MPEG-PS
                // 这类容器 Exo 根本没有解析器，原样重试几次也是同一个结果。
                if (autoFallbackToIjk()) return;
                // 其余情况先自动重试一次（只重试，不换播放器、绝不自动拉起外部播放器）
                if (autoRetry()) return;
                if (!isAdded()) return;
                final String detail = buildPlaybackErrorDetail();
                lastPlayErrorDetail = detail;
                LOG.i("play error: " + detail.replace("\n", " | "));
                requireActivity().runOnUiThread(() -> {
                    setTip("播放失败，点此查看详情", false, true);
                    probeThenShowPlaybackError(detail);
                });
            }

            @Override
            public void selectSubtitle() {
                try {
                    selectMySubtitle();
                } catch (Exception e) {
                    e.printStackTrace();
                }
            }

            @Override
            public void selectAudioTrack() {
                selectMyAudioTrack();
            }

            @Override
            public void prepared() {
                initSubtitleView();
            }

            @Override
            public void toggleFullScreen() {
                activity.toggleFullPreview();
            }

            @Override
            public void exit() {
                activity.onBackPressed();
            }

            @Override
            public void onHideBottom() {
                if (mFullWindows){
                    ImmersionBar.with(activity)
                            .hideBar(BarHide.FLAG_HIDE_BAR)
                            .init();
                }
            }

            @Override
            public void showSetting() {
                if (mFullWindows){
                    mPlayingControlRightDialog = new XPopup.Builder(activity)
                            .isViewMode(true)//改为view模式无法自动响应返回键操作,onBackPress时手动dismiss
                            .hasNavigationBar(false)
                            .popupHeight(ScreenUtils.getScreenHeight())
                            .popupPosition(PopupPosition.Right)
                            .asCustom(new PlayingControlRightDialog(activity,mController,mVideoView));
                    mPlayingControlRightDialog.show();
                }else {
                    mPlayingControlDialog = new XPopup.Builder(activity)
                            .isViewMode(true)
                            .hasNavigationBar(false)
                            .asCustom(new PlayingControlDialog(activity,mController,mVideoView));
                    mPlayingControlDialog.show();
                }
            }

            @Override
            public void pip() {
                activity.enterPip();
            }

            @Override
            public void cast() {
                openCast();
            }

            @Override
            public void showParseRoot(boolean show, ParseAdapter adapter) {
                DetailActivity activity = (DetailActivity)mActivity;
                activity.showParseRoot(show,adapter);
            }
        });
        mVideoView.setVideoController(mController);
    }

    public boolean hideAllDialogSuccess(){
        if (mPlayingControlRightDialog!=null && mPlayingControlRightDialog.isShow()){
            mPlayingControlRightDialog.dismiss();
            return true;
        }
        if (mPlayingControlDialog!=null && mPlayingControlDialog.isShow()){
            mPlayingControlDialog.dismiss();
            return true;
        }
        return false;
    }

    /**
     * activity返回/点击播放器切换全屏操作等
     */
    public void changedLandscape(boolean fullWindows) {
        mFullWindows = fullWindows;
        if (fullWindows){
            int[] size = mVideoView.getVideoSize();
            int width = size[0];
            int height = size[1];
            if (width>height){//根据视频尺寸判断是否横屏,小视频则只在activity改了预览尺寸(全屏预览)
                //横屏(传感器)
                mActivity.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
            }

            ImmersionBar.with(mActivity)
                    .hideBar(BarHide.FLAG_HIDE_BAR)
                    .navigationBarColor(R.color.black)//即使隐藏部分时候还是会显示
                    .fitsSystemWindows(false)
                    .init();
        }else {//非全屏统一设置竖屏,activity处理为小的预览尺寸
            // 平板(小米/红米Pad等MIUI系统)横屏下请求竖屏会触发系统"竖屏内容兼容显示"
            // (居中小窗+两侧黑边),且返回首页后该兼容状态不会自动恢复,只能重启应用。
            // 平板改为 UNSPECIFIED 交由系统/传感器决定方向; 手机保持原有竖屏预览行为。
            // 注意: 用 Android 标准 smallestScreenWidthDp>=600 判定平板(blankj 的 ScreenUtils 无 isTablet())
            boolean isTablet = mActivity.getResources().getConfiguration().smallestScreenWidthDp >= 600;
            if (isTablet) {
                mActivity.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
            } else {
                mActivity.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT);
            }

            ImmersionBar.with(mActivity)
                    .hideBar(BarHide.FLAG_SHOW_BAR)
                    .navigationBarColor(R.color.white)
                    .fitsSystemWindows(true)
                    .init();
        }

        mController.changedLandscape(fullWindows);
        mController.setFullScreenState(fullWindows);
    }

    //设置字幕
    void setSubtitle(String path) {
        if (path != null && path.length() > 0) {
            // 设置字幕
            mController.mSubtitleView.setVisibility(View.GONE);
            mController.mSubtitleView.setSubtitlePath(path);
            mController.mSubtitleView.setVisibility(View.VISIBLE);
        }
    }

    void selectMySubtitle() throws Exception {
        SubtitleDialog subtitleDialog = new SubtitleDialog(getActivity());
        subtitleDialog.setSubtitleViewListener(new SubtitleDialog.SubtitleViewListener() {
            @Override
            public void setTextSize(int size) {
                mController.mSubtitleView.setTextSize(size);
            }

            @Override
            public void setSubtitleDelay(int milliseconds) {
                mController.mSubtitleView.setSubtitleDelay(milliseconds);
            }

            @Override
            public void selectInternalSubtitle() {
                selectMyInternalSubtitle();
            }

            @Override
            public void setTextStyle(int style) {
                setSubtitleViewTextStyle(style);
            }

            @Override
            public void subtitleOpen(boolean b) {
                mController.openSubtitle(b);
            }
        });
        subtitleDialog.setSearchSubtitleListener(new SubtitleDialog.SearchSubtitleListener() {
            @Override
            public void openSearchSubtitleDialog() {
                SearchSubtitleDialog searchSubtitleDialog = new SearchSubtitleDialog(getActivity());
                searchSubtitleDialog.setSubtitleLoader(new SearchSubtitleDialog.SubtitleLoader() {
                    @Override
                    public void loadSubtitle(Subtitle subtitle) {
                        if (!isAdded()) return;
                        requireActivity().runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                String zimuUrl = subtitle.getUrl();
                                LOG.i("Remote Subtitle Url: " + zimuUrl);
                                setSubtitle(zimuUrl);//设置字幕
                                searchSubtitleDialog.dismiss();
                            }
                        });
                    }
                });
                if (mVodInfo.playFlag.contains("Ali") || mVodInfo.playFlag.contains("parse")) {
                    searchSubtitleDialog.setSearchWord(mVodInfo.playNote);
                } else {
                    searchSubtitleDialog.setSearchWord(mVodInfo.name);
                }
                searchSubtitleDialog.show();
            }
        });
        subtitleDialog.setLocalFileChooserListener(new SubtitleDialog.LocalFileChooserListener() {
            @Override
            public void openLocalFileChooserDialog() {
                new ChooserDialog(getActivity(),R.style.FileChooser)
                        .withFilter(false, false, "srt", "ass", "scc", "stl", "ttml")
                        .withStartFile("/storage/emulated/0/Download")
                        .withChosenListener(new ChooserDialog.Result() {
                            @Override
                            public void onChoosePath(String path, File pathFile) {
                                LOG.i("Local Subtitle Path: " + path);
                                setSubtitle(path);//设置字幕
                            }
                        })
                        .build()
                        .show();
            }
        });
        subtitleDialog.show();
    }

    @SuppressLint("UseCompatLoadingForColorStateLists")
    void setSubtitleViewTextStyle(int style) {
        if (style == 0) {
            mController.mSubtitleView.setTextColor(getContext().getResources().getColorStateList(R.color.color_FFFFFF));
        } else if (style == 1) {
            mController.mSubtitleView.setTextColor(getContext().getResources().getColorStateList(R.color.color_FFB6C1));
        }
    }

    void selectMyAudioTrack() {
        AbstractPlayer mediaPlayer = mVideoView.getMediaPlayer();

        TrackInfo trackInfo = null;
        if (mediaPlayer instanceof IjkMediaPlayer) {
            trackInfo = ((IjkMediaPlayer) mediaPlayer).getTrackInfo();
        }
        if (mediaPlayer instanceof EXOmPlayer) {
            trackInfo = ((EXOmPlayer) mediaPlayer).getTrackInfo();
        }

        if (trackInfo == null) {
            Toast.makeText(mContext, "没有音轨", Toast.LENGTH_SHORT).show();
            return;
        }
        List<TrackInfoBean> bean = trackInfo.getAudio();
        if (bean.size() < 1) return;
        SelectDialog<TrackInfoBean> dialog = new SelectDialog<>(getActivity());
        dialog.setTip("切换音轨");
        dialog.setAdapter(new SelectDialogAdapter.SelectDialogInterface<TrackInfoBean>() {
            @Override
            public void click(TrackInfoBean value, int pos) {
                try {
                    for (TrackInfoBean audio : bean) {
                        audio.selected = audio.trackId == value.trackId;
                    }
                    mediaPlayer.pause();
                    long progress = mediaPlayer.getCurrentPosition();//保存当前进度，ijk 切换轨道 会有快进几秒
                    if (mediaPlayer instanceof IjkMediaPlayer) {
                        ((IjkMediaPlayer) mediaPlayer).setTrack(value.trackId);
                    }
                    if (mediaPlayer instanceof EXOmPlayer) {
                        ((EXOmPlayer) mediaPlayer).selectExoTrack(value);
                    }
                    new Handler().postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            mediaPlayer.seekTo(progress);
                            mediaPlayer.start();
                        }
                    }, 800);
                    dialog.dismiss();
                } catch (Exception e) {
                    LOG.e("切换音轨出错");
                }
            }

            @Override
            public String getDisplay(TrackInfoBean val) {
                String name = val.name.replace("AUDIO,", "");
                name = name.replace("N/A,", "");
                name = name.replace(" ", "");
                return name + (TextUtils.isEmpty(val.language) ? "" : " " + val.language);
            }
        }, new DiffUtil.ItemCallback<TrackInfoBean>() {
            @Override
            public boolean areItemsTheSame(@NonNull @NotNull TrackInfoBean oldItem, @NonNull @NotNull TrackInfoBean newItem) {
                return oldItem.trackId == newItem.trackId;
            }

            @Override
            public boolean areContentsTheSame(@NonNull @NotNull TrackInfoBean oldItem, @NonNull @NotNull TrackInfoBean newItem) {
                return oldItem.trackId == newItem.trackId;
            }
        }, bean, trackInfo.getAudioSelected(false));
        dialog.show();
    }

    void selectMyInternalSubtitle() {
        AbstractPlayer mediaPlayer = mVideoView.getMediaPlayer();
        TrackInfo trackInfo = null;
        if (mediaPlayer instanceof EXOmPlayer) {
            trackInfo = ((EXOmPlayer)mediaPlayer).getTrackInfo();
        }
        if (mediaPlayer instanceof IjkMediaPlayer) {
            trackInfo = ((IjkMediaPlayer)mediaPlayer).getTrackInfo();
        }

        if (trackInfo == null) {
            Toast.makeText(mContext, "没有内置字幕", Toast.LENGTH_SHORT).show();
            return;
        }
        List<TrackInfoBean> bean = trackInfo.getSubtitle();
        if (bean.size() < 1) return;
        SelectDialog<TrackInfoBean> dialog = new SelectDialog<>(mActivity);
        dialog.setTip("切换内置字幕");
        dialog.setAdapter(new SelectDialogAdapter.SelectDialogInterface<TrackInfoBean>() {
            @Override
            public void click(TrackInfoBean value, int pos) {
                mController.mSubtitleView.setVisibility(View.VISIBLE);
                try {
                    for (TrackInfoBean subtitle : bean) {
                        subtitle.selected =subtitle.trackGroupId == value.trackGroupId && subtitle.trackId == value.trackId;
                    }
                    mediaPlayer.pause();
                    long progress = mediaPlayer.getCurrentPosition();//保存当前进度，ijk 切换轨道 会有快进几秒
                    mController.mSubtitleView.destroy();
                    mController.mSubtitleView.clearSubtitleCache();
                    mController.mSubtitleView.isInternal = true;

                    if (mediaPlayer instanceof IjkMediaPlayer) {
                        ((IjkMediaPlayer)mediaPlayer).setTrack(value.trackId);
                        new Handler().postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                mediaPlayer.seekTo(progress);
                                mediaPlayer.start();
                            }
                        }, 800);
                    }
                    if (mediaPlayer instanceof EXOmPlayer) {
                        ((EXOmPlayer)mediaPlayer).selectExoTrack(value);
                        new Handler().postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                mediaPlayer.seekTo(progress);
                                mediaPlayer.start();
                                mController.startProgress();
                            }
                        }, 800);
                    }
                    dialog.dismiss();
                } catch (Exception e) {
                    LOG.e("切换内置字幕出错");
                }
            }

            @Override
            public String getDisplay(TrackInfoBean val) {
                return val.name + (TextUtils.isEmpty(val.language)? "": " " + val.language);
            }
        }, new DiffUtil.ItemCallback<TrackInfoBean>() {
            @Override
            public boolean areItemsTheSame(@NonNull @NotNull TrackInfoBean oldItem, @NonNull @NotNull TrackInfoBean newItem) {
                return oldItem.trackId == newItem.trackId;
            }

            @Override
            public boolean areContentsTheSame(@NonNull @NotNull TrackInfoBean oldItem, @NonNull @NotNull TrackInfoBean newItem) {
                return oldItem.trackId == newItem.trackId;
            }
        }, bean, trackInfo.getSubtitleSelected(false));
        dialog.show();
    }

    void setTip(String msg, boolean loading, boolean err) {
        if (!isAdded()) return;
        //影魔
        requireActivity().runOnUiThread(() -> {
            mPlayLoadTip.setText(msg);
            mPlayLoadTip.setVisibility(View.VISIBLE);
            mPlayLoading.setVisibility(loading ? View.VISIBLE : View.GONE);
            mPlayLoadErr.setVisibility(err ? View.VISIBLE : View.GONE);
        });
    }

    /**
     * 把播放器报的错误拼成一份能看懂的详情：播放器 + 错误码/原因 + 当前地址。
     */
    private String buildPlaybackErrorDetail() {
        StringBuilder sb = new StringBuilder();
        int playerType = 1;
        try {
            playerType = mVodPlayerCfg.getInt("pl");
        } catch (Throwable ignored) {
        }
        sb.append("播放器：").append(PlayerHelper.getPlayerName(playerType));
        String err = PlayerError.get();
        if (TextUtils.isEmpty(err))
            err = "播放器没有返回具体错误，多见于地址失效、缺少 Referer/UA，或协议不被支持";
        sb.append("\n错误：").append(err);
        if (PlayerError.getCode() == 3002) {
            // 3002 最容易被误读成「源挂了」：其实要么是 Exo 没有这种容器的解析器，
            // 要么是这个地址根本没返回视频（网页/JSON 错误页、链接过期、需要 Referer/UA）
            sb.append("\n说明：Exo 没有这个文件的容器解析器（AVI、RMVB、WMV、MPEG-PS 等），")
                    .append("或者这个地址返回的其实是网页/错误页（缺 Referer/UA、链接过期）。")
                    .append("已自动试过 IJK；仍失败可点「换个内置播放器」或「用外部播放器打开」。");
        }
        if (!TextUtils.isEmpty(mCurrentUrl)) {
            // 不截断：这个地址用户要拿去别处排查/贴给别人，截一半等于没用
            sb.append("\n地址：").append(mCurrentUrl);
        }
        if (mCurrentUrl != null && mCurrentUrl.startsWith("proxy://"))
            sb.append("\n提示：这是 App 内部代理地址，外部播放器打不开");
        return sb.toString();
    }

    /**
     * 容器/内核类失败时，先抓一眼地址返回的内容再弹窗。
     *
     * <p>Exo 的 3002、IJK 的 -10000 都只说「内核没认出这份数据」，分不清是容器没有解析器，
     * 还是地址返回的其实是网页/JSON。探测只取前 512 字节，结果直接写进弹窗，
     * 这样「为什么播不了」当场就有答案，不用再猜。</p>
     */
    private void probeThenShowPlaybackError(final String detail) {
        final String url = mCurrentUrl;
        final int code = PlayerError.getCode();
        if (addressProbing || !MediaProbe.canProbe(url) || !needsAddressProbe(code)) {
            showPlaybackErrorDialog(detail);
            return;
        }
        addressProbing = true;
        final HashMap<String, String> headers = mCurrentHeaders;
        setTip("正在检查这个地址返回了什么…", true, true);
        new Thread(() -> {
            final MediaProbe.Result probe = MediaProbe.probe(url, headers);
            if (!isAdded()) return;
            requireActivity().runOnUiThread(() -> {
                addressProbing = false;
                final String full = detail + "\n" + probe.text;
                // 地址返回的是网页：Exo 报 3002、IJK 报 -10000 都是必然的，
                // 换内核永远不会有用，直接开网页嗅探去页面里取真实直链
                // 探测到返回的是网页：不再自动把用户拉去看网页（多数是广告页，点了也播不了），
                // 先把「错误 + 探测结论 + 完整地址」弹出来，想试嗅探由用户在弹窗里自己点
                webUrl = url;
                playErrorCanSniff = probe.webPage;
                setTip("播放失败，点此查看详情", false, true);
                showPlaybackErrorDialog(full);
            });
        }, "play-address-probe").start();
    }

    /**
     * 用 WebView 打开这个网页，嗅探它真正发出的视频请求。
     *
     * <p>爬虫把「网页播放页」当成播放地址返回时，探测结果一定是 text/html。两个内核拿到的
     * 都是一份 HTML，所以 Exo 3002、IJK -10000 都只是同一件事的两种说法。OK影视 能播，
     * 是因为它遇到这种地址会开 WebView 嗅探，从页面里抓出 m3u8/mp4 直链。这里补上同一条路。</p>
     *
     * <p>页面自带 Referer/UA/Cookie 时沿用它们（{@code checkIsVideo} 会把嗅探到的请求头一起
     * 交给播放器），很多视频托管站缺 Referer 就回 403。</p>
     *
     * @param pendingDetail 嗅探前的失败详情，嗅探也没成功时拼进弹窗
     * @return false 表示这个地址已经嗅探过（或不可嗅探），调用方继续走原来的失败提示
     */
    private boolean startWebSniff(String url, String pendingDetail) {
        if (TextUtils.isEmpty(url) || !MediaProbe.canProbe(url)) return false;
        if (url.equals(sniffedUrl)) return false;
        sniffedUrl = url;
        sniffPendingDetail = pendingDetail == null ? "" : pendingDetail;
        // 诊断清零：嗅探失败时要能说清「页面到底加载成什么样、拦到了什么」
        sniffActive = true;
        sniffPageLoaded = false;
        sniffPageError = "";
        sniffInterceptCount = 0;
        sniffAdCount = 0;
        sniffFilterCount = 0;
        sniffSuspects.clear();
        // 嗅探要真的加载页面（HTML+JS）。播放器那套 UA（okhttp/x）会被网页直接回绝、
        // 只给一个空壳，所以只要不是浏览器 UA 就换成桌面 Chrome（源站自己给了 webview 专用 UA 时保留）
        if (TextUtils.isEmpty(webUserAgent)
                || !webUserAgent.toLowerCase(java.util.Locale.ROOT).contains("mozilla")) {
            webUserAgent = com.github.tvbox.osc.util.parser.Utils.UaWinChrome;
        }
        // spider 常在 header 里塞播放器 UA，WebView 会拿它覆盖 settings 里的 UA，
        // 等于白换。这里复制一份去掉 UA 给 WebView 用，原 headers 不动（播放还要用）
        if (webHeaderMap != null && !webHeaderMap.isEmpty()) {
            HashMap<String, String> sniffHeaders = new HashMap<>(webHeaderMap);
            Iterator<String> it = sniffHeaders.keySet().iterator();
            while (it.hasNext()) {
                String k = it.next();
                if (k != null && k.equalsIgnoreCase("User-Agent")) it.remove();
            }
            webHeaderMap = sniffHeaders;
        }
        webUrl = url;
        // 规则状态按页面算：新页面重新查一次规则，上一页没跑完的脚本/点击作废
        sniffRule = null;
        sniffPageGen = 0;
        sniffRuleScriptDone = false;
        initParseLoadFound();
        mHandler.removeMessages(MSG_SNIFF_TIMEOUT);
        mHandler.postDelayed(sniffTimeoutTask, SNIFF_TIMEOUT_MS);
        setTip("这个地址返回的是网页，正在用网页嗅探找真实视频地址…", true, false);
        loadWebView(url);
        // 关键：WebView 平时是 1x1 的隐形窗口，很多播放器检测不到可视区域就不初始化，
        // 播放按钮也点不动。嗅探时展开成可见全屏，用户能自己点（OK影视 这类源也要手动点）
        showSniffWindow();
        LOG.i("地址是网页，改用网页嗅探: " + url);
        return true;
    }

    /**
     * 20 秒还没抓到：不急着判失败。
     *
     * <p>这类页面本来就要人点一下播放（OK影视 播同一个源也要手动点），所以先把提示改成
     * 「请点一下播放按钮」，页面保持可操作，再给 90 秒；用户点下去就能被抓到。</p>
     */
    private final Runnable sniffTimeoutTask = new Runnable() {
        @Override
        public void run() {
            if (!isAdded() || !sniffActive) return;
            setTip("还没抓到播放地址：请点一下播放窗口里的播放按钮（按返回键退出）", false, true);
            if (sniffHintView != null) {
                sniffHintView.setText("请点一下播放窗口里的播放按钮，抓到地址会自动开始播放 · 按返回键退出");
            }
            mHandler.removeMessages(MSG_SNIFF_GIVEUP);
            mHandler.sendEmptyMessageDelayed(MSG_SNIFF_GIVEUP, SNIFF_GIVEUP_MS);
        }
    };

    /** 真的放弃：收起页面，把诊断写进失败弹窗 */
    private final Runnable sniffGiveUpTask = new Runnable() {
        @Override
        public void run() {
            if (!isAdded() || !sniffActive) return;
            sniffActive = false;
            hideSniffWindow();
            stopLoadWebView(false);
            setTip("播放失败，点此查看详情", false, true);
            String extra = "\n说明：这个地址返回的是网页，已经打开页面并等待点击播放，仍没抓到可播的直链。"
                    + "\n常见原因：需要登录/过验证（滑块、Cloudflare），或视频走的是加密播放器；"
                    + "\n可先用「用外部播放器打开」验证地址本身，或换一个源。";
            String diag = "\n" + sniffDiagText();
            showPlaybackErrorDialog((sniffPendingDetail.isEmpty() ? "" : sniffPendingDetail + "\n")
                    + extra.trim() + diag);
        }
    };

    /** 把嗅探用的 WebView 展开成可见全屏，让用户能自己点播放按钮 */
    private void showSniffWindow() {
        if (!isAdded()) return;
        requireActivity().runOnUiThread(() -> {
            if (mSysWebView == null) return;
            ViewGroup.LayoutParams lp = mSysWebView.getLayoutParams();
            lp.width = ViewGroup.LayoutParams.MATCH_PARENT;
            lp.height = ViewGroup.LayoutParams.MATCH_PARENT;
            mSysWebView.setLayoutParams(lp);
            mSysWebView.setBackgroundColor(0xFF000000);
            mSysWebView.setFocusable(true);
            mSysWebView.setFocusableInTouchMode(true);
            mSysWebView.requestFocus();
            sniffWindowShown = true;
            showSniffHint("正在网页嗅探：请点一下播放窗口里的播放按钮");
        });
    }

    /** 收起嗅探页面，恢复成 1x1 的隐形窗口 */
    private void hideSniffWindow() {
        if (!isAdded()) return;
        requireActivity().runOnUiThread(() -> {
            sniffWindowShown = false;
            if (sniffHintView != null) sniffHintView.setVisibility(View.GONE);
            if (mSysWebView == null) return;
            ViewGroup.LayoutParams lp = mSysWebView.getLayoutParams();
            lp.width = 1;
            lp.height = 1;
            mSysWebView.setLayoutParams(lp);
            mSysWebView.setFocusable(false);
            mSysWebView.setFocusableInTouchMode(false);
        });
    }

    /** 顶部提示条：WebView 展开后会盖住播放器自带的提示，得单独给一句话 */
    private void showSniffHint(String text) {
        try {
            float density = getResources().getDisplayMetrics().density;
            if (sniffHintView == null) {
                TextView tv = new TextView(mContext);
                tv.setTextColor(0xFFFFFFFF);
                tv.setTextSize(14);
                tv.setGravity(android.view.Gravity.CENTER);
                tv.setBackgroundColor(0xCC000000);
                int p = (int) (12 * density);
                tv.setPadding(p, (int) (8 * density), p, (int) (8 * density));
                android.widget.FrameLayout.LayoutParams flp =
                        new android.widget.FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT);
                flp.gravity = android.view.Gravity.TOP;
                flp.topMargin = (int) (48 * density);
                requireActivity().addContentView(tv, flp);
                sniffHintView = tv;
            }
            sniffHintView.setText(text);
            sniffHintView.setVisibility(View.VISIBLE);
            sniffHintView.bringToFront();
        } catch (Throwable th) {
            th.printStackTrace();
        }
    }

    /** 当前页面命中的订阅规则；null 表示这个站没有规则，嗅探时不做任何自动操作 */
    private SniffRule sniffRule;
    /** 页面代号：每次 onPageFinished 递增，用来废弃上一页还没跑完的规则脚本/点击 */
    private int sniffPageGen = 0;
    /** 规则里的 script 只在当前页面跑一次 */
    private boolean sniffRuleScriptDone = false;
    /** 规则点击：元素还没出现时重试的次数与间隔（与 Fongmi 的 WebViewClicker 一致） */
    private static final int SNIFF_CLICK_ATTEMPTS = 20;
    private static final long SNIFF_CLICK_RETRY_MS = 250L;
    private static final long SNIFF_CLICK_UP_MS = 50L;

    /** 这个页面的 host 命中了哪条订阅规则 */
    private SniffRule sniffRuleFor(String url) {
        try {
            if (TextUtils.isEmpty(url)) return null;
            String host = android.net.Uri.parse(url).getHost();
            return SniffRules.forHost(host);
        } catch (Throwable th) {
            return null;
        }
    }

    /** 在嗅探页面上跑一段脚本；collect=true 时把读到的媒体地址交给播放器 */
    private void runSniffScript(String script, Boolean collect) {
        if (!sniffActive || mSysWebView == null || !isAdded()) return;
        try {
            mSysWebView.evaluateJavascript(script, value -> {
                if (collect == null || !collect || !sniffActive) return;
                if (TextUtils.isEmpty(value) || "null".equals(value) || "[]".equals(value)) return;
                try {
                    org.json.JSONArray arr = new org.json.JSONArray(value);
                    for (int i = 0; i < arr.length(); i++) {
                        String u = arr.optString(i, "");
                        if (!MediaProbe.canProbe(u) || !looksLikeMediaUrl(u)) continue;
                        LOG.i("网页嗅探从页面取到地址: " + u);
                        sniffActive = false;
                        mHandler.removeMessages(MSG_SNIFF_TIMEOUT);
                        mHandler.removeMessages(MSG_SNIFF_COLLECT);
                        mHandler.removeMessages(MSG_SNIFF_GIVEUP);
                        hideSniffWindow();
                        stopLoadWebView(false);
                        playUrl(u, webHeaderMap);
                        return;
                    }
                } catch (Throwable th) {
                    th.printStackTrace();
                }
            });
        } catch (Throwable th) {
            th.printStackTrace();
        }
    }

    /** 页面里取到的地址是不是媒体文件（blob:/data: 已在脚本里过滤） */
    private static boolean looksLikeMediaUrl(String url) {
        String lower = url.toLowerCase(java.util.Locale.ROOT);
        return lower.contains(".m3u8") || lower.contains(".mp4") || lower.contains(".flv")
                || lower.contains(".mpd") || lower.contains(".mkv") || lower.contains(".m4v")
                || lower.contains(".mov") || lower.contains(".webm");
    }

    /** 嗅探失败时给一句能定位问题的话：页面加载失败？一个请求都没拦到？只看到分片？ */
    private String sniffDiagText() {
        StringBuilder sb = new StringBuilder("嗅探诊断：");
        if (!TextUtils.isEmpty(sniffPageError)) {
            sb.append(sniffPageError);
        } else if (sniffPageLoaded) {
            sb.append("页面已加载完成");
        } else {
            sb.append("页面一直没加载完（网络/证书被卡住，或站点要求登录）");
        }
        sb.append(" · 拦到 ").append(sniffInterceptCount).append(" 个请求");
        if (sniffAdCount > 0) sb.append("（广告 ").append(sniffAdCount).append("）");
        if (sniffFilterCount > 0) sb.append("（被规则过滤 ").append(sniffFilterCount).append("）");
        if (sniffSuspects.isEmpty()) {
            sb.append(" · 其中没有媒体请求（页面可能没触发播放）");
        } else {
            sb.append(" · 看到媒体分片但没有清单：");
            for (String u : sniffSuspects) sb.append("\n  ").append(u);
        }
        return sb.toString();
    }

    /** 记录「像媒体但不可直接播」的地址（.ts/.m4s 分片），最多留 3 条 */
    private void noteSniffSuspect(String url) {
        if (sniffSuspects.size() >= 3 || TextUtils.isEmpty(url)) return;
        String lower = url.toLowerCase(java.util.Locale.ROOT);
        boolean media = lower.contains(".ts") || lower.contains(".m4s") || lower.contains(".mpd")
                || lower.contains("mime=video") || lower.contains("type=video");
        if (!media) return;
        String show = url.length() > 90 ? url.substring(0, 90) + "…" : url;
        sniffSuspects.add(show);
    }

    /** 粗判：地址以网页后缀结尾，基本不可能是媒体文件，不必先让播放器白试一遍 */
    /**
     * 从爬虫自己的请求记录里找出这一部片的详情页地址。
     *
     * <p>苹果CMS 的详情页是 {@code /voddetail/<id>.html}：优先取带当前影片 id 的那条，
     * 没有就取记录里最后一条非空的详情页请求；记录里一条都没有时，用站点根地址 +
     * 影片 id 拼一个试试（这是这类站的固定命名）。</p>
     */
    private String pickDetailSeed(String siteUrl) {
        String vodId = mVodInfo == null ? "" : String.valueOf(mVodInfo.id);
        String lastDetail = "";
        String matched = "";
        if (!TextUtils.isEmpty(lastSpiderDiagJson)) {
            try {
                org.json.JSONArray req = new org.json.JSONObject(lastSpiderDiagJson).optJSONArray("req");
                for (int i = 0; req != null && i < req.length(); i++) {
                    org.json.JSONObject one = req.optJSONObject(i);
                    if (one == null) continue;
                    String u = one.optString("u", "");
                    if (TextUtils.isEmpty(u)) continue;
                    String lower = u.toLowerCase(java.util.Locale.ROOT);
                    if (!lower.contains("voddetail") && !lower.contains("/detail")
                            && !lower.contains("vod/detail")) {
                        continue;
                    }
                    // 0 字节的详情页读不出播放链接，别拿它当起点
                    if (one.optInt("b", 0) <= 0) continue;
                    lastDetail = u;
                    if (!TextUtils.isEmpty(vodId) && u.contains(vodId)) matched = u;
                }
            } catch (Throwable ignored) {
            }
        }
        if (!TextUtils.isEmpty(matched)) return matched;
        if (!TextUtils.isEmpty(lastDetail)) return lastDetail;
        if (!TextUtils.isEmpty(vodId) && !TextUtils.isEmpty(siteUrl)) {
            try {
                java.net.URI base = new java.net.URI(siteUrl);
                String host = base.getHost();
                String scheme = base.getScheme() == null ? "https" : base.getScheme();
                if (!TextUtils.isEmpty(host)) {
                    return scheme + "://" + host + "/voddetail/" + vodId + ".html";
                }
            } catch (Throwable ignored) {
            }
        }
        return "";
    }
    private static boolean looksLikeWebPageUrl(String url) {
        if (TextUtils.isEmpty(url)) return false;
        String path = url;
        int q = path.indexOf('?');
        if (q > 0) path = path.substring(0, q);
        int hash = path.indexOf('#');
        if (hash > 0) path = path.substring(0, hash);
        String lower = path.toLowerCase(java.util.Locale.ROOT);
        // 站点根地址也算网页：Python 爬虫解析失败时最典型的返回值就是 self.host，
        // 它没有扩展名，以前会被当成直链丢给播放器，白等十几秒换来 IJK -10000
        try {
            java.net.URI uri = new java.net.URI(url);
            String p = uri.getPath();
            if (TextUtils.isEmpty(p) || "/".equals(p)) return true;
        } catch (Throwable ignored) {
        }
        return lower.endsWith(".html") || lower.endsWith(".htm") || lower.endsWith(".shtml")
                || lower.endsWith(".php") || lower.endsWith(".asp") || lower.endsWith(".aspx")
                || lower.endsWith(".jsp");
    }

    /** 只有「解析不出内容」这一类才值得探测；网络错误、403 之类已经写在错误里了 */
    private boolean needsAddressProbe(int code) {
        return code == 3000 || code == 3001 || code == 3002 || code == 3003
                || code == -10000 || code == -1007 || code == -1010;
    }

    /** 爬虫最近一次 playerContent 的原始返回（脱敏后），用于说清「为什么落到网页嗅探」 */
    private String lastSpiderRaw = "";
    /** 爬虫诊断的原始 JSON（含它刚刚请求过的地址），爬虫解析失败时拿来当抓取起点 */
    private String lastSpiderDiagJson = "";
    /** Python 爬虫运行时的诊断：最近发出的请求 + 脚本打印的内容 */
    private String lastSpiderDiag = "";

    /**
     * 把「源是什么、爬虫返回了什么」拼在失败详情最前面。
     *
     * <p>这一行能一次分清三种情况：<br>
     * 1. 爬虫返回的是<b>直链</b>（m3u8/mp4）——问题在播放器/请求头，和网页无关；<br>
     * 2. 爬虫返回的是<b>网页</b>且 {@code parse=1}——它要求客户端用解析接口把网页解析成直链，
     *    这时开网页嗅探只是兜底，真正的解法是给一个能用的解析接口；<br>
     * 3. 爬虫返回的是<b>网页</b>且 {@code parse=0}——爬虫自己没解析出来（脚本内部降级），
     *    该修的是爬虫/运行时，不是嗅探。</p>
     */
    private String withSourceSummary(String detail) {
        StringBuilder sb = new StringBuilder();
        // 第一行永远是「跑的是哪个包」：排查时最常见的乌龙就是设备上还装着旧版
        sb.append("版本：").append(appVersionLine()).append("\n");
        sb.append("播放参数：flag=").append(TextUtils.isEmpty(lastPlayFlag) ? "空" : lastPlayFlag)
                .append(" · id=").append(TextUtils.isEmpty(lastPlayId) ? "空（没拿到这一集的地址）" : lastPlayId)
                .append("\n");
        if (!TextUtils.isEmpty(lastSpiderRaw) && (detail == null || !detail.contains("爬虫返回："))) {
            sb.append(sourceKindText()).append("\n爬虫返回：").append(lastSpiderRaw).append("\n\n");
        }
        if (!TextUtils.isEmpty(lastSpiderDiag)) {
            sb.append(lastSpiderDiag).append("\n\n");
        }
        sb.append(detail == null ? "" : detail);
        // 完整地址单独一行：解析失败时还没有播放地址，这时给的是爬虫交过来的页面地址
        String addr = !TextUtils.isEmpty(mCurrentUrl) ? mCurrentUrl : webUrl;
        if (!TextUtils.isEmpty(addr) && sb.indexOf(addr) < 0) {
            sb.append("\n\n地址：").append(addr);
        }
        return sb.toString();
    }

    /** 当前安装包的 versionName + versionCode，写进弹窗便于确认设备跑的是哪个构建 */
    private String appVersionLine() {
        try {
            android.content.pm.PackageInfo info = mActivity.getPackageManager()
                    .getPackageInfo(mActivity.getPackageName(), 0);
            long code = android.os.Build.VERSION.SDK_INT >= 28
                    ? info.getLongVersionCode() : info.versionCode;
            return (info.versionName == null ? "?" : info.versionName) + "（" + code + "）";
        } catch (Throwable th) {
            return "未知";
        }
    }

    /** 这个源是哪一类爬虫：.py（内置 CPython）/ .js / jar（含 csp_ 云爬虫）/ 采集站 */
    private String sourceKindText() {
        try {
            SourceBean sb = ApiConfig.get().getSource(sourceKey);
            if (sb == null) return "来源：未知站点";
            String api = sb.getApi() == null ? "" : sb.getApi();
            String kind;
            if (com.github.tvbox.osc.util.py.PyLoader.isPython(api)) {
                kind = "Python 爬虫（内置 CPython 3.11 执行）";
            } else if (api.endsWith(".js") || api.contains(".js?")) {
                kind = "JS 爬虫";
            } else if (sb.getType() == 3) {
                kind = "jar 爬虫（csp_ 云爬虫也在 jar 里跑）";
            } else {
                kind = "采集站（非爬虫，直接给地址）";
            }
            return "来源：" + kind + " · " + (sb.getName() == null ? "" : sb.getName());
        } catch (Throwable th) {
            return "来源：未知";
        }
    }

    /**
     * 把 Python 运行时的诊断压成几行：最近几次请求（方法/状态码/耗时/异常）+ 脚本打印的最近几行。
     *
     * <p>爬虫返回站点根地址、空地址时，真正的原因基本都在这里：可能是某个请求超时/被拦，
     * 也可能是脚本缺模块（ImportError）抛了异常又被自己的 except 吞掉，只能从输出里看出来。</p>
     */
    private String formatPyDiag(String json) {
        if (TextUtils.isEmpty(json) || json.length() < 3) return "";
        try {
            org.json.JSONObject obj = new org.json.JSONObject(json);
            StringBuilder sb = new StringBuilder();
            // 运行时初始化耗时：区分「App 自己慢」和「站点慢」，这是最容易被误判的一层
            long initMs = com.github.tvbox.osc.util.py.NativePythonEngine.lastInitMillis;
            if (initMs > 0) {
                sb.append("Python 运行时初始化：").append(initMs).append("ms")
                        .append("（解压 ")
                        .append(com.github.tvbox.osc.util.py.NativePythonEngine.lastExtractMillis)
                        .append("ms）\n");
            }
            // 网络路径：.py 爬虫的请求正常走 Java OkHttp 桥；桥在个别机器上不通时会
            // 自动退回 Python 原生请求，这里写明是哪一种，省得下次猜
            org.json.JSONObject net = obj.optJSONObject("net");
            if (net != null) {
                if (net.optBoolean("java", false)) {
                    sb.append("网络：Java OkHttp 桥\n");
                } else {
                    sb.append("网络：Python 原生请求（Java 桥已回落");
                    int fails = net.optInt("fails", 0);
                    String err = net.optString("err", "");
                    if (fails > 0) sb.append("，失败 ").append(fails).append(" 次");
                    if (!TextUtils.isEmpty(err)) sb.append("：").append(err);
                    sb.append("）\n");
                }
            }
            // 最先写「被脚本 catch 掉的异常」：脚本返回站点根地址基本都源于它
            org.json.JSONArray exc = obj.optJSONArray("exc");
            if (exc != null && exc.length() > 0) {
                int from = Math.max(0, exc.length() - 6);
                sb.append("爬虫内部异常（被脚本 catch 掉了）：");
                for (int i = from; i < exc.length(); i++) {
                    sb.append("\n  ").append(exc.optString(i, ""));
                }
                sb.append("\n");
            }
            org.json.JSONArray req = obj.optJSONArray("req");
            if (req != null && req.length() > 0) {
                int from = Math.max(0, req.length() - 8);
                sb.append("爬虫请求（最近 ").append(req.length() - from).append(" 条）：");
                for (int i = from; i < req.length(); i++) {
                    org.json.JSONObject one = req.optJSONObject(i);
                    if (one == null) continue;
                    String u = one.optString("u", "");
                    if (u.length() > 110) u = u.substring(0, 110) + "…";
                    int code = one.optInt("s", 0);
                    sb.append("\n  ").append(one.optString("m", "GET")).append(" ")
                            .append(code > 0 ? String.valueOf(code) : "-")
                            .append(" ").append(one.optInt("t", 0)).append("ms");
                    // 200 但 0 字节 = 页面是空壳，脚本再怎么写都解析不出东西
                    int size = one.optInt("b", -1);
                    if (size >= 0) sb.append(" ").append(size).append("B");
                    sb.append(" ").append(u);
                    String err = one.optString("e", "");
                    if (!TextUtils.isEmpty(err)) sb.append(" → ").append(err);
                }
            }
            org.json.JSONArray out = obj.optJSONArray("out");
            if (out != null && out.length() > 0) {
                int from = Math.max(0, out.length() - 6);
                sb.append("\n爬虫输出：");
                for (int i = from; i < out.length(); i++) {
                    sb.append("\n  ").append(out.optString(i, ""));
                }
            }
            return sb.toString();
        } catch (Throwable th) {
            return "";
        }
    }

    /**
     * 把爬虫返回的 JSON 压成一行：parse / url 类型 / 有没有 header。
     *
     * <p>header 只写「有」，不把 Cookie 之类贴进弹窗；url 只留 90 字，够看出是网页还是直链。</p>
     */
    private String briefSpiderResult(org.json.JSONObject info) {
        try {
            StringBuilder sb = new StringBuilder();
            String parse = info.optString("parse", "");
            String jx = info.optString("jx", "");
            String url = info.optString("url", "");
            String playUrl = info.optString("playUrl", "");
            sb.append("parse=").append(parse.isEmpty() ? "未给(按地址判断)" : parse);
            if (!jx.isEmpty()) sb.append(" jx=").append(jx);
            sb.append(" · url=");
            if (url.isEmpty()) {
                sb.append("空");
            } else {
                sb.append(looksLikeWebPageUrl(url) ? "网页 " : (looksLikeMediaUrl(url) ? "直链 " : ""))
                  .append(url.length() > 90 ? url.substring(0, 90) + "…" : url);
            }
            if (!playUrl.isEmpty()) sb.append(" · playUrl=").append(playUrl);
            sb.append(" · header=").append(info.has("header") ? "有" : "无");
            return sb.toString();
        } catch (Throwable th) {
            return "";
        }
    }

    /**
     * 播放失败弹窗：先让用户看清原因，再由用户决定重试 / 换内置播放器 / 用外部播放器。
     *
     * <p>之前是失败后直接触发播放器按钮的点击（在已安装的播放器列表里循环），
     * 列表里带 MX/VLC 时会把用户直接弹到外部 App，所以现在改成显式选择。</p>
     */
    private void showPlaybackErrorDialog(final String detail) {
        if (!isAdded() || mActivity == null || mActivity.isFinishing()) return;
        if (playErrorDialogShowing) return;
        playErrorDialogShowing = true;
        // 先把「爬虫这一层到底交给我们什么」写进弹窗：开网页嗅探是因为爬虫给的就是网页，
        // 不是因为嗅探抢了爬虫的活。不写这一行，用户只能看到「打不开」。
        final String message = withSourceSummary(detail);
        // 只给「重试 / 换内核 / 外部播放 / 复制」。不再提供「用网页嗅探试试」：
        // 打开的多是广告页，还得手动点里面的播放按钮，点了也未必对。
        final String[] items = new String[]{"重试当前集", "换个内置播放器", "用外部播放器打开", "复制到剪切板"};
        AlertDialog dialog = new AlertDialog.Builder(requireContext())
                .setTitle("播放失败")
                .setMessage(message + "\n\n（长按上面的文字可直接选中复制）")
                .setItems(items, (dialog1, which) -> {
                    dialog1.dismiss();
                    switch (which) {
                        case 0:
                            autoRetryCount = 0;
                            lastPlayUrl = null;
                            play(false);
                            break;
                        case 1:
                            mController.switchToNextPlayer(false);
                            break;
                        case 2:
                            openExternalPlayerManually();
                            break;
                        case 3:
                            copyPlayError(message);
                            break;
                    }
                })
                .setNegativeButton("关闭", null)
                .setOnDismissListener(d -> {
                    playErrorDialogShowing = false;
                    playErrorCanSniff = false;
                })
                .create();
        dialog.show();
        // 系统 AlertDialog 的 message 默认不可选中，用户没法复制错误码；这里打开选中
        TextView msgView = dialog.findViewById(android.R.id.message);
        if (msgView != null) {
            msgView.setTextIsSelectable(true);
            msgView.setOnLongClickListener(v -> {
                copyPlayError(message);
                return true;
            });
        }
    }

    /**
     * 只有用户明确点了"用外部播放器打开"才会走到这里。
     */
    private void openExternalPlayerManually() {
        if (!isAdded() || mActivity == null) return;
        if (TextUtils.isEmpty(mCurrentUrl)) {
            ToastUtils.showShort("还没有可播放的地址");
            return;
        }
        if (mCurrentUrl.startsWith("proxy://")) {
            ToastUtils.showShort("当前是 App 内部代理地址，外部播放器打不开，请先用内置播放器");
            return;
        }
        // 设置里指定了默认外部播放器（按包名记）：直接用，不再弹选择框
        String preferPkg = Hawk.get(HawkConfig.EXTERNAL_PLAYER_PKG, "");
        if (!TextUtils.isEmpty(preferPkg)) {
            launchExternalPlayerByPackage(preferPkg);
            return;
        }
        final ArrayList<Integer> externals = new ArrayList<>();
        for (int type : PlayerHelper.getExistPlayerTypes()) {
            if (type >= 10) externals.add(type);
        }
        if (externals.isEmpty()) {
            new AlertDialog.Builder(requireContext())
                    .setTitle("没有可用的外部播放器")
                    .setMessage("没有检测到已安装的外部播放器（MX Player / VLC 等）。安装后可在播放页长按播放器按钮选择。")
                    .setPositiveButton("知道了", null)
                    .show();
            return;
        }
        if (externals.size() == 1) {
            launchExternalPlayer(externals.get(0));
            return;
        }
        final String[] names = new String[externals.size()];
        for (int i = 0; i < externals.size(); i++)
            names[i] = PlayerHelper.getPlayerName(externals.get(i));
        new AlertDialog.Builder(requireContext())
                .setTitle("选择外部播放器")
                .setItems(names, (dialog, which) -> {
                    dialog.dismiss();
                    launchExternalPlayer(externals.get(which));
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void launchExternalPlayer(int playerType) {
        try {
            if (mVodInfo == null || mActivity == null) return;
            VodInfo.VodSeries vs = mVodInfo.seriesMap.get(mVodInfo.playFlag).get(mVodInfo.playIndex);
            String playTitle = mVodInfo.name + " " + vs.name;
            long progress = getSavedProgress(progressKey);
            boolean ok = PlayerHelper.runExternalPlayer(playerType, mActivity, mCurrentUrl, playTitle, playSubtitle, mCurrentHeaders, progress);
            ToastUtils.showShort(ok ? "已调用 " + PlayerHelper.getPlayerName(playerType)
                    : "调用失败，请确认已安装 " + PlayerHelper.getPlayerName(playerType));
        } catch (Throwable th) {
            th.printStackTrace();
            ToastUtils.showShort("调用外部播放器失败：" + th.getMessage());
        }
    }

    /**
     * 用设置里指定的外部播放器（按包名）播放当前地址。
     * 内置适配过的（MX / Reex / Kodi / VLC）走原来的适配器，能带 Referer、能续播；
     * 其它应用（迅雷、nPlayer、系统播放器等）走通用 ACTION_VIEW。
     */
    private void launchExternalPlayerByPackage(String packageName) {
        try {
            if (mVodInfo == null || mActivity == null) return;
            VodInfo.VodSeries vs = mVodInfo.seriesMap.get(mVodInfo.playFlag).get(mVodInfo.playIndex);
            String playTitle = mVodInfo.name + " " + vs.name;
            long progress = getSavedProgress(progressKey);
            String label = ExternalPlayerHelper.displayName(packageName, Hawk.get(HawkConfig.EXTERNAL_PLAYER_LABEL, ""));
            String status = ExternalPlayerHelper.open(mActivity, packageName, mCurrentUrl, playTitle,
                    playSubtitle, mCurrentHeaders, progress);
            ToastUtils.showShort(externalStatusMessage(status, label));
        } catch (Throwable th) {
            th.printStackTrace();
            ToastUtils.showShort("调用外部播放器失败：" + th.getMessage());
        }
    }

    /** 外部播放结果 → 给用户看的一句话（设置页/详情页/失败弹窗共用）。 */
    private String externalStatusMessage(String status, String label) {
        switch (status) {
            case ExternalPlayerHelper.STATUS_OK:
                return "已用 " + label + " 打开";
            case ExternalPlayerHelper.STATUS_NO_PLAYER:
                return "「" + label + "」打不开这个地址，请到设置 → 外部播放器里重选一个";
            case ExternalPlayerHelper.STATUS_NO_APP:
                return "设备上没有能播放视频的应用，请先安装 VLC / MX Player 等播放器";
            default:
                return "打开外部播放器失败，请重试";
        }
    }

    private void copyPlayError(String detail) {
        try {
            ClipboardManager cm = (ClipboardManager) requireContext().getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("play-error", detail));
            ToastUtils.showShort("错误信息已复制");
        } catch (Throwable th) {
            th.printStackTrace();
        }
    }

    void hideTip() {
        mPlayLoadTip.setVisibility(View.GONE);
        mPlayLoading.setVisibility(View.GONE);
        mPlayLoadErr.setVisibility(View.GONE);
    }

    void errorWithRetry(String err, boolean finish) {
        errorWithRetry(err, finish, true);
    }

    /**
     * @param allowRetry 是否允许自动重试一次。
     *                   解析失败 / 没拿到播放地址这类失败，重试会重新调用 spider 的 playerContent，
     *                   网盘源会把「选择网盘扫码」的提示窗再弹一遍（用户点了取消又弹一个），
     *                   所以这些调用点传 false，只提示、不重试。
     */
    void errorWithRetry(String err, boolean finish, boolean allowRetry) {
        if (!(allowRetry && autoRetry()) && isAdded()) {
            requireActivity().runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (finish) {
                        Toast.makeText(mContext, err, Toast.LENGTH_SHORT).show();
                    } else {
                        setTip(err, false, true);
                    }
                }
            });
        }
    }

    /**
     * m3u8 去广告 + 相对地址绝对化。
     *
     * <p>返回 null 表示「原样播放」：播放器拿到的是原始 m3u8 地址，相对路径由它按原
     * base 解析，最稳。</p>
     *
     * <p>只有确认存在少量广告分片（少数派 ≤3 段）时才改写并托管到本地 /m3u8。一旦
     * 托管，base 就变成 http://127.0.0.1:port/m3u8，<b>所有</b>相对地址都必须绝对化，
     * 包括 #EXT-X-KEY 的 URI —— 以前只处理第一条 KEY（这个站第一条恰好是
     * METHOD=NONE，没有 URI），真正的 AES-128 key 保持相对路径，被解析成
     * http://127.0.0.1:port/key_xxx，本地服务器回一个错误页，Exo 就报
     * 「Unsupported key size: 15271 bytes」。</p>
     */
    private String removeMinorityUrl(String baseUrl, String m3u8content) {
        if (!m3u8content.startsWith("#EXTM3U")) return null;
        String linesplit = m3u8content.contains("\r\n") ? "\r\n" : "\n";
        String[] lines = m3u8content.split(linesplit, -1);

        HashMap<String, Integer> preUrlMap = new HashMap<>();
        int totalSegments = 0;
        for (String line : lines) {
            if (line.length() == 0 || line.charAt(0) == '#') continue;
            int ilast = line.lastIndexOf('.');
            if (ilast <= 4) continue;
            totalSegments++;
            String preUrl = line.substring(0, ilast - 4);
            Integer cnt = preUrlMap.get(preUrl);
            preUrlMap.put(preUrl, cnt == null ? 1 : cnt + 1);
        }
        if (preUrlMap.size() <= 1 || preUrlMap.size() > 5) return null;
        if (totalSegments < 4) return null;

        int maxTimes = 0;
        String maxTimesPreUrl = "";
        for (Map.Entry<String, Integer> entry : preUrlMap.entrySet()) {
            if (entry.getValue() > maxTimes) {
                maxTimesPreUrl = entry.getKey();
                maxTimes = entry.getValue();
            }
        }
        if (maxTimes == 0) return null;
        int minority = totalSegments - maxTimes;
        // 少数派超过 3 段，多半是正片的另一条线路或拼接段（#EXT-X-DISCONTINUITY 前后），
        // 当广告删掉会直接丢内容。这种情况不托管，原样播。
        if (minority <= 0 || minority > 3 || maxTimes < 3) return null;

        for (int i = 0; i < lines.length; ++i) {
            if (lines[i].length() == 0) continue;
            if (lines[i].charAt(0) == '#') {
                // KEY / MAP / MEDIA / I-FRAME-STREAM-INF 的 URI 都要绝对化
                lines[i] = absolutizeUriAttributes(lines[i], baseUrl);
                continue;
            }
            if (!lines[i].startsWith(maxTimesPreUrl)) {
                if (i > 0 && lines[i - 1].length() > 0 && lines[i - 1].charAt(0) == '#') {
                    lines[i - 1] = "";
                }
                lines[i] = "";
            } else {
                lines[i] = absolutize(baseUrl, lines[i]);
            }
        }
        return StringUtils.join(lines, linesplit);
    }

    private static final java.util.regex.Pattern URI_ATTR =
            java.util.regex.Pattern.compile("URI=\"([^\"]+)\"",
                    java.util.regex.Pattern.CASE_INSENSITIVE);

    /** 把一行标签里所有 URI="..." 的相对地址转成绝对地址 */
    private static String absolutizeUriAttributes(String line, String baseUrl) {
        if (line.indexOf("URI=") < 0) return line;
        try {
            java.util.regex.Matcher m = URI_ATTR.matcher(line);
            StringBuffer sb = new StringBuffer();
            boolean found = false;
            while (m.find()) {
                m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(
                        "URI=\"" + absolutize(baseUrl, m.group(1)) + "\""));
                found = true;
            }
            if (!found) return line;
            m.appendTail(sb);
            return sb.toString();
        } catch (Throwable th) {
            return line;
        }
    }

    /** 相对地址 → 绝对地址；已是绝对地址（http/https/data）原样返回 */
    private static String absolutize(String baseUrl, String ref) {
        if (ref == null || ref.isEmpty()) return ref;
        String lower = ref.toLowerCase(java.util.Locale.ROOT);
        if (lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("data:")) {
            return ref;
        }
        try {
            return new java.net.URL(new java.net.URL(baseUrl), ref).toString();
        } catch (Throwable th) {
            return ref;
        }
    }

    private static final java.util.regex.Pattern LOCAL_PROXY_PORT =
            java.util.regex.Pattern.compile("(127\\.0\\.0\\.1|localhost):(-?\\d+)");

    /** 把本地代理地址里的端口改成宿主真实端口（-1 / 9978 / 0 都会命中） */
    static String normalizeLocalProxyPort(String url) {
        try {
            int port = RemoteServer.serverPort;
            if (port <= 0 || url == null || url.length() == 0) return url;
            java.util.regex.Matcher m = LOCAL_PROXY_PORT.matcher(url);
            StringBuffer sb = new StringBuffer();
            boolean changed = false;
            while (m.find()) {
                String host = "localhost".equalsIgnoreCase(m.group(1)) ? "127.0.0.1" : m.group(1);
                int cur;
                try {
                    cur = Integer.parseInt(m.group(2));
                } catch (Throwable th) {
                    cur = -1;
                }
                if (cur == port) {
                    m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(host + ":" + m.group(2)));
                } else {
                    m.appendReplacement(sb, java.util.regex.Matcher.quoteReplacement(host + ":" + port));
                    changed = true;
                }
            }
            m.appendTail(sb);
            return changed ? sb.toString() : url;
        } catch (Throwable th) {
            return url;
        }
    }

    /** 是否为本机代理地址（spider / 复杂解析把播放地址包在 /proxy?do=... 里） */
    static boolean isLocalProxyUrl(String url) {
        if (url == null || url.length() == 0) return false;
        int port = RemoteServer.serverPort;
        if (port > 0 && url.contains("127.0.0.1:" + port + "/proxy")) return true;
        return url.contains("/proxy?do=") || url.contains("/proxy?go=");
    }

    void playUrl(String url, HashMap<String, String> headers) {
        // 已经有地址可播了：把「8 秒后开网页兜底」取消掉，否则刚播起来又会被聚合页顶掉
        mHandler.removeMessages(MSG_SUPERPARSE_WEB);
        mCurrentUrl = url;
        mCurrentHeaders = headers;
        // 换地址就是新的播放尝试，清掉上一次的错误快照
        PlayerError.clear();
        if (url == null || url.length() == 0) return;
        // 兜底: 有些 spider 的 com.github.catvod.Proxy 端口没被宿主写到，会拼出
        // http://127.0.0.1:-1/proxy?...（正常应该是本地服务端口）。这种地址播放器
        // 连不上，Exo 报 HTTP 状态码异常(2004)、IJK 报 -1004，换成真实端口再播。
        // 端口写错的不止 -1: 部分 jar 把本地代理写死成 9978(fongmi 默认端口), 而本机
        // 实际是 9980, 同样是连不上 -> Exo 2004。统一把 127.0.0.1/localhost 的端口改成真实端口。
        String portFixed = normalizeLocalProxyPort(url);
        if (!portFixed.equals(url)) {
            // 用递归而不是改形参: 下面还有匿名内部类引用 url, 形参一旦重新赋值就不是
            // effectively final, 编译直接报错。
            playUrl(portFixed, headers);
            return;
        }
        // 部分 spider 会直接返回 webview:// / video:// 这类地址，播放器本身不认识；
        // 之前会原样丢给 ExoPlayer/IJK，表现为点播放黑屏或直接报错。这里按 extractor 语义先分发。
        String lowerPlayUrl = url.toLowerCase(java.util.Locale.ROOT);
        if (lowerPlayUrl.startsWith("webview://")) {
            String webviewTarget = url.substring("webview://".length()).trim();
            if (webviewTarget.length() > 0) {
                initParse("", false, "", webviewTarget);
            } else {
                errorWithRetry("播放地址为空", false, false);
            }
            return;
        }
        if (lowerPlayUrl.startsWith("video://")) {
            String videoTarget = url.substring("video://".length()).trim();
            if (videoTarget.length() > 0 && !videoTarget.toLowerCase(java.util.Locale.ROOT).startsWith("video://")) {
                playUrl(videoTarget, headers);
            } else {
                errorWithRetry("播放地址为空", false, false);
            }
            return;
        }
        // 本地代理地址(spider 把真实地址整个包在 url= 参数里)绝对不能走下面的 m3u8 净化:
        // 净化用 url.lastIndexOf('/') 推 base, 拿到的会是 http://127.0.0.1:9980/ 本身,
        // 相对分片被改写成 http://127.0.0.1:9980/xxx.ts -> 404, Exo 报 2004,
        // 表现就是"能搜到、点播放就报 HTTP 状态码异常"。分片重写交给 /proxy 那条链路做。
        if (isLocalProxyUrl(url)) {
            startPlayUrl(url, headers);
            return;
        }
        if (!Hawk.get(HawkConfig.VIDEO_PURIFY, true)) {
            startPlayUrl(url, headers);
            return;
        }
        if (!url.contains("://127.0.0.1/") && !url.contains(".m3u8")) {
            startPlayUrl(url, headers);
            return;
        }
        OkGo.getInstance().cancelTag("m3u8-1");
        OkGo.getInstance().cancelTag("m3u8-2");
        //remove ads in m3u8
        HttpHeaders hheaders = new HttpHeaders();
        if(headers != null){
            for (Map.Entry<String, String> s : headers.entrySet()) {
                hheaders.put(s.getKey(), s.getValue());
            }
        }

        OkGo.<String>get(url)
                .tag("m3u8-1")
                .headers(hheaders)
                .execute(new AbsCallback<String>() {
                    @Override
                    public void onSuccess(com.lzy.okgo.model.Response<String> response) {
                        String content = response.body();
                        if (!content.startsWith("#EXTM3U")) {
                            startPlayUrl(url, headers);
                            return;
                        }

                        String[] lines = null;
                        if (content.contains("\r\n"))
                            lines = content.split("\r\n", 10);
                        else
                            lines = content.split("\n", 10);
                        String forwardurl = "";
                        boolean dealedFirst = false;
                        for (String line : lines) {
                            if (!"".equals(line) && line.charAt(0) != '#') {
                                if (dealedFirst) {
                                    //跳转行后还有内容，说明不需要跳转
                                    forwardurl = "";
                                    break;
                                }
                                if (line.endsWith(".m3u8") || line.contains(".m3u8?")) {
                                    if (line.startsWith("http://") || line.startsWith("https://")) {
                                        forwardurl = line;
                                    } else if (line.charAt(0)=='/' ) {
                                        int ifirst = url.indexOf('/', 9);//skip https://, http://
                                        forwardurl = url.substring(0, ifirst) + line;
                                    } else {
                                        int ilast = url.lastIndexOf('/');
                                        forwardurl = url.substring(0, ilast + 1) + line;
                                    }
                                }
                                dealedFirst = true;
                            }
                        }
                        if ("".equals(forwardurl)) {
                            int ilast = url.lastIndexOf('/');

                            RemoteServer.m3u8Content = removeMinorityUrl(url.substring(0, ilast + 1), content);
                            if (RemoteServer.m3u8Content == null)
                                startPlayUrl(url, headers);
                            else {
                                startPlayUrl("http://127.0.0.1:" + RemoteServer.serverPort + "/m3u8", headers);
                                //Toast.makeText(getContext(), "已移除视频广告", Toast.LENGTH_SHORT).show();
                            }
                            return;
                        }
                        final String finalforwardurl = forwardurl;
                        OkGo.<String>get(forwardurl)
                                .tag("m3u8-2")
                                .headers(hheaders)
                                .execute(new AbsCallback<String>() {
                                    @Override
                                    public void onSuccess(com.lzy.okgo.model.Response<String> response) {
                                        String content = response.body();
                                        int ilast = finalforwardurl.lastIndexOf('/');
                                        RemoteServer.m3u8Content = removeMinorityUrl(finalforwardurl.substring(0, ilast + 1), content);

                                        if (RemoteServer.m3u8Content == null)
                                            startPlayUrl(finalforwardurl, headers);
                                        else {
                                            startPlayUrl("http://127.0.0.1:" + RemoteServer.serverPort + "/m3u8", headers);
                                            //Toast.makeText(getContext(), "已移除视频广告", Toast.LENGTH_SHORT).show();
                                        }
                                    }

                                    @Override
                                    public String convertResponse(okhttp3.Response response) throws Throwable {
                                        return response.body().string();
                                    }

                                    @Override
                                    public void onError(com.lzy.okgo.model.Response<String> response) {
                                        super.onError(response);
                                        startPlayUrl(url, headers);
                                    }
                                });
                    }

                    @Override
                    public String convertResponse(okhttp3.Response response) throws Throwable {
                        return response.body().string();
                    }

                    @Override
                    public void onError(com.lzy.okgo.model.Response<String> response) {
                        super.onError(response);
                        startPlayUrl(url, headers);
                    }
                });
    }

    void startPlayUrl(String url, HashMap<String, String> headers) {
        LOG.i("playUrl:" + url);
        if (autoRetryCount > 0 && url.contains(".m3u8") && !isLocalProxyUrl(url)) {
            url = "http://home.jundie.top:666/unBom.php?m3u8=" + url;//尝试去bom头再次播放
        }
        String finalUrl = url;
        if (mActivity == null || !isAdded()) return;
        requireActivity().runOnUiThread(() -> {
            stopParse();
            if (mVideoView != null) {
                mVideoView.release();

                if (finalUrl != null) {
                    try {
                        int playerType = mVodPlayerCfg.getInt("pl");
                        if (playerType >= 10) {
                            VodInfo.VodSeries vs = mVodInfo.seriesMap.get(mVodInfo.playFlag).get(mVodInfo.playIndex);
                            String playTitle = mVodInfo.name + " " + vs.name;
                            setTip("调用外部播放器" + PlayerHelper.getPlayerName(playerType) + "进行播放", true, false);
                            boolean callResult = false;
                            long progress = getSavedProgress(progressKey);
                            callResult = PlayerHelper.runExternalPlayer(playerType, requireActivity(), finalUrl, playTitle, playSubtitle, headers, progress);
                            setTip("调用外部播放器" + PlayerHelper.getPlayerName(playerType) + (callResult ? "成功" : "失败"), callResult, !callResult);
                            return;
                        }
                    } catch (JSONException e) {
                        e.printStackTrace();
                    }
                    hideTip();
                    PlayerHelper.updateCfg(mVideoView, mVodPlayerCfg);
                    mVideoView.setProgressKey(progressKey);
                    if (headers != null) {
                        mVideoView.setUrl(finalUrl, headers);
                    } else {
                        mVideoView.setUrl(finalUrl);
                    }
                    mVideoView.start();
                    mController.resetSpeed();
                }
            }
        });
    }

    private void initSubtitleView() {
        TrackInfo trackInfo = null;
        if (mVideoView.getMediaPlayer() instanceof IjkMediaPlayer) {
            trackInfo = ((IjkMediaPlayer) (mVideoView.getMediaPlayer())).getTrackInfo();
            if (trackInfo != null && trackInfo.getSubtitle().size() > 0) {//如有则设置内置字幕
                mController.mSubtitleView.hasInternal = true;
            }
            ((IjkMediaPlayer) (mVideoView.getMediaPlayer())).setOnTimedTextListener(new IMediaPlayer.OnTimedTextListener() {
                @Override
                public void onTimedText(IMediaPlayer mp, IjkTimedText text) {
                    if (mController.mSubtitleView.isInternal) {
                        com.github.tvbox.osc.subtitle.model.Subtitle subtitle = new com.github.tvbox.osc.subtitle.model.Subtitle();
                        subtitle.content = text.getText();
                        mController.mSubtitleView.onSubtitleChanged(subtitle);
                    }
                }
            });
        }

        if (mVideoView.getMediaPlayer() instanceof EXOmPlayer) {
            trackInfo = ((EXOmPlayer) (mVideoView.getMediaPlayer())).getTrackInfo();
            if (trackInfo != null && trackInfo.getSubtitle().size() > 0) {
                mController.mSubtitleView.hasInternal = true;
            }
            ((EXOmPlayer) (mVideoView.getMediaPlayer())).setOnTimedTextListener(new Player.Listener() {
                @Override
                public void onCues(@NonNull List<Cue> cues) {
                    if (cues.size() > 0) {
                        CharSequence ss = cues.get(0).text;
                        if (ss != null && mController.mSubtitleView.isInternal) {
                            com.github.tvbox.osc.subtitle.model.Subtitle subtitle = new com.github.tvbox.osc.subtitle.model.Subtitle();
                            subtitle.content = ss.toString();
                            mController.mSubtitleView.onSubtitleChanged(subtitle);
                        }
                    } else{
                        mController.mSubtitleView.onSubtitleChanged(null);
                    }
                }
            });
        }

        mController.mSubtitleView.bindToMediaPlayer(mVideoView.getMediaPlayer());
        mController.mSubtitleView.setPlaySubtitleCacheKey(subtitleCacheKey);
        String subtitlePathCache = (String) CacheManager.getCache(MD5.string2MD5(subtitleCacheKey));
        if (subtitlePathCache != null && !subtitlePathCache.isEmpty()) {
            mController.mSubtitleView.setSubtitlePath(subtitlePathCache);
        } else {
            if (playSubtitle != null && playSubtitle.length() > 0) {
                mController.mSubtitleView.setSubtitlePath(playSubtitle);
            } else {
                if (mController.mSubtitleView.hasInternal) {//有则使用内置字幕
                    mController.mSubtitleView.isInternal = true;
                    if (trackInfo != null && !trackInfo.getSubtitle().isEmpty()) {
                        List<TrackInfoBean> subtitleTrackList = trackInfo.getSubtitle();
                        int selectedIndex = trackInfo.getSubtitleSelected(true);
                        boolean hasCh =false;
                        for(TrackInfoBean subtitleTrackInfoBean : subtitleTrackList) {
                            String lowerLang = subtitleTrackInfoBean.language.toLowerCase();
                            if (lowerLang.contains("zh") || lowerLang.contains("ch")) {
                                hasCh=true;
                                if (selectedIndex != subtitleTrackInfoBean.trackId) {
                                    if (mVideoView.getMediaPlayer() instanceof IjkMediaPlayer){
                                        ((IjkMediaPlayer)(mVideoView.getMediaPlayer())).setTrack(subtitleTrackInfoBean.trackId);
                                    }else if (mVideoView.getMediaPlayer() instanceof EXOmPlayer){
                                        ((EXOmPlayer)(mVideoView.getMediaPlayer())).selectExoTrack(subtitleTrackInfoBean);
                                    }
                                    break;
                                }
                            }
                        }
                        if(!hasCh){
                            if (mVideoView.getMediaPlayer() instanceof IjkMediaPlayer){
                                ((IjkMediaPlayer)(mVideoView.getMediaPlayer())).setTrack(subtitleTrackList.get(0).trackId);
                            }else if (mVideoView.getMediaPlayer() instanceof EXOmPlayer){
                                ((EXOmPlayer)(mVideoView.getMediaPlayer())).selectExoTrack(subtitleTrackList.get(0));
                            }
                        }
                    }
                }
            }
        }
    }

    private void initViewModel() {
        sourceViewModel = new ViewModelProvider(this).get(SourceViewModel.class);
        sourceViewModel.playResult.observeForever(mObserverPlayResult);
    }

    private final Observer<JSONObject> mObserverPlayResult= new Observer<JSONObject>() {
        @Override
        public void onChanged(JSONObject info) {
            if (info != null) {
                try {
                    progressKey = info.optString("proKey", null);
                    lastSpiderRaw = briefSpiderResult(info);
                    lastSpiderDiag = formatPyDiag(info.optString("_diag", ""));
                    lastSpiderDiagJson = info.optString("_diag", "");
                    // parse 缺省值的差异：老 TVBox 缺省按 1（一律走解析），Fongmi 缺省按 0（直接播爬虫给的地址）。
                    // 按 1 会让「爬虫已经给出可播地址」的源白走一遍解析、最后开网页；
                    // 按 0 又会让「爬虫给的是网页」的源白试一遍播放器。折中：缺省时看地址，
                    // 一眼是网页（.html/.php…）才走解析，其余照 Fongmi 直接播
                    String parseField = info.optString("parse", "");
                    boolean parse = parseField.isEmpty()
                            ? looksLikeWebPageUrl(info.optString("url", ""))
                            : "1".equals(parseField);
                    boolean jx = info.optString("jx", "0").equals("1");
                    playSubtitle = info.optString("subt", /*"https://dash.akamaized.net/akamai/test/caption_test/ElephantsDream/ElephantsDream_en.vtt"*/"");
                    subtitleCacheKey = info.optString("subtKey", null);
                    String playUrl = info.optString("playUrl", "");
                    String flag = info.optString("flag");
                    String url = info.optString("url", "");
                    // 记录这一轮有没有拿到播放地址：没拿到时 autoRetry 不再重试，
                    // 否则会再调一次 spider 的 playerContent，网盘源就把扫码提示窗又弹一遍。
                    lastParseHasAddress = url.length() > 0;
                    if (!lastParseHasAddress && !parse && !jx) {
                        setTip("没有获取到播放地址：如果弹出了网盘提示，请在里面选网盘扫码后再试", false, true);
                        return;
                    }
                    HashMap<String, String> headers = null;
                    webUserAgent = null;
                    webHeaderMap = null;
                    if (info.has("header")) {
                        try {
                            JSONObject hds = new JSONObject(info.getString("header"));
                            Iterator<String> keys = hds.keys();
                            while (keys.hasNext()) {
                                String key = keys.next();
                                if (headers == null) {
                                    headers = new HashMap<>();
                                }
                                headers.put(key, hds.getString(key));
                                if (key.equalsIgnoreCase("user-agent")) {
                                    webUserAgent = hds.getString(key).trim();
                                }
                            }
                            webHeaderMap = headers;
                        } catch (Throwable th) {

                        }
                    }
                    if (parse || jx) {
                        boolean userJxList = (playUrl.isEmpty() && ApiConfig.get().getVipParseFlags().contains(flag)) || jx;
                        initParse(flag, userJxList, playUrl, url);
                    } else {
                        mController.showParse(false);
                        final String target = playUrl + url;
                        // 爬虫给的是网页（.html / 站点根地址）：不开 WebView、不点页面上的按钮，
                        // 但先让 App 自己把源码读一遍。爬虫的 detailContent 解析失败时会把每一集
                        // 的地址写成站点根地址，而真正的地址就在 /vodplay/xxx-1-1.html 里，
                        // 一个 GET 就能拿到，用不着给用户看广告页。
                        if (looksLikeWebPageUrl(target) && !looksLikeMediaUrl(target)) {
                            mCurrentUrl = target;
                            mCurrentHeaders = headers;
                            final String detailSeed = pickDetailSeed(target);
                            final HashMap<String, String> sniffHeaders = headers;
                            if (!TextUtils.isEmpty(detailSeed)) {
                                setTip("爬虫没给出直链，正在从详情页里找播放地址…", true, false);
                                PageSniffer.sniffDetail(detailSeed, webUserAgent, sniffHeaders,
                                        mVodInfo == null ? 0 : mVodInfo.playIndex,
                                        new PageSniffer.Callback() {
                                            @Override
                                            public void onFound(String mediaUrl, HashMap<String, String> mediaHeaders) {
                                                if (!isAdded() || mActivity == null || mActivity.isFinishing()) return;
                                                LOG.i("详情页兜底拿到直链: " + mediaUrl);
                                                playUrl(mediaUrl, mediaHeaders);
                                            }

                                            @Override
                                            public void onNone(String reason) {
                                                if (!isAdded() || mActivity == null || mActivity.isFinishing()) return;
                                                showPlaybackErrorDialog("爬虫没有给出可播地址，它返回的是一张网页：\n"
                                                        + target + "\n\n页面源码兜底：" + reason);
                                            }
                                        });
                                return;
                            }
                            showPlaybackErrorDialog("爬虫没有给出可播地址，它返回的是一张网页：\n" + target);
                            return;
                        }
                        playUrl(target, headers);
                    }
                } catch (Throwable th) {
                    LogUtils.e(th.toString());
//                        errorWithRetry("获取播放信息错误", true, false);
//                        Toast.makeText(mContext, "获取播放信息错误1", Toast.LENGTH_SHORT).show();
                }
            } else {
                errorWithRetry("获取播放信息错误", true, false);
//                    Toast.makeText(mContext, "获取播放信息错误", Toast.LENGTH_SHORT).show();
            }
        }
    };

    public void setData(Bundle bundle) {
//        mVodInfo = (VodInfo) bundle.getSerializable("VodInfo");
        mVodInfo = App.getInstance().getVodInfo();
        sourceKey = bundle.getString("sourceKey");
        sourceBean = ApiConfig.get().getSource(sourceKey);
        initPlayerCfg();
        play(false);
    }

    private void initData() {
        /*Intent intent = getIntent();
        if (intent != null && intent.getExtras() != null) {

        }*/
    }

    void initPlayerCfg() {
        try {
            mVodPlayerCfg = new JSONObject(mVodInfo.playerCfg);
        } catch (Throwable th) {
            mVodPlayerCfg = new JSONObject();
        }
        try {
            if (!mVodPlayerCfg.has("pl")) {
                mVodPlayerCfg.put("pl", (sourceBean.getPlayerType() == -1) ? (int) Hawk.get(HawkConfig.PLAY_TYPE, 1) : sourceBean.getPlayerType());
            }
            if (!mVodPlayerCfg.has("pr")) {
                mVodPlayerCfg.put("pr", Hawk.get(HawkConfig.PLAY_RENDER, 0));
            }
            if (!mVodPlayerCfg.has("ijk")) {
                mVodPlayerCfg.put("ijk", Hawk.get(HawkConfig.IJK_CODEC, ""));
            }
            if (!mVodPlayerCfg.has("sc")) {
                mVodPlayerCfg.put("sc", Hawk.get(HawkConfig.PLAY_SCALE, 0));
            }
            if (!mVodPlayerCfg.has("sp")) {
                mVodPlayerCfg.put("sp", 1.0f);
            }
            if (!mVodPlayerCfg.has("st")) {
                mVodPlayerCfg.put("st", 0);
            }
            if (!mVodPlayerCfg.has("et")) {
                mVodPlayerCfg.put("et", 0);
            }
        } catch (Throwable th) {

        }
        mController.setPlayerConfig(mVodPlayerCfg);
    }

    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event != null) {
            // 嗅探页面盖在上面时，返回键先收起它，别直接退出播放页
            if (sniffWindowShown && event.getKeyCode() == KeyEvent.KEYCODE_BACK) {
                if (event.getAction() == KeyEvent.ACTION_UP) {
                    sniffActive = false;
                    mHandler.removeMessages(MSG_SNIFF_TIMEOUT);
                    mHandler.removeMessages(MSG_SNIFF_GIVEUP);
                    mHandler.removeMessages(MSG_SNIFF_COLLECT);
                    hideSniffWindow();
                    stopLoadWebView(false);
                    setTip("播放失败，点此查看详情", false, true);
                    String detail = sniffPendingDetail.isEmpty()
                            ? "这个地址返回的是网页，没抓到可播的直链" : sniffPendingDetail;
                    showPlaybackErrorDialog(detail + "\n" + sniffDiagText());
                }
                return true;
            }
            if (mController.onKeyEvent(event)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void onPause() {
        super.onPause();
        if (mVideoView != null) {
            mVideoView.pause();
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        if (mVideoView != null) {
            mVideoView.resume();
        }
    }

    @Override
    public void onHiddenChanged(boolean hidden) {
        if (hidden) {
            if (mVideoView != null) {
                mVideoView.pause();
            }
        } else {
            if (mVideoView != null) {
                mVideoView.resume();
            }
        }
        super.onHiddenChanged(hidden);
    }

    @Override
    public void onDestroyView() {
        super.onDestroyView();
        //手动注销
        sourceViewModel.playResult.removeObserver(mObserverPlayResult);

        EventBus.getDefault().unregister(this);
        if (mVideoView != null) {
            mVideoView.release();
            mVideoView = null;
        }
        stopLoadWebView(true);
        stopParse();
        Thunder.stop(true);//停止磁力下载
        Jianpian.finish();//停止p2p下载
    }

    private VodInfo mVodInfo;
    private JSONObject mVodPlayerCfg;
    private String sourceKey;
    private SourceBean sourceBean;

    public void playNext(boolean isProgress) {
        boolean hasNext;
        if (mVodInfo == null || mVodInfo.seriesMap.get(mVodInfo.playFlag) == null) {
            hasNext = false;
        } else {
            hasNext = mVodInfo.playIndex + 1 < mVodInfo.seriesMap.get(mVodInfo.playFlag).size();
        }
        if (!hasNext) {
            Toast.makeText(requireContext(), "已经是最后一集了!", Toast.LENGTH_SHORT).show();
            return;
        } else {
            mVodInfo.playIndex++;
        }
        play(false);
    }

    public void playPrevious() {
        boolean hasPre = true;
        if (mVodInfo == null || mVodInfo.seriesMap.get(mVodInfo.playFlag) == null) {
            hasPre = false;
        } else {
            hasPre = mVodInfo.playIndex - 1 >= 0;
        }
        if (!hasPre) {
            Toast.makeText(requireContext(), "已经是第一集了!", Toast.LENGTH_SHORT).show();
            return;
        }
        mVodInfo.playIndex--;
        play(false);
    }

    private int autoRetryCount = 0;
    /**
     * 已经为哪个地址做过「Exo → IJK」的自动兜底。
     *
     * <p>只兜底一次，避免「Exo 失败 → IJK 失败 → 用户切回 Exo → 又自动切 IJK」来回跳；
     * 换一集（地址变了）会重新允许兜底。</p>
     */
    private String ijkFallbackUrl = null;
    /** 正在探测地址返回内容，避免连续错误回调叠出多个探测线程 */
    private boolean addressProbing = false;
    /** 这次失败是不是「地址返回的是网页」：是的话弹窗多给一个「用网页嗅探试试」 */
    private boolean playErrorCanSniff = false;
    /** 网页嗅探超时消息（100 已被原来的嗅探错误占用） */
    private static final int MSG_SNIFF_TIMEOUT = 101;
    /** 从页面里读 video 当前地址（很多播放器把真实源挂在 video 上） */
    private static final int MSG_SNIFF_COLLECT = 103;
    /** 20 秒没抓到只是提示用户手动点；再给这么久还没抓到才真的放弃 */
    private static final int MSG_SNIFF_GIVEUP = 104;
    private static final long SNIFF_GIVEUP_MS = 90_000L;
    /** 网页嗅探最多等这么久：页面 + JS 加载完还抓不到媒体请求就放弃 */
    private static final long SNIFF_TIMEOUT_MS = 20_000L;
    /** 超级解析里「打开 web 解析器聚合页」的延迟：先让 json 解析器跑，出结果就完全不用开网页 */
    private static final int MSG_SUPERPARSE_WEB = 106;
    private static final long SUPERPARSE_WEB_DELAY_MS = 8_000L;
    /** 已经为哪个地址做过网页嗅探：同一地址只嗅一次，避免失败后反复加载页面 */
    private String sniffedUrl = null;
    /** 嗅探前的失败详情，嗅探也没成功时拼进弹窗 */
    private String sniffPendingDetail = "";
    /** 嗅探是否在进行：拦截统计、诊断、自动取源都只在这个期间做 */
    private boolean sniffActive = false;
    private boolean sniffPageLoaded = false;
    /** 嗅探页面是否已展开成可见窗口（用户可以自己点播放按钮） */
    private boolean sniffWindowShown = false;
    /** 展开时贴在顶部的提示条，告诉用户「可以点播放」 */
    private TextView sniffHintView;
    /** 页面级错误（域名解析失败/证书/HTTP 4xx-5xx），比「没抓到媒体」更能说明问题 */
    private String sniffPageError = "";
    private int sniffInterceptCount = 0;
    private int sniffAdCount = 0;
    private int sniffFilterCount = 0;
    /** 像媒体但没被判定成可播的地址（.ts 分片、.m4s 等），嗅探失败时列出来 */
    private final ArrayList<String> sniffSuspects = new ArrayList<>();

    /** 从页面里读 video 的当前地址：hls.js/jwplayer 这类播放器会把真实源挂在 video 或全局对象上 */
    private static final String SNIFF_COLLECT_JS =
            "(function(){var out=[];function push(u){if(u&&typeof u==='string'&&u.indexOf('blob:')!==0"
            + "&&u.indexOf('data:')!==0&&out.indexOf(u)<0)out.push(u);}"
            + "function scan(doc,depth){if(!doc||depth>3)return;"
            + "try{var vs=doc.querySelectorAll('video');for(var i=0;i<vs.length;i++){var v=vs[i];"
            + "push(v.currentSrc);push(v.src);var ss=v.querySelectorAll('source');"
            + "for(var j=0;j<ss.length;j++)push(ss[j].src);}}catch(e){}"
            + "try{var fs=doc.querySelectorAll('iframe');for(var i=0;i<fs.length;i++){"
            + "try{var d=fs[i].contentDocument;if(d)scan(d,depth+1);}catch(e){}}}catch(e){}}"
            + "try{scan(document,0);"
            + "if(window.jwplayer){try{var p=window.jwplayer();var it=p&&p.getPlaylistItem&&p.getPlaylistItem();"
            + "if(it)push(it.file);}catch(e){}}"
            + "if(window.videojs&&window.videojs.getPlayers){try{var pls=window.videojs.getPlayers();"
            + "for(var k in pls){var c=pls[k].currentSrc&&pls[k].currentSrc();if(c)push(c);}}catch(e){}}"
            + "}catch(e){}return out;})()";

    /**
     * 上一轮解析（spider 的 playerContent）有没有拿到播放地址。
     *
     * <p>网盘源需要扫码/登录时，spider 会自己弹一个「请选择任意网盘扫码后即可播放」的窗口，
     * 用户点了取消，playerContent 就返回空地址。这时如果再自动重试一次，spider 会把同一个
     * 提示窗原样再弹一遍，表现就是「点取消又弹一个一模一样的」。所以这一轮不再自动重试。</p>
     */
    private boolean lastParseHasAddress = true;
    /** 上一次 play() 请求的剧集地址与时间，用于合并重复请求 */
    private String lastPlayUrl = null;
    private long lastPlayAt = 0L;

    boolean autoRetry() {
        if (loadFoundVideoUrls != null && loadFoundVideoUrls.size() > 0) {
            autoRetryFromLoadFoundVideoUrls();
            return true;
        }
        if (!lastParseHasAddress) {
            // 上一轮连播放地址都没拿到（典型是网盘源的扫码提示被取消），重试还是同一个结果，
            // 只会把提示窗再弹一次，直接放弃重试。
            autoRetryCount = 0;
            lastParseHasAddress = true;
            return false;
        }
        if (autoRetryCount < 1) {
            autoRetryCount++;
            play(false);
            return true;
        } else {
            autoRetryCount = 0;
            return false;
        }
    }

    /**
     * Exo 解析不了这个文件（容器类错误）时，临时改用 IJK 播放这一条。
     *
     * <p>为什么是 IJK：它跑的是 FFmpeg 解封装/解码，AVI、RMVB、WMV、MPEG-PS/MPG、FLV 这些
     * Exo2 没有解析器的容器它都认，扩展名缺失或伪装成别的后缀的地址也能靠内容探测识别出来。
     * IJK 本身也在内置播放器列表里，用户随时能用播放器按钮切回去。</p>
     *
     * <p>只改本次播放页的配置（{@code mVodPlayerCfg}），不写 Hawk、不写 {@code mVodInfo.playerCfg}，
     * 所以不会把「你以后都用 IJK」这种偏好固化下来；退出播放页即恢复原设置。</p>
     */
    private boolean autoFallbackToIjk() {
        int code = PlayerError.getCode();
        // 3000 容器损坏 / 3001 清单损坏 / 3002 容器格式不支持 / 3003 清单格式不支持
        if (code != 3000 && code != 3001 && code != 3002 && code != 3003) return false;
        if (TextUtils.isEmpty(mCurrentUrl) || mCurrentUrl.equals(ijkFallbackUrl)) return false;
        int playerType;
        try {
            playerType = mVodPlayerCfg.getInt("pl");
        } catch (Throwable th) {
            return false;
        }
        // 只有 Exo（2）会报容器不支持；IJK/系统播放器报错说明它们的解封装也失败了
        if (playerType != 2) return false;
        // 本地代理地址（proxy:// 已被换成 127.0.0.1/proxy?...）返回的是解析页而不是视频，
        // 换内核一样放不出来，别在这里瞎兜底
        if (isLocalProxyUrl(mCurrentUrl)) return false;
        ijkFallbackUrl = mCurrentUrl;
        autoRetryCount = 0;
        final String url = mCurrentUrl;
        final HashMap<String, String> headers = mCurrentHeaders;
        LOG.i("exo 容器不支持，改用 IJK 重放: " + url);
        // IJK 的错误回调不在主线程，改配置/动播放器都得回主线程做
        if (!isAdded()) return false;
        requireActivity().runOnUiThread(() -> {
            try {
                mVodPlayerCfg.put("pl", 1);
                mController.setPlayerConfig(mVodPlayerCfg);
            } catch (Throwable th) {
                th.printStackTrace();
            }
            ToastUtils.showShort("Exo 认不出这个视频的封装格式，已改用 IJK 播放器");
            // 直接用当前地址重放，不再走一遍 playerContent（网盘源会因此再弹一次扫码窗）
            playUrl(url, headers);
        });
        return true;
    }

    void autoRetryFromLoadFoundVideoUrls() {
        String videoUrl = loadFoundVideoUrls.poll();
        HashMap<String, String> header = loadFoundVideoUrlsHeader.get(videoUrl);
        playUrl(videoUrl, header);
    }

    void initParseLoadFound() {
        loadFoundCount.set(0);
        loadFoundVideoUrls = new LinkedList<String>();
        loadFoundVideoUrlsHeader = new HashMap<String, HashMap<String, String>>();
    }

    public void play(boolean reset) {
        if (mVodInfo == null) return;
        VodInfo.VodSeries vs = mVodInfo.seriesMap.get(mVodInfo.playFlag).get(mVodInfo.playIndex);
        // 同一集同一地址的重复请求合并：详情页自动播放和点选集、或同一处被触发两次时，
        // spider 的 playerContent 会被连着调用两次，网盘源于是弹两个一模一样的扫码窗。
        // reset=true（用户主动重播/重试）不受影响；正常重试在 1.5 秒之后才发生，也不受影响。
        long now = System.currentTimeMillis();
        if (!reset && vs.url != null && vs.url.equals(lastPlayUrl) && now - lastPlayAt < 1500) {
            return;
        }
        lastPlayUrl = vs.url;
        lastPlayAt = now;
        lastParseHasAddress = true;
        lastPlayErrorDetail = "";
        PlayerError.clear();
        EventBus.getDefault().post(new RefreshEvent(RefreshEvent.TYPE_REFRESH, mVodInfo.playIndex));
        EventBus.getDefault().post(new RefreshEvent(RefreshEvent.TYPE_REFRESH_NOTIFY, mVodInfo.name + "&&" + vs.name));
        String playTitleInfo = mVodInfo.name + " " + vs.name;
        setTip("正在获取播放信息", true, false);
        mController.setTitle(playTitleInfo);

        stopParse();
        initParseLoadFound();
        // 换一集/重播：地址变了，允许对新地址重新嗅探一次
        sniffedUrl = null;
        sniffPendingDetail = "";
        if (mVideoView != null) mVideoView.release();
        String subtitleCacheKey = mVodInfo.sourceKey + "-" + mVodInfo.id + "-" + mVodInfo.playFlag + "-" + mVodInfo.playIndex + "-" + vs.name + "-subt";
        String progressKey = mVodInfo.sourceKey + mVodInfo.id + mVodInfo.playFlag + mVodInfo.playIndex + vs.name;
        //重新播放清除现有进度
        if (reset) {
            CacheManager.delete(MD5.string2MD5(progressKey), 0);
            CacheManager.delete(MD5.string2MD5(subtitleCacheKey), 0);
        }
        if (Jianpian.isJpUrl(vs.url)) {//荐片地址特殊判断
            String jp_url = vs.url;
            mController.showParse(false);
            if (vs.url.startsWith("tvbox-xg:")) {
                playUrl(Jianpian.JPUrlDec(jp_url.substring(9)), null);
            } else {
                playUrl(Jianpian.JPUrlDec(jp_url), null);
            }
            return;
        }
        if (Thunder.play(vs.url, new Thunder.ThunderCallback() {
            @Override
            public void status(int code, String info) {
                if (code < 0) {
                    setTip(info, false, true);
                } else {
                    setTip(info, true, false);
                }
            }

            @Override
            public void list(Map<Integer, String> urlMap) {
            }

            @Override
            public void play(String url) {
                playUrl(url, null);
            }
        })) {
            mController.showParse(false);
            return;
        }
        lastPlayFlag = mVodInfo.playFlag;
        lastPlayId = vs.url;
        sourceViewModel.getPlay(sourceKey, mVodInfo.playFlag, progressKey, vs.url, subtitleCacheKey);
    }

    private String playSubtitle;
    /** 本次播放交给爬虫的参数：flag（线路名）+ id（那一集的地址/标识）。
     *  爬虫返回站点根地址、又没有任何异常时，八成就出在这里 —— id 是空的，脚本拼出来的就是 self.host。 */
    private String lastPlayFlag;
    private String lastPlayId;
    private String subtitleCacheKey;
    private String progressKey;
    private String parseFlag;
    private String webUrl;
    private String webUserAgent;
    private HashMap<String, String> webHeaderMap;

    private void initParse(String flag, boolean useParse, String playUrl, final String url) {
        parseFlag = flag;
        // spider 返回 webview:// 表示"用 WebView 打开该页再嗅探"，解包后交给嗅探流程；
        // 否则 WebView 会把 webview:// 当成真实网址去加载，直接失败。
        String webviewUrl = url == null ? "" : url.trim();
        if (webviewUrl.toLowerCase(java.util.Locale.ROOT).startsWith("webview://"))
            webviewUrl = webviewUrl.substring("webview://".length()).trim();
        webUrl = webviewUrl;
        ParseBean parseBean = null;
        mController.showParse(useParse);
        if (useParse) {
            // 先直接抓播放页源码找直链：不开网页、不用第三方解析接口。
            // 很多站的播放页 HTML 里就写着 m3u8（var url= / <source src= / jwplayer 的 file），
            // 一个 GET 就能拿到；拿不到再走解析器，最后才轮到 WebView 嗅探。
            if (pageSourceSniff(this::startDefaultParse)) return;
            startDefaultParse();
            return;
        } else {
            if (playUrl.startsWith("json:")) {
                parseBean = new ParseBean();
                parseBean.setType(1);
                parseBean.setUrl(playUrl.substring(5));
            } else if (playUrl.startsWith("parse:")) {
                String parseRedirect = playUrl.substring(6);
                for (ParseBean pb : ApiConfig.get().getParseBeanList()) {
                    if (pb.getName().equals(parseRedirect)) {
                        parseBean = pb;
                        break;
                    }
                }
            }
            if (parseBean == null) {
                parseBean = new ParseBean();
                parseBean.setType(0);
                parseBean.setUrl(playUrl);
            }
        }
        doParse(parseBean);
    }

    /** 已经试过「页面源码取流」的地址：同一地址只试一次，避免重试时来回打转 */
    private String pageSniffUrl;

    /**
     * 按订阅配置的默认解析器取流。
     *
     * <p>一个解析器都没有时，<b>不能</b>把播放页地址当「解析接口地址」塞进去：
     * {@code doParse} 的 type 0 分支会做 {@code pb.getUrl() + webUrl} 拼接，
     * 塞进去就变成「页面地址 + 页面地址」，加载出来的是站点的错误页/广告页，
     * 用户看到的就是「打开了网页但不是播放页」。type 0 的 url 本来就该留空。</p>
     */
    private void startDefaultParse() {
        ParseBean parseBean = ApiConfig.get().getDefaultParse();
        if (parseBean == null) {
            parseBean = new ParseBean();
            parseBean.setType(0);
            parseBean.setUrl("");
            LOG.i("订阅里没有解析接口，改用网页嗅探: " + webUrl);
        }
        doParse(parseBean);
    }

    /**
     * 直接从播放页源码里找直链（{@link PageSniffer}）。
     *
     * <p>这一步排在所有解析器之前，因为它最便宜也最不打扰：一个 GET，不开网页、
     * 不弹广告、不依赖第三方解析接口是否还活着。命中就直接播，连播放页都不用让用户看。</p>
     *
     * @param onMiss 页面源码里没找到直链时怎么办（走解析器 / 开网页嗅探）
     * @return true 表示已接管（异步：稍后 playUrl 或 onMiss）；false 表示不适用
     */
    private boolean pageSourceSniff(final Runnable onMiss) {
        if (TextUtils.isEmpty(webUrl)) return false;
        if (!webUrl.toLowerCase(java.util.Locale.ROOT).startsWith("http")) return false;
        // 只对「一眼是网页」的地址做：直链/代理地址没有源码可扫
        if (!looksLikeWebPageUrl(webUrl)) return false;
        if (webUrl.equals(pageSniffUrl)) return false;
        pageSniffUrl = webUrl;
        stopParse();
        setTip("正在从页面源码里找播放地址", true, false);
        PageSniffer.sniff(webUrl, webUserAgent, webHeaderMap, new PageSniffer.Callback() {
            @Override
            public void onFound(final String mediaUrl, final HashMap<String, String> headers) {
                if (!isAdded() || mActivity == null || mActivity.isFinishing()) return;
                requireActivity().runOnUiThread(() -> {
                    LOG.i("页面源码命中直链: " + mediaUrl);
                    playUrl(mediaUrl, headers);
                });
            }

            @Override
            public void onNone(final String reason) {
                if (!isAdded() || mActivity == null || mActivity.isFinishing()) return;
                requireActivity().runOnUiThread(() -> {
                    LOG.i("页面源码没找到直链(" + reason + "): " + webUrl);
                    if (onMiss != null) onMiss.run();
                });
            }
        });
        return true;
    }


    JSONObject jsonParse(String input, String json) throws JSONException {
        JSONObject jsonPlayData = new JSONObject(json);
        //小窗版解析方法改到这了  之前那个位置data解析无效
        String url;
        if (jsonPlayData.has("data")) {
            url = jsonPlayData.getJSONObject("data").getString("url");
        } else {
            url = jsonPlayData.getString("url");
        }
        if (url.startsWith("//")) {
            url = "http:" + url;
        }
        if (!url.startsWith("http")) {
            return null;
        }
        JSONObject headers = new JSONObject();
        String ua = jsonPlayData.optString("user-agent", "");
        if (ua.trim().length() > 0) {
            headers.put("User-Agent", " " + ua);
        }
        String referer = jsonPlayData.optString("referer", "");
        if (referer.trim().length() > 0) {
            headers.put("Referer", " " + referer);
        }
        JSONObject taskResult = new JSONObject();
        taskResult.put("header", headers);
        taskResult.put("url", url);
        return taskResult;
    }

    void stopParse() {
        mHandler.removeMessages(100);
        mHandler.removeMessages(MSG_SNIFF_TIMEOUT);
        mHandler.removeMessages(MSG_SNIFF_COLLECT);
        mHandler.removeMessages(MSG_SNIFF_GIVEUP);
        mHandler.removeMessages(MSG_SUPERPARSE_WEB);
        sniffActive = false;
        stopLoadWebView(false);
        OkGo.getInstance().cancelTag("json_jx");
        PageSniffer.cancel();
        try {
            SuperParse.stopJsonJx();
        } catch (Throwable th) {
            th.printStackTrace();
        }
        if (parseThreadPool != null) {
            try {
                parseThreadPool.shutdown();
                parseThreadPool = null;
            } catch (Throwable th) {
                th.printStackTrace();
            }
        }
    }

    ExecutorService parseThreadPool;

    /**
     * 聚合解析：把订阅里所有解析器（type 0 网页嗅探 / type 1 json）一起用。
     * isSuper=true 走 SuperParse：WebView 打开聚合页嗅探的同时，并发请求所有 json 解析器，
     * 谁先出地址用谁。之前没有这条路，只靠单个 jx 的源解析不出来，表现就是"点播放报错，
     * 换哪个播放内核都一样"。
     */
    private void parseMix(ParseBean pb, boolean isSuper) {
        setTip(isSuper ? "正在超级解析" : "正在解析播放地址", true, false);
        if (parseThreadPool == null) parseThreadPool = Executors.newSingleThreadExecutor();
        LinkedHashMap<String, HashMap<String, String>> jxs = new LinkedHashMap<>();
        String extendName = "";
        for (ParseBean p : ApiConfig.get().getParseBeanList()) {
            // 跳过"超级解析"自身，否则会往解析器表里塞一条 type=4 的空记录
            if (p.getType() == 4) continue;
            HashMap<String, String> data = new HashMap<>();
            data.put("url", p.getUrl());
            if (p.getUrl().equals(pb.getUrl())) extendName = p.getName();
            data.put("type", p.getType() + "");
            data.put("ext", p.getExt());
            jxs.put(p.getName(), data);
        }
        final String finalExtendName = extendName;
        final ExecutorService pool = parseThreadPool;
        pool.execute(new Runnable() {
            @Override
            public void run() {
                if (isSuper) {
                    JSONObject rs = SuperParse.parse(jxs, parseFlag + "123", webUrl);
                    if (rs == null || !rs.has("url") || rs.optString("url").isEmpty()) {
                        // 订阅里没有 type=0 的网页解析器时，SuperParse 拼不出可嗅探的聚合页；
                        // 这时退回纯 json 解析器并发，避免"只有 json 解析"的订阅直接判失败。
                        JSONObject res = SuperParse.doJsonJx(webUrl);
                        if (res != null && res.has("url") && !res.optString("url").isEmpty()) {
                            rsJsonJX(res, false);
                        } else {
                            setTip("解析错误，点此查看详情", false, true);
                            showPlaybackErrorDialog("所有解析接口都没有解析出可播地址。\n"
                                    + "常见原因：解析接口失效、站点换了取流方式，或者这个站的播放页需要特定解析器。");
                        }
                        return;
                    }
                    if (rs.has("parse") && rs.optInt("parse", 0) == 1) {
                        if (rs.has("ua")) webUserAgent = rs.optString("ua").trim();
                        // 先只跑 json 解析器：它出结果就完全不用开网页（也不会让用户看到广告）。
                        // 8 秒还没结果才打开 web 解析器聚合页兜底，json 仍在跑，谁先出用谁
                        try {
                            new Thread(() -> {
                                JSONObject res = SuperParse.doJsonJx(webUrl);
                                rsJsonJX(res, true);
                            }, "super-parse-json").start();
                        } catch (Throwable ignored) {
                        }
                        final String mixParseUrl = DefaultConfig.checkReplaceProxy(rs.optString("url", ""));
                        setTip("正在用解析接口解析", true, false);
                        mHandler.removeMessages(MSG_SUPERPARSE_WEB);
                        mHandler.sendMessageDelayed(
                                mHandler.obtainMessage(MSG_SUPERPARSE_WEB, mixParseUrl),
                                SUPERPARSE_WEB_DELAY_MS);
                    } else {
                        rsJsonJX(rs, false);
                    }
                } else {
                    JSONObject rs = ApiConfig.get().jsonExtMix(parseFlag + "111", pb.getUrl(), finalExtendName, jxs, webUrl);
                    if (rs == null || !rs.has("url") || rs.optString("url").isEmpty()) {
                        setTip("解析错误", false, true);
                    } else if (rs.has("parse") && rs.optInt("parse", 0) == 1) {
                        if (rs.has("ua")) webUserAgent = rs.optString("ua").trim();
                        if (!isAdded()) return;
                        requireActivity().runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                String mixParseUrl = DefaultConfig.checkReplaceProxy(rs.optString("url", ""));
                                stopParse();
                                setTip("正在嗅探播放地址", true, false);
                                mHandler.removeMessages(100);
                                mHandler.sendEmptyMessageDelayed(100, 20 * 1000);
                                loadWebView(mixParseUrl);
                            }
                        });
                    } else {
                        rsJsonJX(rs, false);
                    }
                }
            }
        });
    }

    /**
     * 统一的解析结果落地：把 header 拆出来、提示解析来源、交给播放入口。
     */
    private void rsJsonJX(JSONObject rs, boolean isSuper) {
        if (rs == null || !rs.has("url") || rs.optString("url").isEmpty()) return;
        if (isSuper) stopLoadWebView(false);
        HashMap<String, String> headers = null;
        if (rs.has("header")) {
            try {
                JSONObject hds = rs.getJSONObject("header");
                Iterator<String> keys = hds.keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    if (headers == null) headers = new HashMap<>();
                    headers.put(key, hds.getString(key));
                }
            } catch (Throwable th) {
                th.printStackTrace();
            }
        }
        if (rs.has("jxFrom")) {
            final String from = rs.optString("jxFrom");
            if (isAdded())
                requireActivity().runOnUiThread(() -> ToastUtils.showShort("解析来自:" + from));
        }
        playUrl(rs.optString("url", ""), headers);
    }

    private void doParse(ParseBean pb) {
        stopParse();
        initParseLoadFound();
        if (pb.getType() == 4) { // 超级解析：并发跑所有解析器 + WebView 嗅探
            parseMix(pb, true);
        } else if (pb.getType() == 0) {
            setTip("正在嗅探播放地址", true, false);
            mHandler.removeMessages(100);
            mHandler.sendEmptyMessageDelayed(100, 20 * 1000);
            if (pb.getExt() != null) {
                // 解析ext
                try {
                    HashMap<String, String> reqHeaders = new HashMap<>();
                    JSONObject jsonObject = new JSONObject(pb.getExt());
                    if (jsonObject.has("header")) {
                        JSONObject headerJson = jsonObject.optJSONObject("header");
                        Iterator<String> keys = headerJson.keys();
                        while (keys.hasNext()) {
                            String key = keys.next();
                            if (key.equalsIgnoreCase("user-agent")) {
                                webUserAgent = headerJson.getString(key).trim();
                            } else {
                                reqHeaders.put(key, headerJson.optString(key, ""));
                            }
                        }
                        if (reqHeaders.size() > 0) webHeaderMap = reqHeaders;
                    }
                } catch (Throwable e) {
                    e.printStackTrace();
                }
            }
            loadWebView(pb.getUrl() + webUrl);

        } else if (pb.getType() == 1) { // json 解析
            setTip("正在解析播放地址", true, false);
            // 解析ext
            HttpHeaders reqHeaders = new HttpHeaders();
            try {
                JSONObject jsonObject = new JSONObject(pb.getExt());
                if (jsonObject.has("header")) {
                    JSONObject headerJson = jsonObject.optJSONObject("header");
                    Iterator<String> keys = headerJson.keys();
                    while (keys.hasNext()) {
                        String key = keys.next();
                        reqHeaders.put(key, headerJson.optString(key, ""));
                    }
                }
            } catch (Throwable e) {
                e.printStackTrace();
            }
            OkGo.<String>get(pb.getUrl() + encodeUrl(webUrl))
                    .tag("json_jx")
                    .headers(reqHeaders)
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
                                JSONObject rs = jsonParse(webUrl, json);
                                HashMap<String, String> headers = null;
                                if (rs.has("header")) {
                                    try {
                                        JSONObject hds = rs.getJSONObject("header");
                                        Iterator<String> keys = hds.keys();
                                        while (keys.hasNext()) {
                                            String key = keys.next();
                                            if (headers == null) {
                                                headers = new HashMap<>();
                                            }
                                            headers.put(key, hds.getString(key));
                                        }
                                    } catch (Throwable th) {

                                    }
                                }
                                playUrl(rs.getString("url"), headers);
                            } catch (Throwable e) {
                                e.printStackTrace();
                                errorWithRetry("解析错误", false, false);
//                                setTip("解析错误", false, true);
                            }
                        }

                        @Override
                        public void onError(Response<String> response) {
                            super.onError(response);
                            errorWithRetry("解析错误", false, false);
//                            setTip("解析错误", false, true);
                        }
                    });
        } else if (pb.getType() == 2) { // json 扩展
            setTip("正在解析播放地址", true, false);
            parseThreadPool = Executors.newSingleThreadExecutor();
            LinkedHashMap<String, String> jxs = new LinkedHashMap<>();
            for (ParseBean p : ApiConfig.get().getParseBeanList()) {
                if (p.getType() == 1) {
                    jxs.put(p.getName(), p.mixUrl());
                }
            }
            parseThreadPool.execute(new Runnable() {
                @Override
                public void run() {
                    JSONObject rs = ApiConfig.get().jsonExt(pb.getUrl(), jxs, webUrl);
                    if (rs == null || !rs.has("url") || rs.optString("url").isEmpty()) {
//                        errorWithRetry("解析错误", false);
                        setTip("解析错误", false, true);
                    } else {
                        HashMap<String, String> headers = null;
                        if (rs.has("header")) {
                            try {
                                JSONObject hds = rs.getJSONObject("header");
                                Iterator<String> keys = hds.keys();
                                while (keys.hasNext()) {
                                    String key = keys.next();
                                    if (headers == null) {
                                        headers = new HashMap<>();
                                    }
                                    headers.put(key, hds.getString(key));
                                }
                            } catch (Throwable th) {

                            }
                        }
                        if (rs.has("jxFrom")) {
                            ToastUtils.showShort("解析来自:" + rs.optString("jxFrom"));
                        }
                        boolean parseWV = rs.optInt("parse", 0) == 1;
                        if (parseWV) {
                            String wvUrl = DefaultConfig.checkReplaceProxy(rs.optString("url", ""));
                            loadUrl(wvUrl);
                        } else {
                            playUrl(rs.optString("url", ""), headers);
                        }
                    }
                }
            });
        } else if (pb.getType() == 3) { // json 聚合
            setTip("正在解析播放地址", true, false);
            parseThreadPool = Executors.newSingleThreadExecutor();
            LinkedHashMap<String, HashMap<String, String>> jxs = new LinkedHashMap<>();
            String extendName = "";
            for (ParseBean p : ApiConfig.get().getParseBeanList()) {
                HashMap data = new HashMap<String, String>();
                data.put("url", p.getUrl());
                if (p.getUrl().equals(pb.getUrl())) {
                    extendName = p.getName();
                }
                data.put("type", p.getType() + "");
                data.put("ext", p.getExt());
                jxs.put(p.getName(), data);
            }
            String finalExtendName = extendName;
            parseThreadPool.execute(new Runnable() {
                @Override
                public void run() {
                    JSONObject rs = ApiConfig.get().jsonExtMix(parseFlag + "111", pb.getUrl(), finalExtendName, jxs, webUrl);
                    if (rs == null || !rs.has("url") || rs.optString("url").isEmpty()) {
//                        errorWithRetry("解析错误", false);
                        setTip("解析错误", false, true);
                    } else {
                        if (rs.has("parse") && rs.optInt("parse", 0) == 1) {
                            if (rs.has("ua")) {
                                webUserAgent = rs.optString("ua").trim();
                            }
                            if (!isAdded()) return;
                            requireActivity().runOnUiThread(new Runnable() {
                                @Override
                                public void run() {
                                    String mixParseUrl = DefaultConfig.checkReplaceProxy(rs.optString("url", ""));
                                    stopParse();
                                    setTip("正在嗅探播放地址", true, false);
                                    mHandler.removeMessages(100);
                                    mHandler.sendEmptyMessageDelayed(100, 20 * 1000);
                                    loadWebView(mixParseUrl);
                                }
                            });
                        } else {
                            HashMap<String, String> headers = null;
                            if (rs.has("header")) {
                                try {
                                    JSONObject hds = rs.getJSONObject("header");
                                    Iterator<String> keys = hds.keys();
                                    while (keys.hasNext()) {
                                        String key = keys.next();
                                        if (headers == null) {
                                            headers = new HashMap<>();
                                        }
                                        headers.put(key, hds.getString(key));
                                    }
                                } catch (Throwable th) {
                                    th.printStackTrace();
                                }
                            }
                            if (rs.has("jxFrom")) {
                                ToastUtils.showShort("解析来自:" + rs.optString("jxFrom"));
                            }
                            playUrl(rs.optString("url", ""), headers);
                        }
                    }
                }
            });
        }
    }

    private String encodeUrl(String url) {
        try {
            return URLEncoder.encode(url, "UTF-8");
        } catch (Exception e) {
            return url;
        }
    }

    private WebView mSysWebView;
    private final Map<String, Boolean> loadedUrls = new HashMap<>();
    private LinkedList<String> loadFoundVideoUrls = new LinkedList<>();
    private HashMap<String, HashMap<String, String>> loadFoundVideoUrlsHeader = new HashMap<>();
    private final AtomicInteger loadFoundCount = new AtomicInteger(0);

    void loadWebView(String url) {
        if (mSysWebView == null) {
            mSysWebView = new MyWebView(mContext);
            configWebViewSys(mSysWebView);
            loadUrl(url);
        } else {
            loadUrl(url);
        }
    }

    void loadUrl(String url) {
        if (!isAdded()) return;
        requireActivity().runOnUiThread(() -> {
            if (mSysWebView != null) {
                mSysWebView.stopLoading();
                if (webUserAgent != null) {
                    mSysWebView.getSettings().setUserAgentString(webUserAgent);
                }
                if (sniffActive) {
                    // 嗅探页面时不能屏蔽图片：有些播放器要等图片/资源加载完才初始化播放，
                    // 图片被挡掉就永远不触发视频请求（这是「页面加载完成却一个媒体请求都没有」的常见原因）
                    mSysWebView.getSettings().setBlockNetworkImage(false);
                    mSysWebView.getSettings().setLoadsImagesAutomatically(true);
                    mSysWebView.getSettings().setJavaScriptCanOpenWindowsAutomatically(true);
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                        mSysWebView.getSettings().setMixedContentMode(
                                android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
                    }
                    // 视频托管站的播放器常嵌在 iframe 里，需要第三方 Cookie
                    CookieManager.getInstance().setAcceptCookie(true);
                    CookieManager.getInstance().setAcceptThirdPartyCookies(mSysWebView, true);
                }
                //mSysWebView.clearCache(true);
                if (webHeaderMap != null) {
                    mSysWebView.loadUrl(url, webHeaderMap);
                } else {
                    mSysWebView.loadUrl(url);
                }
            }
        });
    }

    void stopLoadWebView(boolean destroy) {
        if (mActivity == null || !isAdded()) return;
        requireActivity().runOnUiThread(() -> {

            if (mSysWebView != null) {
                mSysWebView.stopLoading();
                mSysWebView.loadUrl("about:blank");
                if (destroy) {
//                        mSysWebView.clearCache(true);
                    mSysWebView.removeAllViews();
                    mSysWebView.destroy();
                    mSysWebView = null;
                }
            }
        });
    }

    public String getFinalUrl(){
        return TextUtils.isEmpty(mCurrentUrl) || !RegexUtils.isURL(mCurrentUrl) ?"":mCurrentUrl;
    }

    /**
     * 用第三方播放器播放当前集数(详情页"外部播放"按钮调用)
     * @param playerType 第三方播放器类型(10=MX 11=Reex 12=Kodi 13=附近TVBox 14=VLC)
     */
    public void playExternal(int playerType) {
        if (mVodInfo == null || mVodInfo.seriesMap.get(mVodInfo.playFlag) == null
                || mVodInfo.seriesMap.get(mVodInfo.playFlag).size() <= mVodInfo.playIndex) {
            ToastUtils.showShort("暂无可播放的集数");
            return;
        }
        // 优先使用已解析好的最终地址(预览正在播放时即为当前集的可播放地址)
        String url = getFinalUrl();
        if (TextUtils.isEmpty(url)) {
            // 预览未加载时, 退而使用当前集原始地址(直链源可直接播, 解析源需先播放预览)
            try {
                url = mVodInfo.seriesMap.get(mVodInfo.playFlag).get(mVodInfo.playIndex).url;
            } catch (Throwable th) { }
        }
        if (TextUtils.isEmpty(url)) {
            ToastUtils.showShort("请先播放预览后再用外部播放器");
            return;
        }
        VodInfo.VodSeries vs = mVodInfo.seriesMap.get(mVodInfo.playFlag).get(mVodInfo.playIndex);
        String playTitle = mVodInfo.name + " " + vs.name;
        long progress = getSavedProgress(progressKey);
        boolean ok = PlayerHelper.runExternalPlayer(playerType, requireActivity(), url, playTitle, playSubtitle, webHeaderMap, progress);
        ToastUtils.showShort(ok ? "已调用 " + PlayerHelper.getPlayerName(playerType) : "调用失败, 请确认已安装 " + PlayerHelper.getPlayerName(playerType));
    }

    /**
     * 用设置里指定的外部播放器（包名）播放当前集数（详情页「外部播放」按钮调用）。
     * 指定为空时退回到 {@link #playExternal(int)} 的系统选择器。
     */
    public void playExternalByPackage(String packageName) {
        if (TextUtils.isEmpty(packageName)) {
            playExternal(0);
            return;
        }
        if (mVodInfo == null || mVodInfo.seriesMap.get(mVodInfo.playFlag) == null
                || mVodInfo.seriesMap.get(mVodInfo.playFlag).size() <= mVodInfo.playIndex) {
            ToastUtils.showShort("暂无可播放的集数");
            return;
        }
        // 优先使用已解析好的最终地址(预览正在播放时即为当前集的可播放地址)
        String url = getFinalUrl();
        if (TextUtils.isEmpty(url)) {
            // 预览未加载时, 退而使用当前集原始地址(直链源可直接播, 解析源需先播放预览)
            try {
                url = mVodInfo.seriesMap.get(mVodInfo.playFlag).get(mVodInfo.playIndex).url;
            } catch (Throwable th) {
            }
        }
        if (TextUtils.isEmpty(url)) {
            ToastUtils.showShort("请先播放预览后再用外部播放器");
            return;
        }
        VodInfo.VodSeries vs = mVodInfo.seriesMap.get(mVodInfo.playFlag).get(mVodInfo.playIndex);
        String playTitle = mVodInfo.name + " " + vs.name;
        long progress = getSavedProgress(progressKey);
        String label = ExternalPlayerHelper.displayName(packageName, Hawk.get(HawkConfig.EXTERNAL_PLAYER_LABEL, ""));
        String status = ExternalPlayerHelper.open(requireActivity(), packageName, url, playTitle,
                playSubtitle, webHeaderMap, progress);
        ToastUtils.showShort(externalStatusMessage(status, label));
    }

    boolean checkVideoFormat(String url) {
        try {
            // 订阅规则里写了 regex/exclude 的，先按规则认（比看扩展名准，也能认出没有扩展名的流地址）。
            // 顺序与 Fongmi 的 Sniffer.isVideoFormat 一致：exclude 命中即否，regex 命中即是，都没命中再走默认判断
            SniffRule rule = sniffRule != null ? sniffRule : sniffRuleFor(webUrl);
            if (rule != null) {
                for (String one : rule.getExclude()) {
                    if (!TextUtils.isEmpty(one) && url.contains(one)) return false;
                }
                if (rule.matchesMediaUrl(url)) return true;
            }
            if (url.contains("url=http") || url.contains(".html")) {
                return false;
            }
            if (sourceBean.getType() == 3) {
                Spider sp = ApiConfig.get().getCSP(sourceBean);
                if (sp != null && sp.manualVideoCheck()) {
                    return sp.isVideoFormat(url);
                }
            }
            return VideoParseRuler.checkIsVideoForParse(webUrl, url);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 打开投屏设备选择弹窗(顶部栏投屏按钮与详情页外部操作栏投屏按钮共用)。
     */
    public void openCast() {
        String url = getFinalUrl();
        if (TextUtils.isEmpty(url)) {
            ToastUtils.showShort("暂无可投屏的播放地址，请先播放");
            return;
        }
        String title = "";
        try {
            String vsName = mVodInfo.seriesMap.get(mVodInfo.playFlag).get(mVodInfo.playIndex).name;
            title = mVodInfo.name + " " + vsName;
        } catch (Throwable e) {
            title = mVodInfo != null ? mVodInfo.name : "TVBox";
        }
        long position = 0;
        try {
            if (mVideoView != null) position = mVideoView.getCurrentPosition();
        } catch (Throwable ignore) {
        }
        new XPopup.Builder(mActivity).asCustom(new CastDialog(mActivity, url, title, position)).show();
    }

    class MyWebView extends WebView {
        public MyWebView(@NonNull Context context) {
            super(context);
        }

        @Override
        public void setOverScrollMode(int mode) {
            super.setOverScrollMode(mode);
            if (mContext instanceof Activity)
                AutoSize.autoConvertDensityOfCustomAdapt((Activity) mContext, PlayFragment.this);
        }

        @Override
        public boolean dispatchKeyEvent(KeyEvent event) {
            return false;
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void configWebViewSys(WebView webView) {
        if (webView == null) {
            return;
        }
        ViewGroup.LayoutParams layoutParams = Hawk.get(HawkConfig.DEBUG_OPEN, false)
                ? new ViewGroup.LayoutParams(800, 400) :
                new ViewGroup.LayoutParams(1, 1);
        webView.setFocusable(false);
        webView.setFocusableInTouchMode(false);
        webView.clearFocus();
        webView.setOverScrollMode(View.OVER_SCROLL_ALWAYS);
        requireActivity().addContentView(webView, layoutParams);
        /* 添加webView配置 */
        final WebSettings settings = webView.getSettings();
        settings.setNeedInitialFocus(false);
        settings.setAllowContentAccess(true);
        settings.setAllowFileAccess(true);
        settings.setAllowUniversalAccessFromFileURLs(true);
        settings.setAllowFileAccessFromFileURLs(true);
        settings.setDatabaseEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setJavaScriptEnabled(true);
        // 播放页的播放器经常 window.open / 嵌 iframe，放开这些限制成功率高得多
        settings.setJavaScriptCanOpenWindowsAutomatically(true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            settings.setMixedContentMode(android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
            CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true);
        }
        CookieManager.getInstance().setAcceptCookie(true);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1) {
            settings.setMediaPlaybackRequiresUserGesture(false);
        }
        if (Hawk.get(HawkConfig.DEBUG_OPEN, false)) {
            settings.setBlockNetworkImage(false);
        } else {
            settings.setBlockNetworkImage(true);
        }
        settings.setUseWideViewPort(true);
        settings.setDomStorageEnabled(true);
        settings.setJavaScriptCanOpenWindowsAutomatically(true);
        settings.setSupportMultipleWindows(false);
        settings.setLoadWithOverviewMode(true);
        settings.setBuiltInZoomControls(true);
        settings.setSupportZoom(false);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        }
//        settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        /* 添加webView配置 */
        //设置编码
        settings.setDefaultTextEncodingName("utf-8");
        settings.setUserAgentString(webView.getSettings().getUserAgentString());
//         settings.setUserAgentString(ANDROID_UA);

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onConsoleMessage(ConsoleMessage consoleMessage) {
                return false;
            }

            @Override
            public boolean onJsAlert(WebView view, String url, String message, JsResult result) {
                return true;
            }

            @Override
            public boolean onJsConfirm(WebView view, String url, String message, JsResult result) {
                return true;
            }

            @Override
            public boolean onJsPrompt(WebView view, String url, String message, String defaultValue, JsPromptResult result) {
                return true;
            }
        });
        SysWebClient mSysWebClient = new SysWebClient();
        webView.setWebViewClient(mSysWebClient);
        webView.setBackgroundColor(Color.BLACK);
    }

    private class SysWebClient extends WebViewClient {

        @SuppressLint("WebViewClientOnReceivedSslError")
        @Override
        public void onReceivedSslError(WebView webView, SslErrorHandler sslErrorHandler, SslError sslError) {
            sslErrorHandler.proceed();
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            return false;
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, String url) {
            return false;
        }

        @Override
        public void onPageStarted(WebView view, String url, Bitmap favicon) {
            super.onPageStarted(view, url, favicon);
        }

        @Override
        public void onReceivedError(WebView view, int errorCode, String description, String failingUrl) {
            super.onReceivedError(view, errorCode, description, failingUrl);
            if (!sniffActive) return;
            sniffPageError = "页面加载失败：" + description;
            LOG.i("嗅探页面加载失败: " + description + " " + failingUrl);
        }

        @Override
        @TargetApi(Build.VERSION_CODES.M)
        public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
            super.onReceivedError(view, request, error);
            if (!sniffActive || request == null || !request.isForMainFrame()) return;
            sniffPageError = "页面加载失败：" + (error == null ? "" : error.getDescription());
        }

        @Override
        @TargetApi(Build.VERSION_CODES.M)
        public void onReceivedHttpError(WebView view, WebResourceRequest request,
                                        WebResourceResponse errorResponse) {
            super.onReceivedHttpError(view, request, errorResponse);
            if (!sniffActive || request == null || !request.isForMainFrame()) return;
            sniffPageError = "页面返回 HTTP " + (errorResponse == null ? "" : errorResponse.getStatusCode());
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            super.onPageFinished(view, url);
            // 嗅探期间：页面加载完不代表视频开始加载。这里只读 video 的当前地址
            // （hls.js/jwplayer 会把真实源挂在它上面），绝不替用户点任何东西——
            // 播放按钮位置千奇百怪，模拟点击经常点错（点广告、点暂停、跳页），只能由用户自己点
            if (sniffActive) {
                sniffPageLoaded = true;
                mHandler.removeMessages(MSG_SNIFF_COLLECT);
                mHandler.sendEmptyMessageDelayed(MSG_SNIFF_COLLECT, 3_000L);
                mHandler.sendEmptyMessageDelayed(MSG_SNIFF_COLLECT, 6_500L);
                mHandler.sendEmptyMessageDelayed(MSG_SNIFF_COLLECT, 11_000L);
                sniffPageGen++;
            }
            LOG.i("onPageFinished url:" + url);
        }

        WebResourceResponse checkIsVideo(String url, HashMap<String, String> headers) {
            if (url.endsWith("/favicon.ico")) {
                if (url.startsWith("http://127.0.0.1")) {
                    return new WebResourceResponse("image/x-icon", "UTF-8", null);
                }
                return null;
            }

            if (sniffActive) sniffInterceptCount++;
            boolean isFilter = VideoParseRuler.isFilter(webUrl, url);
            if (isFilter) {
                if (sniffActive) sniffFilterCount++;
                LOG.i("shouldInterceptLoadRequest filter:" + url);
                return null;
            }

            boolean ad;
            if (!loadedUrls.containsKey(url)) {
                ad = AdBlocker.isAd(url);
                loadedUrls.put(url, ad);
            } else {
                ad = Boolean.TRUE.equals(loadedUrls.get(url));
            }

            if (ad && sniffActive) sniffAdCount++;
            if (!ad) {
                if (checkVideoFormat(url)) {
                    loadFoundVideoUrls.add(url);
                    loadFoundVideoUrlsHeader.put(url, headers);
                    LOG.i("loadFoundVideoUrl:" + url);
                    if (loadFoundCount.incrementAndGet() == 1) {
                        url = loadFoundVideoUrls.poll();
                        mHandler.removeMessages(100);
                        // 嗅探成功：撤掉超时，否则 20 秒后会把已经开始的播放打断
                        mHandler.removeMessages(MSG_SNIFF_TIMEOUT);
                        mHandler.removeMessages(MSG_SNIFF_COLLECT);
                        mHandler.removeMessages(MSG_SNIFF_GIVEUP);
                        sniffActive = false;
                        hideSniffWindow();
                        String cookie = CookieManager.getInstance().getCookie(url);
                        if (!TextUtils.isEmpty(cookie))
                            headers.put("Cookie", " " + cookie);//携带cookie
                        playUrl(url, headers);
                        stopLoadWebView(false);
                    }
                } else if (sniffActive) {
                    // 像媒体却没被判定成可播：多半是 .ts/.m4s 分片（页面用 hls.js 拼流），
                    // 记下来，嗅探失败时能说明「只看到分片、没看到清单」
                    noteSniffSuspect(url);
                }
            }

            return ad || loadFoundCount.get() > 0 ?
                    AdBlocker.createEmptyResource() :
                    null;
        }

        @Nullable
        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, String url) {
//            WebResourceResponse response = checkIsVideo(url, new HashMap<>());
            return null;
        }

        @Nullable
        @Override
        @TargetApi(Build.VERSION_CODES.LOLLIPOP)
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            String url = request.getUrl().toString();
            LOG.i("shouldInterceptRequest url:" + url);
            HashMap<String, String> webHeaders = new HashMap<>();
            Map<String, String> hds = request.getRequestHeaders();
            if (hds != null && hds.keySet().size() > 0) {
                for (String k : hds.keySet()) {
                    if (k.equalsIgnoreCase("user-agent")
                            || k.equalsIgnoreCase("referer")
                            || k.equalsIgnoreCase("origin")) {
                        webHeaders.put(k, " " + hds.get(k));
                    }
                }
            }
            return checkIsVideo(url, webHeaders);
        }

        @Override
        public void onLoadResource(WebView webView, String url) {
            super.onLoadResource(webView, url);
        }
    }

    public MyVideoView getPlayer() {
        return mVideoView;
    }
    public VodController getController() {
        return mController;
    }

}
