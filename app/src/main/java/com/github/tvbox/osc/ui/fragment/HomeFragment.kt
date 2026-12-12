package com.github.tvbox.osc.ui.fragment

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.view.Gravity
import android.view.View
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentStatePagerAdapter
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import com.angcyo.tablayout.delegate.ViewPager1Delegate.Companion.install
import com.blankj.utilcode.util.ConvertUtils
import com.blankj.utilcode.util.ScreenUtils
import com.blankj.utilcode.util.ToastUtils
import com.github.tvbox.osc.R
import com.github.tvbox.osc.api.ApiConfig
import com.github.tvbox.osc.api.ApiConfig.LoadConfigCallback
import com.github.tvbox.osc.base.App
import com.github.tvbox.osc.base.BaseLazyFragment
import com.github.tvbox.osc.event.RefreshEvent
import com.github.tvbox.osc.base.BaseVbFragment
import com.github.tvbox.osc.bean.AbsSortXml
import com.github.tvbox.osc.bean.MovieSort.SortData
import com.github.tvbox.osc.bean.SourceBean
import com.github.tvbox.osc.bean.VodInfo
import com.github.tvbox.osc.cache.RoomDataManger
import com.github.tvbox.osc.constant.IntentKey
import com.github.tvbox.osc.databinding.FragmentHomeBinding
import com.github.tvbox.osc.server.ControlManager
import com.github.tvbox.osc.ui.activity.FastSearchActivity
import com.github.tvbox.osc.ui.activity.MainActivity
import com.github.tvbox.osc.ui.activity.SubscriptionActivity
import com.github.tvbox.osc.ui.adapter.SelectDialogAdapter.SelectDialogInterface
import com.github.tvbox.osc.ui.dialog.LastViewedDialog
import com.github.tvbox.osc.ui.dialog.SelectDialog
import com.github.tvbox.osc.ui.dialog.TipDialog
import com.github.tvbox.osc.util.DefaultConfig
import com.github.tvbox.osc.util.HawkConfig
import com.github.tvbox.osc.util.JarDownloader
import com.github.tvbox.osc.util.PosterStyleHelper
import com.github.tvbox.osc.util.SubsCache
import com.github.tvbox.osc.util.Utils
import com.github.tvbox.osc.viewmodel.SourceViewModel
import com.lxj.xpopup.XPopup
import com.orhanobut.hawk.Hawk
import com.owen.tvrecyclerview.widget.TvRecyclerView
import com.owen.tvrecyclerview.widget.V7GridLayoutManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class HomeFragment : BaseVbFragment<FragmentHomeBinding>() {

    /**
     * 提供给主页返回操作
     */
    val tabIndex: Int
        get() {
            val index = mBinding.tabLayout.currentItemIndex
            if (index in fragments.indices) return index
            // DslTabLayout.currentItemIndex 取自 dslSelectIndex，默认 -1：
            // 分类刷新时 initViewPager 会 removeAllViews 再重新 install，中间这段时间没有选中项，
            // 直接把它当列表下标用就是 -1 → IndexOutOfBounds。此时以 ViewPager 的实际页为准。
            if (fragments.isEmpty()) return -1
            return mBinding.mViewPager.currentItem.coerceIn(0, fragments.size - 1)
        }

    /**
     * 提供给主页返回操作
     */
    val allFragments: List<BaseLazyFragment>
        get() = fragments

    private var sourceViewModel: SourceViewModel? = null
    private val fragments: MutableList<BaseLazyFragment> = ArrayList()
    private val mHandler = Handler()

    /**
     * 顶部tabs分类集合,用于渲染tab页,每个tab对应fragment内的数据
     */
    private var mSortDataList: List<SortData> = ArrayList()
    // jar 加载的回调在子线程，主线程要立刻看到结果，加 @Volatile
    @Volatile private var dataInitOk = false
    @Volatile private var jarInitOk = false

    /** 分栏数据是否已经真的拿到过（占位/缓存渲染不算），用于判断是否还需要兜底重试 */
    private var sortDataReady = false

    /**
     * 分类结果兜底: 分类接口超时/卡死时, 至少把首页渲染出来(只剩"主页"栏),
     * 避免整页空白、"分栏一个都没有"。
     */
    private val sortTimeoutTask = Runnable {
        // 不能用 mSortDataList.isEmpty() 判断：占位渲染之后列表就不为空了，
        // 但数据其实还没回来，用空列表判断会把真正的兜底跳过
        if (!sortDataReady) {
            sourceViewModel?.sortResult?.postValue(null)
        }
    }

    /**
     * 分类/推荐没取到时的自动重试（只重试一次）。
     * 老机型和刚装好的设备上，首次冷启动时蜘蛛 jar 还没解压/初始化完，
     * homeContent 容易直接返回空或者超时，页面上就只剩一个空的分栏。
     * 之前这种情况没有任何补救，只能杀进程重进。
     */
    private var sortRetryCount = 0
    private val sortRetryTask = Runnable {
        val home = ApiConfig.get().homeSourceBean
        if (home != null && !home.key.isNullOrEmpty()) {
            sourceViewModel?.getSort(home.key)
        }
    }

    /**
     * 冷启动白屏自愈：真到了要自动重载的地步，一个进程只做一次，避免反复重建首页。
     */
    private var blankRecovered = false
    private var firstResume = true

    /**
     * 冷启动兜底：配置/分栏的回调一旦丢了（Activity 被暂停、缓存命中后网络返回内容没变而
     * 不再回调等），首页就会一直空着，只能靠用户长按左上角手动刷新。
     * 这里等一段时间还没有任何分栏，就自动走一次「和长按刷新完全相同」的重载（带缓存重建首页）。
     */
    private val blankWatchdogTask = Runnable {
        if (fragments.isNotEmpty() || !isAdded || isDetached) return@Runnable
        if (sortDataReady || blankRecovered) return@Runnable
        blankRecovered = true
        ToastUtils.showShort("正在重新加载数据源…")
        refreshHomeSources()
    }

    private fun scheduleBlankWatchdog() {
        if (fragments.isNotEmpty()) return
        mHandler.removeCallbacks(blankWatchdogTask)
        mHandler.postDelayed(blankWatchdogTask, BLANK_WATCHDOG_MS)
    }

    var errorTipDialog: TipDialog? = null

    /**
     * true: 配置变更重载
     * false: 全部重载(api变更、重启app等)
     */
    var onlyConfigChanged = false

    override fun init() {
        ControlManager.get().startServer()
        mBinding.nameContainer.setOnClickListener {
            // 只要内存里有源列表就允许切。原来要求 dataInitOk && jarInitOk 都为 true，
            // 但这两个只是初始化过程中的状态：订阅里有一个源的 jar 下载失败/一直重试，
            // 标志就停在 false，点数据源名字只会反复弹「数据源未加载」，
            // 明明还有别的源却一个都换不了 —— 而换源恰恰是这种情况下唯一的办法。
            if (!configMatchesCurrentSubscription()) {
                // 新订阅的配置还没解析完，列表里还是旧订阅的源，这时候切了也没意义
                ToastUtils.showShort("订阅正在加载，稍等再切换")
                initData()
                return@setOnClickListener
            }
            val sites = ApiConfig.get().sourceBeanList
            if (sites != null && sites.isNotEmpty()) {
                showSiteSwitch()
                if (!dataInitOk || !jarInitOk) {
                    ToastUtils.showShort("部分数据源还在加载，切过去会自动重新加载")
                }
            } else {
                ToastUtils.showShort("源列表为空，长按刷新或去订阅管理切换订阅")
            }
        }
        mBinding.nameContainer.setOnLongClickListener {
            refreshHomeSources()
            true
        }
        // 搜索入口一：顶栏那个控件。手机（默认布局）是图标按钮（原来是整条搜索框，窄屏太占地方），
        // 平板/大屏（layout-sw600dp）仍是整条搜索框。两者共用 @+id/search，这里用 findViewById 判空，
        // 避免 ViewBinding 按默认布局生成类型后，在另一套布局上找不到控件而 NPE。
        mBinding.root.findViewById<View>(R.id.search)?.setOnClickListener {
            jumpActivity(FastSearchActivity::class.java)
        }
        // 搜索入口二：右下角圆形浮动按钮，只在手机布局里有（大屏布局没有这个 id），所以用安全调用判空。
        mBinding.btnSearch?.setOnClickListener {
            jumpActivity(FastSearchActivity::class.java)
        }
        // 视图切换按钮（设置里开启后才显示）：点按循环切换海报样式，长按选海报尺寸
        mBinding.ivViewSwitch.setOnClickListener { togglePosterStyle() }
        mBinding.ivViewSwitch.setOnLongClickListener {
            showPosterSizeMenu()
            true
        }
        updateViewSwitch()
        setLoadSir(mBinding.contentLayout)
        initViewModel()
        // 先把缓存/占位的分栏画出来，不等接口和蜘蛛。
        // 老机型、弱网、源站慢的时候之前是整屏空白一直等，现在至少立刻有内容
        renderTabsPlaceholder()
        initData()
        scheduleBlankWatchdog()
    }

    /**
     * 当前内存里的站点列表是不是「当前订阅地址」解析出来的。
     *
     * <p>切换订阅后新配置要下载+解析，这几秒里 {@code ApiConfig} 里还是旧订阅的数据。
     * 用它来判断要不要先等配置，避免把旧订阅的内容当成新订阅展示出来。
     */
    private fun configMatchesCurrentSubscription(): Boolean {
        val want = Hawk.get(HawkConfig.API_URL, "")
        if (want.isNullOrEmpty()) return true
        return want == ApiConfig.get().loadedApiUrl
    }

    private fun initViewModel() {
        sourceViewModel = ViewModelProvider(this).get(SourceViewModel::class.java)
        sourceViewModel?.sortResult?.observe(this) { absXml: AbsSortXml? ->
            mHandler.removeCallbacks(sortTimeoutTask)
            sortDataReady = true
            showSuccess()
            // 一个分栏都没拿到（蜘蛛还没就绪/接口超时）：分几次重试，避免停在空页面。
            // 冷启动时 jar 走 dex 优化要好几秒，只重试一次（3s）经常还是空，
            // 结果首页用缓存标签渲染、点进去却没内容，只能长按刷新重建。
            val sortList = absXml?.classes?.sortList
            if (sortList == null || sortList.isEmpty()) {
                if (sortRetryCount < 3) {
                    val delay = when (sortRetryCount) {
                        0 -> 3000L
                        1 -> 8000L
                        else -> 15000L
                    }
                    sortRetryCount++
                    mHandler.removeCallbacks(sortRetryTask)
                    mHandler.postDelayed(sortRetryTask, delay)
                }
            } else {
                sortRetryCount = 0
            }
            val oldSortIds = mSortDataList.map { it.id }
            mSortDataList =
                if (absXml?.classes != null && absXml.classes.sortList != null) {
                    DefaultConfig.adjustSort(
                        ApiConfig.get().homeSourceBean.key,
                        absXml.classes.sortList,
                        true
                    )
                } else {
                    DefaultConfig.adjustSort(ApiConfig.get().homeSourceBean.key, ArrayList(), true)
                }
            // 缓存分栏列表，下次打开立即渲染
            try {
                val cacheKey = "sort_cache_" + ApiConfig.get().homeSourceBean.key
                Hawk.put(cacheKey, com.blankj.utilcode.util.GsonUtils.toJson(mSortDataList))
                if (absXml?.videoList != null) {
                    Hawk.put(cacheKey + "_rec", com.blankj.utilcode.util.GsonUtils.toJson(absXml.videoList))
                }
            } catch (ignore: Exception) {}
            // 已用缓存渲染过 ViewPager，且分栏 id 序列没变，就不重建（避免跳回顶部/闪烁）
            val newSortIds = mSortDataList.map { it.id }
            val alreadyRendered = fragments.isNotEmpty()
            val sameStructure = oldSortIds.size == newSortIds.size && oldSortIds.zip(newSortIds).all { it.first == it.second }
            if (!alreadyRendered || !sameStructure) {
                initViewPager(absXml)
            } else {
                // 分栏结构没变不重建，但要把最新的站点推荐数据更新到主页 UserFragment
                if (Hawk.get(HawkConfig.HOME_REC, 0) == 1 && absXml?.videoList != null && absXml.videoList.isNotEmpty()) {
                    for (f in fragments) {
                        if (f is com.github.tvbox.osc.ui.fragment.UserFragment) {
                            f.setHomeSourceRec(absXml.videoList)
                            f.refreshHomeRec()
                            break
                        }
                    }
                }
            }
        }
    }

    private fun initData() {
        val mainActivity = mActivity as MainActivity
        onlyConfigChanged = mainActivity.useCacheConfig
        // 冷启动白屏这类问题只能靠日志定位（用户侧看不到），把关键状态打出来
        System.out.println("[home] initData dataInitOk=" + dataInitOk + " jarInitOk=" + jarInitOk
                + " loaded=" + ApiConfig.get().loadedApiUrl + " want=" + Hawk.get(HawkConfig.API_URL, "")
                + " tabs=" + mSortDataList.size + " fragments=" + fragments.size)

        // 内存里的站点列表不是当前订阅解析出来的（刚切过订阅、新配置还没解析完）：
        // 这时如果照常往下走，首页标签、站点推荐、聚合搜索用的都还是上一个订阅的源，
        // 用户看到的就是「切了订阅还是旧内容」。等新配置解析完再渲染。
        if (!configMatchesCurrentSubscription()) {
            dataInitOk = false
            jarInitOk = false
            sortDataReady = false
            loadConfig()
            return
        }

        val home = ApiConfig.get().homeSourceBean
        if (home != null && !home.name.isNullOrEmpty()) {
            mBinding.tvName.text = home.name
            mBinding.tvName.postDelayed({ mBinding.tvName.isSelected = true }, 2000)
        }

        // 先把缓存/占位的分栏画出来，再决定要不要盖一层整屏 loading：
        // 有内容就直接显示，没有才转圈，避免「明明能先看到标签却一直白屏」
        renderTabsPlaceholder()
        if (mSortDataList.isEmpty()) {
            showLoading()
        }
        when{
            dataInitOk && jarInitOk -> {
                //正常初始化会先加载,最终到这,此时数据有以下几种情况
                // 1. api/jar/spider等均加载完,正常显示数据。2. 缺失spider(存疑?)/api配置有问题同样加载(最后空布局 或 只有豆瓣首页)

                // 先读本地缓存的分栏列表，立即渲染，不转圈；后台再拉新数据刷新
                val cacheKey = "sort_cache_" + ApiConfig.get().homeSourceBean.key
                val cacheJson = Hawk.get(cacheKey, "")
                if (!cacheJson.isEmpty() && mSortDataList.isEmpty()) {
                    try {
                        val cachedList: ArrayList<SortData>? = com.blankj.utilcode.util.GsonUtils.fromJson(
                            cacheJson,
                            object : com.google.gson.reflect.TypeToken<ArrayList<SortData>>() {}.type
                        )
                        if (cachedList != null && cachedList.isNotEmpty()) {
                            mSortDataList = cachedList
                            // 读缓存的主页推荐数据
                            val recJson = Hawk.get(cacheKey + "_rec", "")
                            val recList: ArrayList<com.github.tvbox.osc.bean.Movie.Video>? = if (recJson.isEmpty()) null else
                                com.blankj.utilcode.util.GsonUtils.fromJson(
                                    recJson,
                                    object : com.google.gson.reflect.TypeToken<ArrayList<com.github.tvbox.osc.bean.Movie.Video>>() {}.type
                                )
                            val fakeXml = AbsSortXml()
                            if (recList != null) fakeXml.videoList = recList
                            showSuccess()
                            initViewPager(fakeXml)
                        }
                    } catch (ignore: Exception) {}
                }

                sourceViewModel?.getSort(ApiConfig.get().homeSourceBean.key)
                // 数据还没到手时上一道保险：超时就当空结果处理，触发自动重试
                if (!sortDataReady) {
                    mHandler.removeCallbacks(sortTimeoutTask)
                    mHandler.postDelayed(sortTimeoutTask, 12000L)
                }
            }
            dataInitOk && !jarInitOk -> {
                loadJar()
            }
            else -> {
                loadConfig()
            }
        }
    }

    private fun loadConfig(){
        // 订阅页显式「缓存」过、并标成只读本地的订阅：首次/切换都直接读本地缓存，
        // 不再后台联网刷新 —— 想更新采集站或爬虫，回订阅页点「重新缓存」。
        val cacheOnly = onlyConfigChanged || SubsCache.isOffline(Hawk.get(HawkConfig.API_URL, ""))
        ApiConfig.get().loadConfig(cacheOnly, object : LoadConfigCallback {

            override fun retry() {
                mHandler.post { initData() }
            }

            override fun success() {
                dataInitOk = true
                if (ApiConfig.get().spider.isEmpty()) {
                    jarInitOk = true
                }
                System.out.println("[home] loadConfig success spider=" + ApiConfig.get().spider)
                mHandler.postDelayed({ initData() }, 50)
            }

            override fun error(msg: String) {
                System.out.println("[home] loadConfig error " + msg)
                if (msg.equals("-1", ignoreCase = true)) {
                    mHandler.post {
                        dataInitOk = true
                        jarInitOk = true
                        initData()
                    }
                } else {
                    showTipDialog(msg)
                }
            }
        }, activity)
    }

    /**
     * jar 加载超时兜底。
     *
     * <p>jar 下载卡住、或首次 dex 优化特别慢时，{@code jarInitOk} 会一直 false，
     * 首页就停在「加载中」，点数据源也只弹「数据源未加载」。到点直接跳过，
     * 让用户至少能看列表、能切到别的源。</p>
     */
    private val jarWatchdogTask = Runnable {
        if (jarInitOk) return@Runnable
        // 下载还在跑就继续等：几 MB 的爬虫在慢速网络上本来就要几分钟，原来 20 秒一到
        // 就报「超时」把首页放过去，看起来就像「下载被中断 / 每次都要重下」。
        // 但也不是无限等：本次停留超过 3 分钟仍然没下完，才放开让用户先看列表。
        val task = JarDownloader.get().current()
        val overBudget = jarWaitStart > 0 &&
                System.currentTimeMillis() - jarWaitStart > JAR_WAIT_MAX_MS
        if (task != null && task.isRunning && !overBudget) {
            scheduleJarWatchdog()
            return@Runnable
        }
        jarInitOk = true
        ToastUtils.showShort("订阅源加载超时，先跳过（部分数据源可能不可用）")
        initData()
    }

    /**
     * 爬虫下载进度：下载器是应用级的，切页面/退到后台都继续下，
     * 回到首页只要还有下载在跑，这里就把进度接着显示出来。
     */
    /** 本次「等 jar」的起点：进度条每跳一次就续期，超过上限才放弃等待 */
    private var jarWaitStart = 0L

    private val jarProgressListener = object : JarDownloader.Listener {
        override fun onProgress(url: String, downloaded: Long, total: Long) {
            showJarProgress("正在下载爬虫 " + JarDownloader.progressText(downloaded, total))
        }

        override fun onFinished(url: String, ok: Boolean) {
            showJarProgress("")
        }
    }

    /** 进度写在加载中状态的动画下面；没在显示加载中就算了（列表已经能看了） */
    private fun showJarProgress(text: String) {
        if (!isAdded || view == null) return
        try {
            val tip = mBinding.root.findViewById<TextView>(R.id.tv_loading_tip) ?: return
            tip.text = text
            tip.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        } catch (ignore: Throwable) {
        }
    }

    private fun scheduleJarWatchdog() {
        if (jarInitOk) return
        if (jarWaitStart <= 0) jarWaitStart = System.currentTimeMillis()
        mHandler.removeCallbacks(jarWatchdogTask)
        mHandler.postDelayed(jarWatchdogTask, JAR_WATCHDOG_MS)
    }

    private fun loadJar(){
        if (ApiConfig.get().spider.isNullOrEmpty()) {
            // 没有全局 spider 不该停在「等 jar」这一步；走到这里说明状态没同步上，自愈一次
            if (!jarInitOk) {
                jarInitOk = true
                mHandler.post { initData() }
            }
            return
        }
        scheduleJarWatchdog()
        ApiConfig.get().loadJar(
            onlyConfigChanged,
            ApiConfig.get().spider,
            object : LoadConfigCallback {
                override fun success() {
                    jarInitOk = true
                    mHandler.removeCallbacks(jarWatchdogTask)
                    mHandler.postDelayed({
                        if (!onlyConfigChanged) {
                            queryHistory()
                        }
                        initData()
                    }, 50)
                }

                override fun retry() {
                    // 以前这里是空实现：jar 返回「可重试」时 jarInitOk 不会置 true，
                    // initData 也不会再被调用，首页就永远停在加载中——
                    // 表现正是用户遇到的「点数据源一直提示数据源未加载，切不了源」。
                    // 当成「这次没成功」往前走，至少还能看列表、还能换源。
                    jarInitOk = true
                    mHandler.removeCallbacks(jarWatchdogTask)
                    mHandler.post {
                        ToastUtils.showShort("订阅源加载失败，部分数据源可能不可用")
                        initData()
                    }
                }

                override fun error(msg: String) {
                    jarInitOk = true
                    mHandler.removeCallbacks(jarWatchdogTask)
                    mHandler.post {
                        ToastUtils.showShort("更新订阅失败")
                        initData()
                    }
                }
            })
    }

    private fun showTipDialog(msg: String) {
        if (errorTipDialog == null) {
            errorTipDialog =
                TipDialog(requireActivity(), msg, "重试", "取消", object : TipDialog.OnListener {
                    override fun left() {
                        mHandler.post {
                            initData()
                            errorTipDialog?.hide()
                        }
                    }

                    override fun right() {
                        dataInitOk = true
                        jarInitOk = true
                        mHandler.post {
                            initData()
                            errorTipDialog?.hide()
                        }
                    }

                    override fun cancel() {
                        dataInitOk = true
                        jarInitOk = true
                        mHandler.post {
                            initData()
                            errorTipDialog?.hide()
                        }
                    }

                    override fun onTitleClick() {
                        errorTipDialog?.hide()
                        jumpActivity(SubscriptionActivity::class.java)
                        requireActivity().overridePendingTransition(0, 0)
                    }
                })
        }
        // 实例是缓存的：换错误文案时必须同步刷新，否则第二次会继续显示上一条
        errorTipDialog!!.setTipText(msg)
        if (!errorTipDialog!!.isShowing) errorTipDialog!!.show()
    }

    private fun getTabTextView(text: String): TextView {
        val textView = TextView(mContext)
        textView.text = text
        textView.gravity = Gravity.CENTER
        textView.setPadding(
            ConvertUtils.dp2px(20f),
            ConvertUtils.dp2px(10f),
            ConvertUtils.dp2px(5f),
            ConvertUtils.dp2px(10f)
        )
        return textView
    }

    /**
     * 在等接口和蜘蛛的时候，先用本地缓存的分栏把页面画出来；没有缓存就先放一个「主页」占位。
     *
     * 之前的顺序是「拿到 sortResult 才 initViewPager」，所以只要分栏接口慢、蜘蛛卡住，
     * 或者请求排在别的蜘蛛调用后面，整屏就是空的：顶部标签一个都没有、下面也没有内容。
     * 老机型和刚装好的设备上最容易碰到（冷启动时 jar 还在解压，spider 调用一卡就是几十秒）。
     * 现在先把结构画出来，真实数据回来后再按需刷新。
     */
    private fun renderTabsPlaceholder() {
        if (mSortDataList.isNotEmpty()) return
        val key = ApiConfig.get().homeSourceBean?.key ?: ""
        if (key.isEmpty()) return
        val cacheKey = "sort_cache_$key"
        var cachedList: List<SortData>? = null
        try {
            val cacheJson = Hawk.get(cacheKey, "")
            if (cacheJson.isNotEmpty()) {
                val cached: ArrayList<SortData>? = com.blankj.utilcode.util.GsonUtils.fromJson(
                    cacheJson,
                    object : com.google.gson.reflect.TypeToken<ArrayList<SortData>>() {}.type
                )
                if (cached != null && cached.isNotEmpty()) cachedList = cached
            }
        } catch (ignore: Exception) {
        }
        val tabs = cachedList ?: DefaultConfig.adjustSort(key, ArrayList(), true)
        // 关掉「主页」又没有缓存时这里会是空的，那就没什么可画的，交给 loading 状态
        if (tabs.isEmpty()) return
        mSortDataList = tabs
        val fakeXml = AbsSortXml()
        if (cachedList != null) {
            try {
                val recJson = Hawk.get(cacheKey + "_rec", "")
                if (recJson.isNotEmpty()) {
                    val recList: ArrayList<com.github.tvbox.osc.bean.Movie.Video>? =
                        com.blankj.utilcode.util.GsonUtils.fromJson(
                            recJson,
                            object : com.google.gson.reflect.TypeToken<ArrayList<com.github.tvbox.osc.bean.Movie.Video>>() {}.type
                        )
                    if (recList != null) fakeXml.videoList = recList
                }
            } catch (ignore: Exception) {
            }
        }
        showSuccess()
        initViewPager(fakeXml)
    }

    private fun initViewPager(absXml: AbsSortXml?) {
        if (mSortDataList.isNotEmpty()) {
            mBinding.tabLayout.removeAllViews()
            fragments.clear()
            for (data in mSortDataList) {
                mBinding.tabLayout.addView(getTabTextView(data.name))
                if (data.id == "my0") { //tab是主页,添加主页fragment 根据设置项显示豆瓣热门/站点推荐(每个源不一样)/历史记录
                    if (Hawk.get(
                            HawkConfig.HOME_REC,
                            0
                        ) == 1 && absXml != null && absXml.videoList != null && absXml.videoList.size > 0
                    ) { //站点推荐
                        fragments.add(UserFragment.newInstance(absXml.videoList))
                    } else { //豆瓣热门/历史记录
                        fragments.add(UserFragment.newInstance(null))
                    }
                } else { //来自源的分类
                    fragments.add(GridFragment.newInstance(data))
                }
            }
            if (Hawk.get(HawkConfig.HOME_REC, 0) == 2) { //关闭主页
                mBinding.tabLayout.removeViewAt(0)
                fragments.removeAt(0)
            }

            //重新渲染vp
            mBinding.mViewPager.adapter =
                object : FragmentStatePagerAdapter(getChildFragmentManager()) {
                    override fun getItem(position: Int): Fragment {
                        return fragments[position]
                    }

                    override fun getCount(): Int {
                        return fragments.size
                    }
                }
            //tab和vp绑定
            install(mBinding.mViewPager, mBinding.tabLayout, true)
            if (fragments.isNotEmpty()) mHandler.removeCallbacks(blankWatchdogTask)
        }
    }

    /**
     * 提供给主页返回操作
     */
    fun scrollToFirstTab(): Boolean {
        return if (mBinding.tabLayout.currentItemIndex != 0) {
            mBinding.mViewPager.setCurrentItem(0, false)
            true
        } else {
            false
        }
    }

    override fun onPause() {
        super.onPause()
        // 只退订进度显示，下载任务本身是应用级的，不会因为离开首页停掉
        JarDownloader.get().removeListener(jarProgressListener)
        try {
            org.greenrobot.eventbus.EventBus.getDefault().unregister(this)
        } catch (ignore: Throwable) {
        }
        // 只取消"超时/重试/自愈"这类定时任务，不清空整个消息队列：
        // initData 是 postDelayed(50ms) 接着跑下一步的，清空队列会把它一起丢掉；
        // 一旦此刻配置回调已经回来过（尤其缓存命中那次），首页就再没人重新初始化 ——
        // 表现出来就是冷启动白屏、只有长按左上角刷新（重建 Activity）才能恢复。
        mHandler.removeCallbacks(sortTimeoutTask)
        mHandler.removeCallbacks(sortRetryTask)
        mHandler.removeCallbacks(blankWatchdogTask)
    }

    override fun onResume() {
        super.onResume()
        // 回到首页就订阅下载进度：如果上次离开时爬虫还在下，这里能接着看到进度
        JarDownloader.get().addListener(jarProgressListener)
        // 源级 jar 在后台下完后会发 TYPE_JAR_READY，这里注册好才能自动重试
        try {
            if (!org.greenrobot.eventbus.EventBus.getDefault().isRegistered(this)) {
                org.greenrobot.eventbus.EventBus.getDefault().register(this)
            }
        } catch (ignore: Throwable) {
        }
        // 在别的页面停留期间不该消耗这次的等待预算，回来重新计时
        jarWaitStart = 0L
        // 设置页可能刚改过「显示视图切换按钮」，回到首页时同步一下
        updateViewSwitch()
        if (firstResume) {
            firstResume = false
            return
        }
        // 回到前台仍然一个分栏都没有：重新走一遍初始化，不要再等用户长按刷新
        if (fragments.isEmpty() && isAdded) {
            mHandler.post { initData() }
            scheduleBlankWatchdog()
        }
    }

    /**
     * 源级 jar 终于下完并且类加载器注册好了：重新取一次当前源的分栏数据。
     *
     * <p>之前这种源第一次点进去时 jar 还没下完，只能拿到空的 SpiderNull；
     * 现在下载在后台继续，下完主动刷新，不用用户退出重进。</p>
     */
    @org.greenrobot.eventbus.Subscribe(threadMode = org.greenrobot.eventbus.ThreadMode.MAIN)
    fun onJarReady(event: RefreshEvent?) {
        if (event == null || event.type != RefreshEvent.TYPE_JAR_READY) return
        if (!isAdded || view == null) return
        val home = ApiConfig.get().homeSourceBean ?: return
        mHandler.post { sourceViewModel?.getSort(home.key) }
    }
    /** 按设置显示/隐藏搜索框右侧的视图切换按钮，并同步当前样式的图标 */
    private fun updateViewSwitch() {
        val visible = Hawk.get(HawkConfig.SHOW_VIEW_SWITCH, false)
        mBinding.ivViewSwitch.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) {
            mBinding.ivViewSwitch.setImageResource(
                PosterStyleHelper.iconRes(PosterStyleHelper.getStyle())
            )
        }
    }

    /** 点按按钮：竖向 → 横向 → 瀑布流 → 竖向 */
    private fun togglePosterStyle() {
        val next = PosterStyleHelper.nextStyle(PosterStyleHelper.getStyle())
        PosterStyleHelper.setStyle(next)
        updateViewSwitch()
        applyPosterStyleToFragments()
        ToastUtils.showShort("海报样式：${PosterStyleHelper.name(next)}")
    }

    /** 长按按钮：海报尺寸小/中/大（与设置页同一个选项） */
    private fun showPosterSizeMenu() {
        val current = Hawk.get(HawkConfig.POSTER_SIZE, 1)
        val types = ArrayList<Int>()
        types.add(0)
        types.add(1)
        types.add(2)
        val dialog = SelectDialog<Int>(requireActivity())
        dialog.setTip("海报尺寸")
        dialog.setAdapter(object : SelectDialogInterface<Int?> {
            override fun click(value: Int?, pos: Int) {
                val size = value ?: 1
                Hawk.put(HawkConfig.POSTER_SIZE, size)
                // 列数变了，解码尺寸与网格都要按新布局重算
                com.github.tvbox.osc.ui.adapter.GridAdapter.resetDecodeSize()
                applyPosterStyleToFragments()
            }

            override fun getDisplay(value: Int?): String {
                return when (value ?: 1) {
                    0 -> "小"
                    2 -> "大"
                    else -> "中"
                }
            }
        }, object : DiffUtil.ItemCallback<Int>() {
            override fun areItemsTheSame(oldItem: Int, newItem: Int): Boolean {
                return oldItem == newItem
            }

            override fun areContentsTheSame(oldItem: Int, newItem: Int): Boolean {
                return oldItem == newItem
            }
        }, types, current)
        dialog.show()
    }

    /**
     * 样式/尺寸变了：只立即重排当前可见的分栏。
     *
     * 其他分栏各自记了样式版本号（PosterStyleHelper.styleGeneration），等切过去时再按新样式重建。
     * 原来这里是「所有分栏一起重绑」，点一下按钮就要把好几个分栏的卡片全部重新绑定、重新解码，
     * 就是切换时那一下卡顿的来源。
     */
    private fun applyPosterStyleToFragments() {
        val current = mBinding.mViewPager.currentItem
        val f = fragments.getOrNull(current) ?: return
        // 第一个分栏是 UserFragment（豆瓣热播/站点推荐），和分类分栏用的是两套网格，
        // 漏掉它就会出现「在首页点了切换，列数一点没变」
        when (f) {
            is GridFragment -> f.refreshPosterStyle()
            is UserFragment -> f.refreshPosterStyle()
        }
    }

    private fun showSiteSwitch() {
        val sites = ApiConfig.get().sourceBeanList
        if (sites.size > 0) {
            val dialog = SelectDialog<SourceBean>(requireActivity())
            // 平板/大屏：加宽对话框并按宽度自动增加列数；手机竖屏保持 330dp / 2 列
            dialog.setWide(Utils.isTablet(requireContext()))
            val tvRecyclerView = dialog.findViewById<TvRecyclerView>(R.id.list)
            tvRecyclerView.setLayoutManager(V7GridLayoutManager(dialog.context, dialog.spanCount))
            dialog.setTip("请选择首页数据源")
            dialog.setAdapter(object : SelectDialogInterface<SourceBean?> {
                override fun click(value: SourceBean?, pos: Int) {
                    ApiConfig.get().setSourceBean(value)
                    refreshHomeSources()
                }

                override fun getDisplay(source: SourceBean?): String {
                    return if (source == null) "" else source.name
                }

                // 角标标明每个源的类型：JS / Python / Java 爬虫、XML / JSON 采集站
                override fun getBadge(source: SourceBean?): String? {
                    return com.github.tvbox.osc.util.SourceTypeUtil.label(source)
                }

                override fun getBadgeColor(source: SourceBean?): Int {
                    return com.github.tvbox.osc.util.SourceTypeUtil.color(source)
                }
            }, object : DiffUtil.ItemCallback<SourceBean>() {
                override fun areItemsTheSame(oldItem: SourceBean, newItem: SourceBean): Boolean {
                    return oldItem === newItem
                }

                override fun areContentsTheSame(oldItem: SourceBean, newItem: SourceBean): Boolean {
                    return oldItem.key.contentEquals(newItem.key)
                }
            }, sites, sites.indexOf(ApiConfig.get().homeSourceBean))
            dialog.show()
        } else {
            ToastUtils.showLong("暂无可用数据源")
        }
    }

    private fun refreshHomeSources() {
        val intent = Intent(App.getInstance(), MainActivity::class.java)
        intent.setFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK)
        val bundle = Bundle()
        bundle.putBoolean(IntentKey.CACHE_CONFIG_CHANGED, true)
        intent.putExtras(bundle)
        startActivity(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        mHandler.removeCallbacksAndMessages(null)
        ControlManager.get().stopServer()
    }

    private companion object {
        /** 超过这个时间还是一个分栏都没有，就认为初始化链条断了，自动重载一次 */
        const val BLANK_WATCHDOG_MS = 15_000L
        /** jar 超过这个时间还没回调（下载卡住/包体大、首次 dex 优化慢），先跳过等 jar 这一步 */
        const val JAR_WATCHDOG_MS = 20_000L
        /** 只要下载还在跑就一直续期，最多等这么久（3 分钟）再放弃 */
        const val JAR_WAIT_MAX_MS = 180_000L
    }

    private fun queryHistory() {
        lifecycleScope.launch {
            val vodInfoList = withContext(Dispatchers.IO) {
                val allVodRecord = RoomDataManger.getAllVodRecord(100)
                val vodInfoList: MutableList<VodInfo?> = ArrayList()
                for (vodInfo in allVodRecord) {
                    if (vodInfo.playNote != null && !vodInfo.playNote.isEmpty()) vodInfo.note =
                        vodInfo.playNote
                    vodInfoList.add(vodInfo)
                }
                vodInfoList
            }

            // 查询完成后更新UI
            if (vodInfoList.isNotEmpty() && vodInfoList[0] != null) {
                XPopup.Builder(context)
                    .hasShadowBg(false)
                    .isDestroyOnDismiss(true)
                    .isCenterHorizontal(true)
                    .isTouchThrough(true)
                    .offsetY(ScreenUtils.getAppScreenHeight() - 360)
                    .asCustom(LastViewedDialog(requireContext(), vodInfoList[0]))
                    .show()
                    .delayDismiss(4000)
            }
        }
    }
}
