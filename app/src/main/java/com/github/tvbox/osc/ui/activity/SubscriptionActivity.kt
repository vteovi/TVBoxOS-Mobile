package com.github.tvbox.osc.ui.activity

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.text.TextUtils
import android.view.View
import androidx.core.content.ContextCompat
import com.blankj.utilcode.util.ClipboardUtils
import com.blankj.utilcode.util.LogUtils
import com.blankj.utilcode.util.ToastUtils
import com.chad.library.adapter.base.BaseQuickAdapter
import com.github.tvbox.osc.R
import com.github.tvbox.osc.api.ApiConfig
import com.github.tvbox.osc.api.ApiConfig.PrefetchCallback
import com.github.tvbox.osc.api.SubsCacheManager
import com.github.tvbox.osc.api.SubscriptionChecker
import com.github.tvbox.osc.base.BaseVbActivity
import com.github.tvbox.osc.bean.Source
import com.github.tvbox.osc.bean.Subscription
import com.github.tvbox.osc.constant.IntentKey
import com.github.tvbox.osc.databinding.ActivitySubscriptionBinding
import com.github.tvbox.osc.ui.adapter.SubscriptionAdapter
import com.github.tvbox.osc.ui.dialog.ChooseSourceDialog
import com.github.tvbox.osc.ui.dialog.SubsTipDialog
import com.github.tvbox.osc.ui.dialog.SubsciptionDialog
import com.github.tvbox.osc.ui.dialog.SubsciptionDialog.OnSubsciptionListener
import com.github.tvbox.osc.util.HawkConfig
import com.github.tvbox.osc.util.LocalImport
import com.github.tvbox.osc.util.SubsCache
import com.github.tvbox.osc.util.Utils
import com.google.android.material.navigation.NavigationBarView
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.lxj.xpopup.XPopup
import com.lzy.okgo.OkGo
import com.lzy.okgo.callback.AbsCallback
import com.lzy.okgo.model.Response
import com.orhanobut.hawk.Hawk
import java.util.Locale
import java.util.function.Consumer

