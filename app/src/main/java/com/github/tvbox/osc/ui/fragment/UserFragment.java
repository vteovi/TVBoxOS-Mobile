package com.github.tvbox.osc.ui.fragment;

import android.content.Intent;
import android.content.res.Configuration;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.View;
import android.view.animation.BounceInterpolator;
import android.widget.LinearLayout;

import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import androidx.recyclerview.widget.StaggeredGridLayoutManager;

import com.blankj.utilcode.util.ToastUtils;
import com.chad.library.adapter.base.BaseQuickAdapter;
import com.github.tvbox.osc.R;
import com.github.tvbox.osc.api.ApiConfig;
import com.github.tvbox.osc.base.BaseLazyFragment;
import com.github.tvbox.osc.bean.Movie;
import com.github.tvbox.osc.bean.VodInfo;
import com.github.tvbox.osc.cache.RoomDataManger;
import com.github.tvbox.osc.event.ServerEvent;
import com.github.tvbox.osc.ui.activity.CollectActivity;
import com.github.tvbox.osc.ui.activity.DetailActivity;
import com.github.tvbox.osc.ui.activity.FastSearchActivity;
import com.github.tvbox.osc.ui.activity.HistoryActivity;
import com.github.tvbox.osc.ui.activity.LiveActivity;

import com.github.tvbox.osc.ui.activity.SettingActivity;
import com.github.tvbox.osc.ui.adapter.GridAdapter;
import com.github.tvbox.osc.util.FastClickCheckUtil;
import com.github.tvbox.osc.util.HawkConfig;
import com.github.tvbox.osc.util.PosterStyleHelper;
import com.github.tvbox.osc.util.UA;
import com.github.tvbox.osc.util.Utils;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.lzy.okgo.OkGo;
import com.lzy.okgo.callback.AbsCallback;
import com.lzy.okgo.model.Response;
import com.orhanobut.hawk.Hawk;
import com.owen.tvrecyclerview.widget.TvRecyclerView;
import com.owen.tvrecyclerview.widget.V7GridLayoutManager;
import com.owen.tvrecyclerview.widget.V7LinearLayoutManager;

import org.greenrobot.eventbus.EventBus;
import org.greenrobot.eventbus.Subscribe;
import org.greenrobot.eventbus.ThreadMode;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;

/**
 * @author pj567
 * @date :2021/3/9
 * @description:
 */
public class UserFragment extends BaseLazyFragment {

    private GridAdapter homeHotVodAdapter;
    /** 建 LayoutManager 时的海报样式版本；和当前不一致说明样式变过，可见时要重排 */
    private int mStyleGen = -1;
    private List<Movie.Video> homeSourceRec;
    private int lastHomeRec = -1;
    RecyclerView tvHotList1;

    public static UserFragment newInstance(List<Movie.Video> recVod) {
        return new UserFragment().setArguments(recVod);
    }

    public UserFragment setArguments(List<Movie.Video> recVod) {
        this.homeSourceRec = recVod;
        return this;
    }

    @Override
    protected void onFragmentResume() {
        super.onFragmentResume();

        // 海报样式变过（首页点视图切换时本分栏可能不可见）：变成可见时按新样式重建并重绑一次
        if (homeHotVodAdapter != null && mStyleGen != PosterStyleHelper.styleGeneration()) {
            refreshPosterStyle();
        } else {
            // 列数与布局类型都跟着「海报样式」走：竖向/瀑布流列多，横向列少
            applyPosterLayout();
        }

        // 设置里切换了主页内容模式时，重新加载
        int curHomeRec = Hawk.get(HawkConfig.HOME_REC, 0);
        if (lastHomeRec != -1 && lastHomeRec != curHomeRec && homeHotVodAdapter != null) {
            initHomeHotVod(homeHotVodAdapter);
        }
        lastHomeRec = curHomeRec;
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        // 横竖屏切换后屏宽变了，列数要重算
        applyPosterLayout();
    }

