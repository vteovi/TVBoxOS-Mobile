package com.github.tvbox.osc.util;

/**
 * @author pj567
 * @date :2020/12/23
 * @description:
 */
public class HawkConfig {
    public static final String API_URL = "api_url";
    public static final String LIVE_URL = "live_url";
    public static final String EPG_URL = "epg_url";
    public static final String SHOW_PREVIEW = "show_preview";
    public static final String SUBSCRIPTIONS = "api_history";
    /** 上一次订阅检测结果（JSON 字符串，元素含 url/state/ok/detail） */
    public static final String SUBSCRIPTIONS_CHECK = "api_check_result";
    /** 上一次订阅检测的完成时间与耗时，格式 "完成时间,耗时" */
    public static final String SUBSCRIPTIONS_CHECK_TIME = "api_check_time";
    /** 订阅本地缓存记录（JSON 数组，元素含 url/cachedAt/sourceCount/jarUrl/offline） */
    public static final String SUBS_CACHE = "subs_cache_record";
    public static final String LIVE_HISTORY = "live_history";
    public static final String EPG_HISTORY = "epg_history";
    public static final String HOME_API = "home_api";
    public static final String DEFAULT_PARSE = "parse_default";
    public static final String DEBUG_OPEN = "debug_open";
    public static final String IJK_CODEC = "ijk_codec";
    public static final String PLAY_TYPE = "play_type";//0 系统 1 ijk 2 exo 10 MXPlayer
    public static final String PLAY_RENDER = "play_render"; //0 texture 2
    public static final String PLAY_SCALE = "play_scale"; //0 texture 2
    public static final String PLAY_TIME_STEP = "play_time_step"; //0 texture 2
    public static final String DOH_URL = "doh_url";
    /** 接口请求用的 User-Agent，空 = 默认 okhttp/3.15（部分源站按 UA 白名单放行） */
    public static final String API_UA = "api_ua";
    /**
     * 0 豆瓣热播 1 数据源推荐 2 关闭主页
     */
    public static final String HOME_REC = "home_rec";
    public static final String HISTORY_NUM = "history_num";
    public static final String LIVE_CHANNEL = "last_live_channel_name";
    public static final String LIVE_CHANNEL_REVERSE = "live_channel_reverse";
    public static final String LIVE_CROSS_GROUP = "live_cross_group";
    public static final String LIVE_CONNECT_TIMEOUT = "live_connect_timeout";
    public static final String LIVE_SHOW_NET_SPEED = "live_show_net_speed";
    public static final String LIVE_SHOW_TIME = "live_show_time";
    public static final String FAST_SEARCH_MODE = "fast_search_mode";
    public static final String SUBTITLE_TEXT_SIZE = "subtitle_text_size";
    public static final String SUBTITLE_TIME_DELAY = "subtitle_time_delay";
    public static final String SOURCES_FOR_SEARCH = "checked_sources_for_search";
    public static final String NOW_DATE = "now_date"; //当前日期
    public static final String REMOTE_TVBOX = "remote_tvbox_host";
    public static final String IJK_CACHE_PLAY = "ijk_cache_play";
    /**
     * 无痕浏览
     */
    public static final String PRIVATE_BROWSING = "private_browsing";
    /**
     * 主题,跟随系统0,浅1,深2
     */
    public static final String THEME_TAG = "theme_tag";
    /**
     * 后台播放模式 0 关闭,1 开启,2 画中画
     */
    public static final String BACKGROUND_PLAY_TYPE = "background_play_type";
    /**
     * 广告过滤
     */
    public static final String VIDEO_PURIFY = "video_purify";
    /**
     * 长按的倍速播放设置
     */
    public static final String VIDEO_SPEED = "video_speed";
    public static final String WALLPAPER_URL = "wallpaper_url";
    public static final String WALLPAPER_HISTORY = "wallpaper_history";
    /**
     * 搜索记录
     */
    public static final String HISTORY_SEARCH = "history_search";
    /**
     * 搜索结果页的显示方式：true 卡片（海报网格），false 列表（左图右文）。默认卡片。
     */
    public static final String SEARCH_CARD_MODE = "search_card_mode";
    /**
     * 首页海报尺寸 0 小 1 中 2 大
     */
    public static final String POSTER_SIZE = "poster_size";
    /**
     * 海报样式：0 竖向(2:3) 1 横向(16:9) 2 瀑布流(原始比例不裁切)。见 {@link PosterStyleHelper}
     */
    public static final String POSTER_STYLE = "poster_style";
    /**
     * 旧版「横版海报」开关，仅作为 {@link #POSTER_STYLE} 的兼容镜像保留
     */
    public static final String LANDSCAPE_CARD = "landscape_card";
    /**
     * 首页搜索框右侧是否显示「视图切换」按钮（默认关闭）
     */
    public static final String SHOW_VIEW_SWITCH = "show_view_switch";

    /**
     * 播放页是否显示播放信息浮层(网速/播放进度/北京时间)
     */
    public static final String PLAY_INFO_SHOW = "play_info_show";

    /**
     * 外部播放默认使用的播放器包名（如 org.videolan.vlc）。
     * 空 = 每次询问（详情页弹系统选择器，播放失败弹窗列已装的播放器）。
     * 见 {@link ExternalPlayerHelper}
     */
    public static final String EXTERNAL_PLAYER_PKG = "external_player_package";
    /** 上面那个包名对应的应用显示名，只用于设置页/提示文案（应用改名后仍显示选它时的名字） */
    public static final String EXTERNAL_PLAYER_LABEL = "external_player_label";
}