class SubscriptionActivity : BaseVbActivity<ActivitySubscriptionBinding>(),
    SubscriptionChecker.Listener {

    companion object {
        private const val CLEANUP_SUBSCRIPTIONS_TAG = "cleanup_subscriptions"
        private const val REQUEST_OPEN_SUBSCRIPTION_FILE = 9001
    }

    private var mBeforeUrl = Hawk.get(HawkConfig.API_URL, "")
    private var mSelectedUrl = ""
    private var mSubscriptions: MutableList<Subscription> = Hawk.get(HawkConfig.SUBSCRIPTIONS, ArrayList())
    private var mSubscriptionAdapter = SubscriptionAdapter()
    private val mSources: MutableList<Source> = ArrayList()
    private var destinationAfterFinish: Int? = null
    private var pendingLocalChecked = false
    private val checker = SubscriptionChecker.get()

    /** 订阅加载进度：只做非阻塞提示，加载期间列表照常操作 */
    private val loadHandler = Handler(Looper.getMainLooper())
    private val hideLoadStatusTask = Runnable { clearLoadStatus() }
    private var loadRound = 0
    private var loadingUrl: String? = null
    /**
     * 缓存任务监听：任务跑在应用级单例里，页面只是观察者。
     * 切到别的页面不中断，回到订阅页重新注册就能接着看到进度。
     */
    private val cacheListener = SubsCacheManager.Listener { onCacheJobChanged() }
    /** 当前使用的订阅被重新缓存过：返回首页时要重新解析一次配置 */
    private var cacheRefreshPending = false

    override fun init() {

        initBottomNavigation()
        mBinding.rv.setAdapter(mSubscriptionAdapter)
        mSubscriptions.forEach(Consumer { item: Subscription ->
            if (item.isChecked) {
                mSelectedUrl = item.url
            }
        })

        mSubscriptionAdapter.setNewData(mSubscriptions)
        mBinding.ivUseTip.setOnClickListener {
            XPopup.Builder(this)
                .asCustom(SubsTipDialog(this))
                .show()
        }
        mBinding.ivCleanupSubscriptions.setOnClickListener {
            confirmSubscriptionCleanup()
        }
        mBinding.ivCheckSubscriptions.setOnClickListener {
            confirmSubscriptionCheck()
        }
        mBinding.tvCheckStop.setOnClickListener {
            if (checker.isRunning) stopSubscriptionCheck() else confirmRemoveUnavailable()
        }
        mBinding.llCheckStatus.setOnClickListener {
            if (checker.isRunning) {
                ToastUtils.showShort("正在检测，可点右侧「停止」中断")
            } else if (checker.hasResult()) {
                showCheckResultDialog()
            }
        }

        mBinding.titleBar.rightView.setOnClickListener {//添加订阅
            XPopup.Builder(this)
                .autoFocusEditText(false)
                .asCustom(
                    SubsciptionDialog(
                        this,
                        "订阅: " + (mSubscriptions.size + 1),
                        object : OnSubsciptionListener {
                            override fun onConfirm(
                                name: String,
                                url: String,
                                checked: Boolean
                            ) { //只有addSub2List用到,看注释,单线路才生效,其余方法仅作为参数继续传递
                                if (hasDuplicateSubscription(url)) {
                                    ToastUtils.showLong("订阅地址已存在")
                                    return
                                }
                                addSubscription(name, url, checked)
                            }

                            override fun chooseLocal(checked: Boolean) { //本地导入
                                pickFile(checked)
                            }
                        })
                ).show()
        }

        mSubscriptionAdapter.setOnItemChildClickListener { _: BaseQuickAdapter<*, *>?, view: View, position: Int ->
            if (position !in mSubscriptions.indices) return@setOnItemChildClickListener
            val subscription = mSubscriptions[position]
            when (view.id) {
                R.id.tv_cache_action -> cacheSubscription(subscription, force = SubsCache.isCached(subscription.url))
                R.id.tv_check_action -> checkSingleSubscription(subscription)
            }
        }

        mSubscriptionAdapter.setOnItemClickListener { _: BaseQuickAdapter<*, *>?, _: View?, position: Int ->  //选择订阅
            for (i in mSubscriptions.indices) {
                val subscription = mSubscriptions[i]
                if (i == position) {
                    subscription.setChecked(true)
                    if (mSelectedUrl != subscription.url) {
                        mSelectedUrl = subscription.url
                        // 选中就开始在后台下载这份订阅的配置与爬虫 jar（带非阻塞进度提示）。
                        // 等用户从订阅页回到首页时，配置和 jar 已经在本地，
                        // 省掉「切了订阅还要等几秒」里最大的一块等待。
                        startSubscriptionPrefetch(subscription)
                    }
                } else {
                    subscription.setChecked(false)
                }
            }
            //删除/选择只刷新,不触发重新排序
            mSubscriptionAdapter.notifyDataSetChanged()
        }

        mSubscriptionAdapter.onItemLongClickListener =
            BaseQuickAdapter.OnItemLongClickListener { adapter: BaseQuickAdapter<*, *>?, view: View, position: Int ->
                val item = mSubscriptions[position]
                val actions = ArrayList<String>()
                actions.add(if (item.isTop) "取消置顶" else "置顶")
                actions.add("重命名")
                actions.add("复制地址")
                if (SubsCache.canCache(item.url)) {
                    if (SubsCache.isCached(item.url)) {
                        actions.add("重新缓存（更新采集站、爬虫）")
                        actions.add("清除缓存（恢复自动更新）")
                    } else {
                        actions.add("缓存该订阅（切换时直读本地）")
                    }
                }
                // 删除从卡片右上角挪到这里：内置和当前使用中的不能删，干脆不显示这一项
                if (!item.isBuiltIn && !item.isChecked && item.url != mSelectedUrl) {
                    actions.add("删除订阅")
                }
                XPopup.Builder(this)
                    .atView(view.findViewById(R.id.tv_name))
                    .hasShadowBg(false)
                    .asAttachList(actions.toTypedArray(), null) { _: Int, text: String? ->
                        when (text) {
                            "置顶", "取消置顶" -> {
                                item.isTop = !item.isTop
                                mSubscriptions[position] = item
                                mSubscriptionAdapter.setNewData(mSubscriptions)
                            }
                            "重命名" -> {
                                XPopup.Builder(this)
                                    .asInputConfirm(
                                        "更改为",
                                        "",
                                        item.name,
                                        "新的订阅名",
                                        { text ->
                                            if (!TextUtils.isEmpty(text)) {
                                                if (text.trim { it <= ' ' }.length > 8) {
                                                    ToastUtils.showShort("不要过长,不方便记忆")
                                                } else {
                                                    item.name = text.trim { it <= ' ' }
                                                    mSubscriptionAdapter.notifyItemChanged(position)
                                                }
                                            }
                                        },
                                        null,
                                        R.layout.dialog_input
                                    ).show()
                            }
                            "复制地址" -> {
                                ClipboardUtils.copyText(mSubscriptions.get(position).url)
                                ToastUtils.showLong("已复制")
                            }
                            "缓存该订阅（切换时直读本地）" -> cacheSubscription(item, false)
                            "重新缓存（更新采集站、爬虫）" -> cacheSubscription(item, true)
                            "清除缓存（恢复自动更新）" -> confirmClearCache(item)
                            "删除订阅" -> deleteSubscription(item)
                        }
                    }.show()
                true
            }
    }

    /** 删除订阅：当前使用中的、内置的都不允许删 */
    private fun deleteSubscription(subscription: Subscription) {
        LogUtils.d("删除订阅")
        val position = mSubscriptions.indexOf(subscription)
        if (position < 0) return
        if (subscription.isBuiltIn) {
            ToastUtils.showShort("内置订阅不能删除")
            return
        }
        if (subscription.isChecked || subscription.url == mSelectedUrl) {
            ToastUtils.showShort("不能删除当前使用的订阅")
            return
        }
        XPopup.Builder(this@SubscriptionActivity)
            .asConfirm("删除订阅", "确定删除订阅吗？本地缓存也会一起清掉。") {
                mSubscriptions.removeAt(position)
                // 同步清掉它的检测记录，别让状态条上的数量对不上
                subscription.url?.let { checker.removeResults(listOf(it)) }
                // 缓存文件留在私有目录里没人再用，顺手删掉，免得越攒越大
                SubsCache.clear(subscription.url)
                //删除/选择只刷新,不触发重新排序
                mSubscriptionAdapter.notifyDataSetChanged()
            }.show()
    }

    /**
     * 「缓存该订阅 / 重新缓存」：把配置和爬虫存进本地私有目录。
     *
     * <p>缓存过的订阅会被标记成「只读本地」：下次切过来直接读这份缓存，不再联网、
     * 也不在后台刷新。要更新采集站或爬虫，就再点一次「重新缓存」。
     * 配置文件与 ApiConfig 用的是同一份（filesDir/MD5(地址)），不会多存一份。</p>
     *
     * @param force true = 重新下载并覆盖（重新缓存）
     */
    private fun cacheSubscription(subscription: Subscription, force: Boolean) {
        val url = subscription.url ?: return
        if (!SubsCache.canCache(url)) {
            ToastUtils.showShort("内置/本地订阅无需缓存")
            return
        }
        val manager = SubsCacheManager.get()
        val name = displayName(subscription)
        // 同一张卡片在跑的时候再点 = 停止；别的订阅在跑不影响这一条，可以同时缓存多个
        if (manager.isRunning(url)) {
            manager.stop(url)
            mSubscriptionAdapter.notifyDataSetChanged()
            showLoadStatus("已停止缓存「$name」", false)
            return
        }
        manager.start(url, name, force) { job ->
            // 页面可能已经销毁（切走了），任务本身还在后台跑，这里只管提示
            if (isFinishing || isDestroyed) return@start
            mSubscriptionAdapter.notifyDataSetChanged()
            if (job.state == SubsCacheManager.STATE_OK) {
                // 当前正在用的订阅被重新缓存了，回首页要按新缓存重新解析一次
                if (url == mSelectedUrl) cacheRefreshPending = true
                val info = SubsCache.shortInfo(url)
                val detail = when {
                    info.isNotEmpty() -> "（$info）"
                    job.message.isNotEmpty() -> "（${job.message}）"
                    else -> ""
                }
                showLoadStatus("「$name」已缓存到本地$detail", false)
            } else {
                showLoadStatus("「$name」缓存失败：${job.message}", false, true)
            }
        }
        mSubscriptionAdapter.notifyDataSetChanged()
        updateCacheStatusBar()
    }

    /**
     * 状态条显示当前所有缓存任务。
     *
     * <p>缓存任务在应用级单例里跑，可以同时有多条；这里汇总成一句话，
     * 免得两个订阅一起缓存时状态条来回跳。</p>
     */
    private fun updateCacheStatusBar() {
        if (isFinishing || isDestroyed) return
        val running = SubsCacheManager.get().runningJobs()
        if (running.isEmpty()) return
        val names = running.take(3).joinToString("、") { job ->
            job.name.ifEmpty { "未命名订阅" }
        }
        val more = if (running.size > 3) " 等 ${running.size} 个" else ""
        val stage = running.firstOrNull { it.stage.isNotEmpty() }?.stage.orEmpty()
        val text = buildString {
            append("正在缓存 ")
            append(names)
            append(more)
            if (stage.isNotEmpty()) {
                append(" · ")
                append(stage)
            }
        }
        showLoadStatus(text, true)
    }

    /** 缓存任务状态变化（主线程）：刷新卡片与状态条 */
    private fun onCacheJobChanged() {
        if (isFinishing || isDestroyed) return
        mSubscriptionAdapter.notifyDataSetChanged()
        updateCacheStatusBar()
    }

    private fun confirmClearCache(subscription: Subscription) {
        val url = subscription.url ?: return
        val name = displayName(subscription)
        XPopup.Builder(this)
            .asConfirm(
                "清除缓存",
                "将删除「$name」的本地缓存，之后切换到这个订阅会重新联网下载。"
            ) {
                SubsCache.clear(url)
                if (url == mSelectedUrl) cacheRefreshPending = false
                mSubscriptionAdapter.notifyDataSetChanged()
                showLoadStatus("已清除「$name」的本地缓存", false)
            }
            .show()
    }

    /**
     * 单条检测：只校验这张卡片对应的订阅能不能真正加载。
     *
     * <p>和标题栏的「检测订阅」共用同一张结果表，但不清空别的订阅的检测结果、
     * 也不触发整体重排，适合「只想确认这一个源现在还活着」。</p>
     */
    private fun checkSingleSubscription(subscription: Subscription) {
        val url = subscription.url
        if (!isCheckable(url)) {
            ToastUtils.showShort("内置本地配置无法检测")
            return
        }
        val name = displayName(subscription)
        val started = checker.checkSingle(name, url, Runnable {
            if (isFinishing || isDestroyed) return@Runnable
            val item = checker.getItem(url)
            val ok = item != null && item.ok
            val detail = item?.detail.orEmpty()
            val text = when {
                ok && detail.isNotEmpty() -> "「$name」$detail"
                ok -> "「$name」可用"
                detail.isEmpty() -> "「$name」不可用"
                else -> "「$name」不可用：$detail"
            }
            showLoadStatus(text, false, !ok)
            refreshCheckStatus()
        })
        if (!started) {
            ToastUtils.showLong("整轮检测正在进行，请先停止再单测这个订阅")
        }
    }

    private fun pickFile(checked: Boolean) {
        pendingLocalChecked = checked
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/json", "text/plain"))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }, REQUEST_OPEN_SUBSCRIPTION_FILE)
    }

    @Deprecated("Use the Activity Result API when this activity is migrated")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_OPEN_SUBSCRIPTION_FILE || resultCode != Activity.RESULT_OK) {
            return
        }
        val resultIntent = data ?: return
        val uri = resultIntent.data ?: return
        val name = getDocumentName(uri)
        // 复制到 App 内部私有目录, 以 file:// 路径存储, 重启后仍可读, 无需任何存储权限
        val privateUrl = LocalImport.copyToPrivate(this, uri, "subscriptions", name)
        if (privateUrl == null) {
            ToastUtils.showLong("本地文件复制失败")
            return
        }
        if (hasDuplicateSubscription(privateUrl)) {
            ToastUtils.showLong("订阅地址已存在")
            return
        }
        addSubscription(name, privateUrl, pendingLocalChecked)
        mSubscriptionAdapter.setNewData(mSubscriptions)
    }

    private fun getDocumentName(uri: Uri): String {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val column = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (column >= 0) {
                    return cursor.getString(column)
                }
            }
        }
        return uri.lastPathSegment ?: "本地订阅"
    }

    private fun addSubscription(name: String, url: String, checked: Boolean) {
        if (url.startsWith("clan://") || url.startsWith("content://") || url.startsWith("file://")) {
            addSub2List(name, url, checked)
            mSubscriptionAdapter.setNewData(mSubscriptions)
        } else if (url.startsWith("http")) {
            // 这里的转圈只是「读取订阅配置、判断单线路/多线路/多仓」，不下爬虫
            showLoadingDialog("正在读取订阅，解析线路与仓库…")
            OkGo.get<String>(url)
                .tag("get_subscription")
                .execute(object : AbsCallback<String?>() {
                    override fun onSuccess(response: Response<String?>) {
                        dismissLoadingDialog()
                        try {
                            val json = JsonParser.parseString(response.body()).asJsonObject
                            // 仓名: 多仓/多线路常在外层带 name, 拿来给源名加前缀, 免得不同仓的同名源分不清
                            val storeName = parseStoreName(json, name)
                            // 多线路?
                            val urls = json["urls"]
                            // 多仓?
                            val storeHouse = json["storeHouse"]
                            if (urls != null && urls.isJsonArray) { // 多线路
                                if (checked) {
                                    ToastUtils.showLong("多条线路请主动选择")
                                }
                                val urlList = urls.asJsonArray
                                if (urlList != null && urlList.size() > 0 && urlList[0].isJsonObject
                                    && urlList[0].asJsonObject.has("url")
                                    && urlList[0].asJsonObject.has("name")
                                ) { //多线路格式
                                    for (i in 0 until urlList.size()) {
                                        val obj = urlList[i] as JsonObject
                                        val name = obj["name"].asString.trim { it <= ' ' }
                                            .replace("<|>|《|》|-".toRegex(), "")
                                        val url = obj["url"].asString.trim { it <= ' ' }
                                        addSub2List(decorateSourceName(storeName, name), url, false)
                                    }
                                }
                            } else if (storeHouse != null && storeHouse.isJsonArray) { // 多仓
                                val storeHouseList = storeHouse.asJsonArray
                                if (storeHouseList != null && storeHouseList.size() > 0 && storeHouseList[0].isJsonObject
                                    && storeHouseList[0].asJsonObject.has("sourceName")
                                    && storeHouseList[0].asJsonObject.has("sourceUrl")
                                ) { //多仓格式
                                    mSources.clear()
                                    for (i in 0 until storeHouseList.size()) {
                                        val obj = storeHouseList[i] as JsonObject
                                        val name = obj["sourceName"].asString.trim { it <= ' ' }
                                            .replace("<|>|《|》|-".toRegex(), "")
                                        val url = obj["sourceUrl"].asString.trim { it <= ' ' }
                                        mSources.add(Source(name, url))
                                    }
                                    XPopup.Builder(this@SubscriptionActivity)
                                        .asCustom(
                                            ChooseSourceDialog(
                                                this@SubscriptionActivity,
                                                mSources,
                                                storeName
                                            ) { selected ->
                                                // 多选导入: 仓内的源如果本身还是多线路, addSubscription 会再展开一层
                                                importSources(selected, storeName, checked)
                                            })
                                        .show()
                                }
                            } else { // 单线路/其余
                                addSub2List(name, url, checked)
                            }
                        } catch (th: Throwable) {
                            addSub2List(name, url, checked)
                        }
                        mSubscriptionAdapter.setNewData(mSubscriptions)
                    }

                    @Throws(Throwable::class)
                    override fun convertResponse(response: okhttp3.Response): String {
                        return response.body()!!.string()
                    }

                    override fun onError(response: Response<String?>) {
                        super.onError(response)
                        dismissLoadingDialog()
                        ToastUtils.showLong("订阅失败,请检查地址或网络状态")
                    }
                })
        } else {
            ToastUtils.showShort("订阅格式不正确")
        }
    }

    /**
     * 仅当选中本地文件和添加的为单线路时,使用此订阅生效。多线路会直接解析全部并添加,多仓会展开并选择,最后也按多线路处理,直接添加
     * @param name
     * @param url
     * @param checkNewest
     */
    /**
     * 批量导入多仓里勾选的源。
     * 订阅名加上仓名前缀, 否则不同仓都有"默认线路"时列表里会出现两个同名项。
     */
    private fun importSources(sources: List<Source>, storeName: String, checkNewest: Boolean) {
        if (sources.isEmpty()) return
        var added = 0
        var skipped = 0
        for (source in sources) {
            val targetUrl = source.sourceUrl?.trim().orEmpty()
            if (targetUrl.isEmpty() || hasDuplicateSubscription(targetUrl)) {
                skipped++
                continue
            }
            addSubscription(decorateSourceName(storeName, source.sourceName.orEmpty()), targetUrl, checkNewest)
            added++
        }
        if (added == 0) {
            ToastUtils.showLong("选中的源都已存在，没有新增")
        } else if (skipped > 0) {
            ToastUtils.showLong("已导入 $added 个源，跳过 $skipped 个重复项")
        } else {
            ToastUtils.showShort("已导入 $added 个源")
        }
        mSubscriptionAdapter.setNewData(mSubscriptions)
    }

    /** 取仓库名: 优先用 JSON 外层 name, 其次用用户输入的订阅名 */
    private fun parseStoreName(json: JsonObject, fallback: String): String {
        val fromJson = try {
            val node = json.get("name")
            if (node != null && node.isJsonPrimitive && node.asJsonPrimitive.isString) node.asString.trim() else ""
        } catch (th: Throwable) {
            ""
        }
        if (fromJson.isNotEmpty() && !fromJson.startsWith("http", true)) return fromJson
        val fb = fallback.trim()
        // 用户手输的订阅名常见是地址或"订阅: 3"这类占位名, 不适合当前缀
        if (fb.isEmpty() || fb.startsWith("http", true) || fb.startsWith("订阅")) return ""
        return fb
    }

    /** 源名加仓名前缀; 仓名是地址/过长/已经包含在源名里时保持原样 */
    private fun decorateSourceName(storeName: String, sourceName: String): String {
        val prefix = storeName.trim()
        if (prefix.isEmpty() || prefix.length > 14 || prefix.startsWith("http", true)) return sourceName
        if (sourceName.isEmpty()) return prefix
        if (sourceName.startsWith(prefix)) return sourceName
        return "$prefix·$sourceName"
    }

    private fun addSub2List(name: String, url: String, checkNewest: Boolean): Boolean {
        val normalizedUrl = url.trim()
        if (normalizedUrl.isEmpty() || hasDuplicateSubscription(normalizedUrl)) {
            return false
        }
        if (checkNewest) { //选中最新的,清除以前的选中订阅
            for (subscription in mSubscriptions) {
                if (subscription.isChecked) {
                    subscription.setChecked(false)
                }
            }
            mSelectedUrl = normalizedUrl
            val added = Subscription(name, normalizedUrl).setChecked(true)
            mSubscriptions.add(added)
            startSubscriptionPrefetch(added)
        } else {
            mSubscriptions.add(Subscription(name, normalizedUrl).setChecked(false))
        }
        return true
    }

    /**
     * 切到某个订阅后开始预取它的配置与爬虫，并给一条非阻塞的进度提示。
     *
     * 不用弹窗：进度只占标题栏下面一条，加载期间列表照常能滚动、能点别的订阅，
     * 也能继续检测订阅。再点别的订阅会作废上一轮的回调，不会出现两条进度互相覆盖。
     */
    private fun startSubscriptionPrefetch(subscription: Subscription) {
        val url = subscription.url ?: return
        val round = ++loadRound
        // 缓存过并标记为只读本地的订阅：切过去直接用本地配置，这一步不该再联网
        if (SubsCache.isOffline(url)) {
            loadingUrl = null
            mSubscriptionAdapter.setLoadingUrl(null)
            mSubscriptionAdapter.notifyDataSetChanged()
            val info = SubsCache.shortInfo(url)
            showLoadStatus(
                "「${displayName(subscription)}」使用本地缓存" + if (info.isEmpty()) "" else "（$info）",
                false
            )
            return
        }
        if (!isRemoteSubscription(url)) {
            // 本地/内置订阅没有下载成本，不需要进度提示
            loadingUrl = null
            mSubscriptionAdapter.setLoadingUrl(null)
            clearLoadStatus()
            return
        }
        loadingUrl = url
        mSubscriptionAdapter.setLoadingUrl(url)
        mSubscriptionAdapter.notifyDataSetChanged()
        showLoadStatus("正在加载「${displayName(subscription)}」…", true)
        ApiConfig.get().prefetchConfig(url, object : ApiConfig.PrefetchCallback {
            override fun onPrefetchProgress(stage: String) {
                if (round != loadRound) return
                showLoadStatus("「${displayName(subscription)}」$stage", true)
            }

            override fun onPrefetchDone(success: Boolean, message: String) {
                if (round != loadRound) return
                loadingUrl = null
                mSubscriptionAdapter.setLoadingUrl(null)
                mSubscriptionAdapter.notifyDataSetChanged()
                if (success) {
                    val detail = if (TextUtils.isEmpty(message)) "" else "（$message）"
                    showLoadStatus("「${displayName(subscription)}」已加载完成$detail", false)
                } else {
                    showLoadStatus("「${displayName(subscription)}」加载失败：$message", false, true)
                }
            }
        })
    }

    /** 刷新标题栏下方的加载状态条（running=true 显示滚动进度条，false 显示结果后自动收起） */
    private fun showLoadStatus(text: String, running: Boolean, error: Boolean = false) {
        if (isFinishing || isDestroyed) return
        loadHandler.removeCallbacks(hideLoadStatusTask)
        mBinding.llLoadStatus.visibility = View.VISIBLE
        mBinding.pbLoad.visibility = if (running) View.VISIBLE else View.GONE
        mBinding.tvLoadStatus.text = text
        val colorRes = when {
            error -> R.color.red
            running -> R.color.text_sub_foreground
            else -> R.color.check_ok
        }
        mBinding.tvLoadStatus.setTextColor(ContextCompat.getColor(this, colorRes))
        if (!running) {
            // 结束那一句只停留几秒，别一直占位置；失败提示多留一会儿便于看清原因
            loadHandler.postDelayed(hideLoadStatusTask, if (error) 6000 else 2500)
        }
    }

    private fun clearLoadStatus() {
        loadHandler.removeCallbacks(hideLoadStatusTask)
        if (isFinishing || isDestroyed) return
        mBinding.llLoadStatus.visibility = View.GONE
        mBinding.pbLoad.visibility = View.GONE
    }

    /** 标题栏「检测订阅」：按 TVBox 自己的加载链路逐个校验订阅能否真正加载 */
    private fun confirmSubscriptionCheck() {
        if (checker.isRunning) {
            ToastUtils.showLong("检测正在进行中，可点状态条右侧的「停止」结束")
            return
        }
        val checkable = mSubscriptions.filter { isCheckable(it.url) }
        if (checkable.isEmpty()) {
            ToastUtils.showLong("没有可检测的订阅")
            return
        }
        XPopup.Builder(this)
            .asConfirm(
                "检测订阅",
                "将按 TVBox 加载订阅的方式逐个校验 ${checkable.size} 个订阅（含解密与配置解析），检查能否真正加载。\n检测在后台进行，切到其他页面也会继续；需要中断时点状态条右侧的「停止」。"
            ) {
                startSubscriptionCheck(checkable)
            }
            .show()
    }

    private fun startSubscriptionCheck(list: List<Subscription>) {
        if (!checker.start(list)) {
            ToastUtils.showLong("检测未能启动，请稍后重试")
            return
        }
        refreshCheckStatus()
    }

    private fun stopSubscriptionCheck() {
        if (!checker.isRunning) return
        checker.stop()
        ToastUtils.showLong("已停止检测")
    }

    /**
     * 顶部检测状态条 + 每行的检测状态。
     * 检测过程中实时显示「检测中 3/12 · 订阅名」，结束后变成本轮汇总，点一下能看详情。
     */
    private fun refreshCheckStatus() {
        if (isFinishing || isDestroyed) return
        if (!checker.isRunning && !checker.hasResult()) {
            mBinding.llCheckStatus.visibility = View.GONE
            return
        }
        mBinding.llCheckStatus.visibility = View.VISIBLE
        val total = checker.total
        val done = checker.doneCount
        if (checker.isRunning) {
            mBinding.tvCheckStop.text = "停止"
            mBinding.tvCheckStop.visibility = View.VISIBLE
            mBinding.pbCheck.max = if (total > 0) total else 1
            mBinding.pbCheck.progress = done
            val current = checker.currentName
            mBinding.tvCheckStatus.text = if (total > 0) {
                "检测中 $done/$total" + if (current.isNotEmpty()) " · $current" else ""
            } else {
                "检测中…"
            }
        } else {
            // 结束后按钮复用为「清除不可用」：有失败项才出现
            if (checker.failCount > 0) {
                mBinding.tvCheckStop.text = "清除不可用"
                mBinding.tvCheckStop.visibility = View.VISIBLE
            } else {
                mBinding.tvCheckStop.visibility = View.GONE
            }
            mBinding.pbCheck.max = if (total > 0) total else 1
            mBinding.pbCheck.progress = done
            val seconds = (checker.costMs / 1000).coerceAtLeast(0)
            val timeText = if (checker.savedAt > 0) formatCheckTime(checker.savedAt) else ""
            mBinding.tvCheckStatus.text = buildString {
                when {
                    checker.isStopped -> append("检测已停止：")
                    timeText.isNotEmpty() -> append("上次检测 ").append(timeText).append("：")
                    else -> append("上次检测：")
                }
                append("可用 ").append(checker.okCount)
                append(" · 不可用 ").append(checker.failCount)
                if (seconds > 0) append("（${seconds}s）")
                append(" · 点此查看详情")
            }
        }
        // 行内的等待/检测中/可用/不可用状态
        mSubscriptionAdapter.notifyDataSetChanged()
    }

    override fun onCheckChanged() {
        refreshCheckStatus()
    }

    override fun onCheckFinished() {
        if (isFinishing || isDestroyed) return
        // 用户手动停止的不弹结果，状态条上已经写明「已停止」
        if (checker.isStopped) return
        checker.consumeResult()
        reorderByCheckResult()
        showCheckResultDialog()
    }

    override fun onResume() {
        super.onResume()
        // 上次的检测结果从本地恢复，进页面就能看到每行的可用状态
        checker.restore()
        // 已经删掉的订阅不该继续占着统计数字
        checker.retainResults(mSubscriptions.mapNotNull { it.url })
        // 回到页面时先清掉上一轮的状态条（可能还停着「正在缓存」，其实早就跑完了）
        clearLoadStatus()
        checker.addListener(this)
        SubsCacheManager.get().addListener(cacheListener)
        refreshCheckStatus()
        // 页面重建后，把还在跑的缓存任务重新显示出来
        mSubscriptionAdapter.notifyDataSetChanged()
        updateCacheStatusBar()
        // 检测在后台跑完、页面当时不在前台：回来后补上重排与结果
        if (!checker.isRunning && checker.isResultPending) {
            checker.consumeResult()
            reorderByCheckResult()
            showCheckResultDialog()
        }
    }

    /** 内置本地配置依赖本地服务/文件，检测不出真实可用性，跳过 */
    private fun isCheckable(url: String?): Boolean {
        val value = url?.trim().orEmpty()
        if (value.isEmpty()) return false
        return !value.startsWith("clan://localhost/")
    }

    private fun displayName(subscription: Subscription): String {
        val name = subscription.name?.trim().orEmpty()
        if (name.isNotEmpty()) return name
        return try {
            Uri.parse(subscription.url).host ?: subscription.url.orEmpty()
        } catch (th: Throwable) {
            subscription.url.orEmpty()
        }
    }

    /**
     * 检测完把可用订阅排到前面，异常项沉到末尾；未检测的排在两者之间。
     * 组内保持原有顺序（稳定排序），置顶与当前选中的优先级仍由 SubscriptionAdapter 保证。
     */
    private fun reorderByCheckResult() {
        val items = checker.snapshot()
        if (items.isEmpty()) return
        val status = HashMap<String, Int>()
        for (item in items) {
            status[subscriptionKey(item.url)] = when (item.state) {
                SubscriptionChecker.STATE_OK -> 0
                SubscriptionChecker.STATE_FAIL -> 2
                else -> 1
            }
        }
        val reordered = mSubscriptions.sortedBy { status[subscriptionKey(it.url)] ?: 1 }
        mSubscriptions.clear()
        mSubscriptions.addAll(reordered)
        mSubscriptionAdapter.setNewData(mSubscriptions)
        Hawk.put<List<Subscription>?>(HawkConfig.SUBSCRIPTIONS, mSubscriptions)
    }

    private fun formatCheckTime(timestamp: Long): String {
        return try {
            java.text.SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
                .format(java.util.Date(timestamp))
        } catch (th: Throwable) {
            ""
        }
    }

    /** 「清除不可用」：删掉检测失败且没在使用的订阅 */
    private fun confirmRemoveUnavailable() {
        if (checker.isRunning) {
            ToastUtils.showLong("检测进行中，请先等待或停止")
            return
        }
        val failedUrls = HashSet<String>()
        for (item in checker.snapshot()) {
            if (item.state == SubscriptionChecker.STATE_FAIL) failedUrls.add(item.url)
        }
        if (failedUrls.isEmpty()) {
            ToastUtils.showShort("没有检测到不可用的订阅")
            return
        }
        val targets = mSubscriptions.filter { sub ->
            val url = sub.url
            url != null && failedUrls.contains(url) && !sub.isChecked && url != mSelectedUrl && !sub.isBuiltIn
        }
        if (targets.isEmpty()) {
            ToastUtils.showLong("不可用的订阅都是当前使用或内置的，未删除")
            return
        }
        val protectedCount = failedUrls.size - targets.size
        val message = buildString {
            append("将删除 ").append(targets.size).append(" 个检测为不可用的订阅：")
            for (sub in targets.take(8)) {
                append("\n· ").append(sub.name)
            }
            if (targets.size > 8) append("\n…")
            if (protectedCount > 0) {
                append("\n\n已跳过 ").append(protectedCount).append(" 个当前使用或内置的订阅")
            }
            append("\n\n删除后不可撤销。")
        }
        XPopup.Builder(this)
            .asConfirm("清除不可用订阅", message) {
                removeUnavailableSubscriptions(targets)
            }
            .setConfirmText("删除")
            .show()
    }

    private fun removeUnavailableSubscriptions(targets: List<Subscription>) {
        if (targets.isEmpty()) return
        val urls = ArrayList<String>()
        for (sub in targets) {
            val url = sub.url
            if (url != null) urls.add(url)
        }
        mSubscriptions.removeAll { sub -> sub.url != null && urls.contains(sub.url) }
        // 同步清掉检测记录与持久化数据，否则下次打开又把已删的源显示回来
        checker.removeResults(urls)
        checker.consumeResult()
        mSubscriptionAdapter.setNewData(mSubscriptions)
        Hawk.put<List<Subscription>?>(HawkConfig.SUBSCRIPTIONS, mSubscriptions)
        refreshCheckStatus()
        ToastUtils.showLong("已删除 ${targets.size} 个不可用订阅")
    }

    private fun showCheckResultDialog() {
        if (isFinishing || isDestroyed) return
        val items = checker.snapshot()
        if (items.isEmpty()) {
            ToastUtils.showLong("还没有检测结果")
            return
        }
        val total = items.size
        val okCount = checker.okCount
        val badList = items.filter { it.state == SubscriptionChecker.STATE_FAIL }
        val uncheckedCount = mSubscriptions.size - total
        val seconds = (checker.costMs / 1000).coerceAtLeast(0)
        val timeText = if (checker.savedAt > 0) formatCheckTime(checker.savedAt) else ""
        val text = buildString {
            append("检测 $total 个订阅")
            if (timeText.isNotEmpty()) append("（").append(timeText).append("）")
            if (uncheckedCount > 0) append("，另有 $uncheckedCount 个内置配置未检测")
            append("\n可用 $okCount 个，异常 ${badList.size} 个")
            if (seconds > 0) append("（耗时 ${seconds}s）")
            if (badList.isEmpty()) {
                append("\n\n全部订阅可用。")
            } else {
                append("\n\n异常订阅：")
                for (item in badList) {
                    append("\n× ").append(item.name).append("\n     ").append(item.detail)
                }
            }
            if (badList.isNotEmpty()) {
                append("\n\n可用订阅已排到列表前面，异常项沉到末尾。")
            }
            append("\n（长按文字可选中复制）")
        }
        val builder = android.app.AlertDialog.Builder(this)
            .setTitle("订阅检测结果")
            .setMessage(text)
            .setPositiveButton("复制结果") { _: android.content.DialogInterface, _: Int ->
                ClipboardUtils.copyText(text)
                ToastUtils.showShort("已复制检测结果")
            }
            .setNegativeButton("关闭", null)
        if (badList.isNotEmpty()) {
            builder.setNeutralButton("清除不可用") { _: android.content.DialogInterface, _: Int ->
                confirmRemoveUnavailable()
            }
        }
        val dialog = builder.create()
        dialog.show()
        dialog.findViewById<android.widget.TextView>(android.R.id.message)?.setTextIsSelectable(true)
    }

    private fun confirmSubscriptionCleanup() {
        XPopup.Builder(this)
            .asConfirm(
                "清理订阅",
                "将删除重复、格式错误和返回空内容的导入订阅。内置订阅、当前使用中的订阅及网络请求失败的订阅会保留。"
            ) {
                cleanupSubscriptions()
            }
            .show()
    }

    private fun cleanupSubscriptions() {
        var removed = removeDuplicateSubscriptions()
        val remoteSubscriptions = ArrayList<Subscription>()
        for (subscription in mSubscriptions.toList()) {
            if (isProtectedSubscription(subscription) || isLocalSubscription(subscription.url)) {
                continue
            }
            if (!isRemoteSubscription(subscription.url)) {
                mSubscriptions.remove(subscription)
                removed++
            } else {
                remoteSubscriptions.add(subscription)
            }
        }
        if (remoteSubscriptions.isEmpty()) {
            finishSubscriptionCleanup(removed, 0)
            return
        }
        ToastUtils.showShort("正在检查 ${remoteSubscriptions.size} 个订阅")
        showLoadingDialog()
        checkRemoteSubscriptions(remoteSubscriptions, 0, removed, 0)
    }

    private fun checkRemoteSubscriptions(
        subscriptions: List<Subscription>,
        index: Int,
        removed: Int,
        unavailable: Int
    ) {
        if (index >= subscriptions.size) {
            dismissLoadingDialog()
            finishSubscriptionCleanup(removed, unavailable)
            return
        }
        val subscription = subscriptions[index]
        OkGo.get<String>(subscription.url)
            .tag(CLEANUP_SUBSCRIPTIONS_TAG)
            .execute(object : AbsCallback<String?>() {
                override fun convertResponse(response: okhttp3.Response): String {
                    return response.body()!!.string()
                }

                override fun onSuccess(response: Response<String?>) {
                    val isEmpty = response.body().isNullOrBlank()
                    val removedNow = if (isEmpty && canRemoveSubscription(subscription)) {
                        mSubscriptions.remove(subscription)
                        1
                    } else {
                        0
                    }
                    checkRemoteSubscriptions(subscriptions, index + 1, removed + removedNow, unavailable)
                }

                override fun onError(response: Response<String?>) {
                    super.onError(response)
                    checkRemoteSubscriptions(subscriptions, index + 1, removed, unavailable + 1)
                }
            })
    }

    private fun finishSubscriptionCleanup(removed: Int, unavailable: Int) {
        mSubscriptionAdapter.setNewData(mSubscriptions)
        Hawk.put<List<Subscription>?>(HawkConfig.SUBSCRIPTIONS, mSubscriptions)
        val message = if (unavailable > 0) {
            "已清理 $removed 项，$unavailable 项网络异常已保留"
        } else {
            "已清理 $removed 项订阅"
        }
        ToastUtils.showLong(message)
    }

    private fun removeDuplicateSubscriptions(): Int {
        val retained = LinkedHashMap<String, Subscription>()
        var removed = 0
        for (subscription in mSubscriptions.toList()) {
            val key = subscriptionKey(subscription.url)
            if (key.isEmpty()) {
                continue
            }
            val existing = retained[key]
            if (existing == null) {
                retained[key] = subscription
            } else if (!isProtectedSubscription(subscription)) {
                mSubscriptions.remove(subscription)
                removed++
            } else if (!isProtectedSubscription(existing)) {
                mSubscriptions.remove(existing)
                retained[key] = subscription
                removed++
            }
        }
        return removed
    }

    private fun hasDuplicateSubscription(url: String): Boolean {
        val key = subscriptionKey(url)
        return key.isNotEmpty() && mSubscriptions.any { subscriptionKey(it.url) == key }
    }

    private fun isProtectedSubscription(subscription: Subscription): Boolean {
        val selectedKey = subscriptionKey(mSelectedUrl)
        return subscription.isBuiltIn || subscription.isChecked ||
            (selectedKey.isNotEmpty() && subscriptionKey(subscription.url) == selectedKey)
    }

    private fun canRemoveSubscription(subscription: Subscription): Boolean {
        return mSubscriptions.contains(subscription) && !isProtectedSubscription(subscription)
    }

    private fun isLocalSubscription(url: String): Boolean {
        val value = url.trim()
        return value.startsWith("clan://") || value.startsWith("content://") || value.startsWith("file://")
    }

    private fun isRemoteSubscription(url: String): Boolean {
        val uri = Uri.parse(url.trim())
        return (uri.scheme.equals("http", true) || uri.scheme.equals("https", true)) && !uri.host.isNullOrEmpty()
    }

    private fun subscriptionKey(url: String): String {
        val value = url.trim()
        val uri = Uri.parse(value)
        val scheme = uri.scheme?.toLowerCase(Locale.ROOT) ?: return value
        val host = uri.host?.toLowerCase(Locale.ROOT) ?: return value
        if (scheme != "http" && scheme != "https") {
            return value
        }
        val port = if (uri.port == -1) "" else ":${uri.port}"
        val path = uri.encodedPath?.trimEnd('/') ?: ""
        val query = uri.encodedQuery?.let { "?$it" } ?: ""
        return "$scheme://$host$port$path$query"
    }

    private fun initBottomNavigation() {
        val bottomNavigation = findViewById<NavigationBarView>(R.id.bottom_nav)
        bottomNavigation.selectedItemId = R.id.navigation_subscription
        bottomNavigation.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.navigation_subscription -> true
                R.id.navigation_collect -> {
                    startActivity(Intent(this, CollectActivity::class.java))
                    overridePendingTransition(0, 0)
                    finish()
                    false
                }
                R.id.navigation_live -> {
                    startActivity(Intent(this, LiveActivity::class.java))
                    overridePendingTransition(0, 0)
                    finish()
                    false
                }
                R.id.navigation_setting -> {
                    startActivity(Intent(this, SettingActivity::class.java))
                    overridePendingTransition(0, 0)
                    finish()
                    false
                }
                R.id.navigation_home,
                R.id.navigation_dashboard -> {
                    destinationAfterFinish = item.itemId
                    finish()
                    false
                }
                else -> false
            }
        }
    }

    override fun onPause() {
        super.onPause()
        // 只取消界面刷新，不断检测：检测本身在应用级单例里跑，切页面/回桌面都继续
        checker.removeListener(this)
        SubsCacheManager.get().removeListener(cacheListener)
        // 更新缓存。注意 mSelectedUrl 为空时绝对不能写：那会把首页正在用的数据源地址清掉，
        // 下次冷启动 loadConfig 直接以"地址为空"收场，首页一片空白。
        if (!TextUtils.isEmpty(mSelectedUrl)) {
            Hawk.put(HawkConfig.API_URL, mSelectedUrl)
        }
        Hawk.put<List<Subscription>?>(HawkConfig.SUBSCRIPTIONS, mSubscriptions)
    }

    override fun finish() {
        val destination = destinationAfterFinish
        val switched = !TextUtils.isEmpty(mSelectedUrl) && mBeforeUrl != mSelectedUrl
        // 换了订阅，或者当前订阅被重新缓存过，首页都得按新配置重新解析一次
        val reload = switched || cacheRefreshPending
        if (destination != null || reload) {
            val intent = Intent(this, MainActivity::class.java)
            intent.putExtra(MainActivity.EXTRA_START_DESTINATION, destination ?: R.id.navigation_home)
            if (reload) {
                // 切换了订阅源: 配置已写盘, 让首页直接走本地缓存秒开, 后台再静默刷新
                intent.putExtra(IntentKey.CACHE_CONFIG_CHANGED, true)
                intent.flags = Intent.FLAG_ACTIVITY_CLEAR_TASK
                // 先把订阅地址写盘, 再作废内存里的旧订阅状态。
                // 不作废的话, 新配置解析完之前的那几秒里, 首页标签、站点推荐、
                // 聚合搜索用的还都是上一个订阅的站点列表 —— 就是「切了订阅还是旧内容」。
                Hawk.put(HawkConfig.API_URL, mSelectedUrl)
                Hawk.put<List<Subscription>?>(HawkConfig.SUBSCRIPTIONS, mSubscriptions)
                ApiConfig.get().resetForSwitch()
            } else {
                intent.flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            startActivity(intent)
            overridePendingTransition(0, 0)
        }
        super.finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        OkGo.getInstance().cancelTag("get_subscription")
        OkGo.getInstance().cancelTag(CLEANUP_SUBSCRIPTIONS_TAG)
        loadHandler.removeCallbacksAndMessages(null)
        // 检测请求不打 tag、也不在这里取消：离开页面后它还要继续跑完
    }
}