    /**
     * 按当前海报样式重建网格。
     *
     * <p>瀑布流必须用 StaggeredGridLayoutManager（每张卡片高度不同），并且不能 setHasFixedSize，
     * 否则图片加载完高度不会重新测量，行与行之间会出现大片空隙。
     * 列数统一由 {@link Utils#getPosterSpanCount} 按「样式 + 海报尺寸」算：
     * 竖向/瀑布流列多，横向列少。
     */
    private void applyPosterLayout() {
        if (tvHotList1 == null) return;
        int spanCount = Math.max(1, Utils.getPosterSpanCount(this.mContext));
        boolean waterfall = PosterStyleHelper.isWaterfall();
        RecyclerView.LayoutManager current = tvHotList1.getLayoutManager();
        // 已经是目标布局就别重建：重建会丢滚动位置，Tab 来回切时也会白重排一次
        boolean matched;
        if (waterfall) {
            matched = current instanceof StaggeredGridLayoutManager
                    && ((StaggeredGridLayoutManager) current).getSpanCount() == spanCount;
        } else {
            matched = current instanceof GridLayoutManager
                    && ((GridLayoutManager) current).getSpanCount() == spanCount;
        }
        if (!matched) {
            tvHotList1.setHasFixedSize(!waterfall);
            if (waterfall) {
                tvHotList1.setLayoutManager(new StaggeredGridLayoutManager(spanCount,
                        StaggeredGridLayoutManager.VERTICAL));
            } else {
                tvHotList1.setLayoutManager(new GridLayoutManager(this.mContext, spanCount));
            }
        }
        mStyleGen = PosterStyleHelper.styleGeneration();
    }

    /**
     * 首页点「视图切换」或设置里改了海报样式后调用：
     * 立刻按新样式重建网格并重绑数据，同时尽量保持当前的滚动位置。
     */
    public void refreshPosterStyle() {
        if (tvHotList1 == null) return;
        int firstVisible = 0;
        RecyclerView.LayoutManager old = tvHotList1.getLayoutManager();
        if (old instanceof LinearLayoutManager) {
            firstVisible = Math.max(0, ((LinearLayoutManager) old).findFirstVisibleItemPosition());
        }
        applyPosterLayout();
        if (homeHotVodAdapter != null) homeHotVodAdapter.notifyDataSetChanged();
        if (firstVisible > 0) {
            RecyclerView.LayoutManager now = tvHotList1.getLayoutManager();
            if (now instanceof LinearLayoutManager) {
                ((LinearLayoutManager) now).scrollToPositionWithOffset(firstVisible, 0);
            }
        }
    }

    @Override
    protected int getLayoutResID() {
        return R.layout.fragment_user;
    }

    @Override
    protected void init() {
        tvHotList1 = findViewById(R.id.tvHotList1);
        findViewById(R.id.btn_live).setOnClickListener(view -> jumpActivity(LiveActivity.class));
        homeHotVodAdapter = new GridAdapter();
        homeHotVodAdapter.setOnItemClickListener(new BaseQuickAdapter.OnItemClickListener() {
            @Override
            public void onItemClick(BaseQuickAdapter adapter, View view, int position) {
                if (ApiConfig.get().getSourceBeanList().isEmpty()){
                    ToastUtils.showShort("暂无订阅");
                    return;
                }
                Movie.Video vod = ((Movie.Video) adapter.getItem(position));
                Bundle bundle = new Bundle();
                // 站点推荐的卡片只有片名/封面，id 不一定能取到详情；
                // 统一把 title 传下去，详情取不到时详情页会用片名兜底去聚合搜索
                bundle.putString("title", vod.name);
                if (!TextUtils.isEmpty(vod.id) && !vod.id.startsWith("msearch:")) {
                    bundle.putString("id", vod.id);
                    bundle.putString("sourceKey", vod.sourceKey);
                    jumpActivity(DetailActivity.class, bundle);
                } else {
                    jumpActivity(FastSearchActivity.class, bundle);
                }
            }
        });

        homeHotVodAdapter.setOnItemLongClickListener(new BaseQuickAdapter.OnItemLongClickListener() {
            @Override
            public boolean onItemLongClick(BaseQuickAdapter adapter, View view, int position) {
                if (ApiConfig.get().getSourceBeanList().isEmpty()) return true;
                Movie.Video vod = ((Movie.Video) adapter.getItem(position));
                Bundle bundle = new Bundle();
                bundle.putString("title", vod.name);
                jumpActivity(FastSearchActivity.class, bundle);
                return true;
            }
        });

        // 切换样式时整排卡片会同时重排，item 动画会让「换列数」看起来一顿一顿的
        tvHotList1.setItemAnimator(null);
        tvHotList1.setAdapter(homeHotVodAdapter);
        // 空态/失败态可点击重试：原来 onReload 是空实现，加载失败只能杀掉重进
        setLoadSir2(tvHotList1, new com.kingja.loadsir.callback.Callback.OnReloadListener() {
            @Override
            public void onReload(View v) {
                showLoading();
                initHomeHotVod(homeHotVodAdapter);
            }
        });
        initHomeHotVod(homeHotVodAdapter);
    }

    public void setHomeSourceRec(List<Movie.Video> rec) {
        this.homeSourceRec = rec;
    }

    public void refreshHomeRec() {
        if (homeHotVodAdapter != null) {
            initHomeHotVod(homeHotVodAdapter);
        }
    }

    private void initHomeHotVod(GridAdapter adapter) {
        if (Hawk.get(HawkConfig.HOME_REC, 0) == 1) {
            if (homeSourceRec != null && homeSourceRec.size() > 0) {
                showSuccess();
                adapter.setNewData(homeSourceRec);
            }else {
                showEmpty();
            }
            return;
        }
        try {
            Calendar cal = Calendar.getInstance();
            int year = cal.get(Calendar.YEAR);
            int month = cal.get(Calendar.MONTH) + 1;
            int day = cal.get(Calendar.DATE);
            String today = String.format("%d%d%d", year, month, day);
            String requestDay = Hawk.get("home_hot_day", "");
            if (requestDay.equals(today)) {
                String json = Hawk.get("home_hot", "");
                if (!json.isEmpty()) {
                    ArrayList<Movie.Video> hotMovies = loadHots(json);
                    if (hotMovies != null && hotMovies.size() > 0) {
                        showSuccess();
                        adapter.setNewData(hotMovies);
                        return;
                    }
                }
            }
            String doubanUrl = "https://movie.douban.com/j/new_search_subjects?sort=U&range=0,10&tags=&playable=1&start=0&year_range=" + year + "," + year;
            OkGo.<String>get(doubanUrl)
                    .headers("User-Agent", UA.randomOne())
                    .execute(new AbsCallback<String>() {
                        @Override
                        public void onSuccess(Response<String> response) {
                            String netJson = response.body();
                            Hawk.put("home_hot_day", today);
                            Hawk.put("home_hot", netJson);
                            mActivity.runOnUiThread(new Runnable() {
                                @Override
                                public void run() {
                                    ArrayList<Movie.Video> videos = loadHots(netJson);
                                    if (videos.size()>0){
                                        showSuccess();
                                        adapter.setNewData(videos);
                                    }else {
                                        showEmpty();
                                    }
                                }
                            });
                        }

                        @Override
                        public void onError(Response<String> response) {
                            super.onError(response);
                            // 请求失败时原来什么都不做，页面会一直停在加载态（看起来就是一片空白）。
                            // 有当日缓存就先用缓存，没有就切空态，空态点击可重试。
                            String cached = Hawk.get("home_hot", "");
                            ArrayList<Movie.Video> cachedVideos = cached.isEmpty() ? null : loadHots(cached);
                            if (cachedVideos != null && cachedVideos.size() > 0) {
                                showSuccess();
                                adapter.setNewData(cachedVideos);
                            } else {
                                showEmpty();
                            }
                        }

                        @Override
                        public String convertResponse(okhttp3.Response response) throws Throwable {
                            return response.body().string();
                        }
                    });
        } catch (Throwable th) {
            th.printStackTrace();
            if (adapter.getData().isEmpty()){
                showEmpty();
            }
        }
    }

    private ArrayList<Movie.Video> loadHots(String json) {
        ArrayList<Movie.Video> result = new ArrayList<>();
        try {
            JsonObject infoJson = new Gson().fromJson(json, JsonObject.class);
            JsonArray array = infoJson.getAsJsonArray("data");
            for (JsonElement ele : array) {
                JsonObject obj = (JsonObject) ele;
                Movie.Video vod = new Movie.Video();
                vod.name = obj.get("title").getAsString();
                vod.note = obj.get("rate").getAsString();
                if (!vod.note.isEmpty()) vod.note += " 分";
                vod.pic = obj.get("cover").getAsString() + "@Referer=https://movie.douban.com/@User-Agent=" + UA.random();
                result.add(vod);
            }
        } catch (Throwable th) {

        }
        return result;
    }
}
