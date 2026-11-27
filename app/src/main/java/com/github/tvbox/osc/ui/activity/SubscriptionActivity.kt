package com.github.tvbox.osc.ui.activity

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.text.TextUtils
import android.view.View
import com.blankj.utilcode.util.ClipboardUtils
import com.blankj.utilcode.util.LogUtils
import com.blankj.utilcode.util.ToastUtils
import com.chad.library.adapter.base.BaseQuickAdapter
import com.github.tvbox.osc.R
import com.github.tvbox.osc.api.ApiConfig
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

class SubscriptionActivity : BaseVbActivity<ActivitySubscriptionBinding>() {

    companion object {
        private const val CLEANUP_SUBSCRIPTIONS_TAG = "cleanup_subscriptions"
        private const val CHECK_SUBSCRIPTIONS_TAG = "check_subscriptions"
        private const val REQUEST_OPEN_SUBSCRIPTION_FILE = 9001
    }

    private var mBeforeUrl = Hawk.get(HawkConfig.API_URL, "")
    private var mSelectedUrl = ""
    private var mSubscriptions: MutableList<Subscription> = Hawk.get(HawkConfig.SUBSCRIPTIONS, ArrayList())
    private var mSubscriptionAdapter = SubscriptionAdapter()
    private val mSources: MutableList<Source> = ArrayList()
    private var destinationAfterFinish: Int? = null
    private var pendingLocalChecked = false
    private val checkResults = ArrayList<SubscriptionCheckResult>()
    private var checkLoading: com.lxj.xpopup.impl.LoadingPopupView? = null
    private var checkStartTime = 0L

    private data class SubscriptionCheckResult(
        val name: String,
        val url: String,
        val ok: Boolean,
        val reason: String
    )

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
            LogUtils.d("删除订阅")
            if (view.id == R.id.iv_del) {
                val subscription = mSubscriptions[position]
                if (subscription.isBuiltIn) {
                    ToastUtils.showShort("内置订阅不能删除")
                    return@setOnItemChildClickListener
                }
                if (subscription.isChecked || subscription.url == mSelectedUrl) {
                    ToastUtils.showShort("不能删除当前使用的订阅")
                    return@setOnItemChildClickListener
                }
                XPopup.Builder(this@SubscriptionActivity)
                    .asConfirm("删除订阅", "确定删除订阅吗？") {
                        mSubscriptions.removeAt(position)
                        //删除/选择只刷新,不触发重新排序
                        mSubscriptionAdapter.notifyDataSetChanged()
                    }.show()
            }
        }

        mSubscriptionAdapter.setOnItemClickListener { _: BaseQuickAdapter<*, *>?, _: View?, position: Int ->  //选择订阅
            for (i in mSubscriptions.indices) {
                val subscription = mSubscriptions[i]
                if (i == position) {
                    subscription.setChecked(true)
                    if (mSelectedUrl != subscription.url) {
                        mSelectedUrl = subscription.url
                        // 选中就开始在后台下载这份订阅的配置与爬虫 jar。
                        // 等用户从订阅页回到首页时，配置和 jar 已经在本地，
                        // 省掉「切了订阅还要等几秒」里最大的一块等待。
                        ApiConfig.get().prefetchConfig(subscription.url)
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
                XPopup.Builder(this)
                    .atView(view.findViewById(R.id.tv_name))
                    .hasShadowBg(false)
                    .asAttachList(
                        arrayOf(
                            if (item.isTop) "取消置顶" else "置顶",
                            "重命名",
                            "复制地址"
                        ), null
                    ) { index: Int, _: String? ->
                        when (index) {
                            0 -> {
                                item.isTop = !item.isTop
                                mSubscriptions[position] = item
                                mSubscriptionAdapter.setNewData(mSubscriptions)
                            }
                            1 -> {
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
                            2 -> {
                                ClipboardUtils.copyText(mSubscriptions.get(position).url)
                                ToastUtils.showLong("已复制")
                            }
                        }
                    }.show()
                true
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
            showLoadingDialog()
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
            mSubscriptions.add(Subscription(name, normalizedUrl).setChecked(true))
            ApiConfig.get().prefetchConfig(normalizedUrl)
        } else {
            mSubscriptions.add(Subscription(name, normalizedUrl).setChecked(false))
        }
        return true
    }

    /** 标题栏「检测订阅」：逐个请求远程订阅，看配置还能不能正常拿到 */
    private fun confirmSubscriptionCheck() {
        val remoteCount = mSubscriptions.count { isRemoteSubscription(it.url) }
        if (remoteCount == 0) {
            ToastUtils.showLong("没有可检测的远程订阅")
            return
        }
        XPopup.Builder(this)
            .asConfirm(
                "检测订阅",
                "将逐个请求 $remoteCount 个远程订阅，检查能否正常获取配置。检测期间请保持网络畅通。"
            ) {
                startSubscriptionCheck()
            }
            .show()
    }

    private fun startSubscriptionCheck() {
        checkResults.clear()
        checkStartTime = System.currentTimeMillis()
        val remote = mSubscriptions.filter { isRemoteSubscription(it.url) }
        showCheckLoading(1, remote.size)
        checkSubscriptionAt(remote, 0)
    }

    private fun showCheckLoading(index: Int, total: Int) {
        val text = "正在检测 $index/$total…"
        if (checkLoading == null) {
            checkLoading = XPopup.Builder(this)
                .isLightNavigationBar(true)
                .hasShadowBg(false)
                .asLoading(text)
            checkLoading?.show()
        } else {
            checkLoading?.setTitle(text)
        }
    }

    private fun dismissCheckLoading() {
        checkLoading?.dismiss()
        checkLoading = null
    }

    private fun checkSubscriptionAt(list: List<Subscription>, index: Int) {
        // 检测是串行回调, 中途退出页面后回调还会回来, 不能再去碰已销毁的 View
        if (isFinishing || isDestroyed) return
        if (index >= list.size) {
            dismissCheckLoading()
            reorderByCheckResult()
            showCheckResultDialog()
            return
        }
        showCheckLoading(index + 1, list.size)
        val subscription = list[index]
        OkGo.get<String>(subscription.url)
            .tag(CHECK_SUBSCRIPTIONS_TAG)
            // 单条 8 秒超时: 默认超时太长, 连着几个挂掉的订阅会让整个检测卡几分钟
            .client(com.github.catvod.net.OkHttp.client(8000))
            .execute(object : AbsCallback<String?>() {
                override fun convertResponse(response: okhttp3.Response): String {
                    return response.body()?.string() ?: ""
                }

                override fun onSuccess(response: Response<String?>) {
                    checkResults.add(judgeSubscription(subscription, response.body()))
                    checkSubscriptionAt(list, index + 1)
                }

                override fun onError(response: Response<String?>) {
                    super.onError(response)
                    val code = response.code()
                    val reason = when {
                        code > 0 -> "HTTP $code"
                        response.exception is java.net.SocketTimeoutException -> "连接超时"
                        else -> "连接失败"
                    }
                    checkResults.add(
                        SubscriptionCheckResult(displayName(subscription), subscription.url, false, reason)
                    )
                    checkSubscriptionAt(list, index + 1)
                }
            })
    }

    /** 判断返回内容是不是一份能用的配置 */
    private fun judgeSubscription(subscription: Subscription, body: String?): SubscriptionCheckResult {
        val name = displayName(subscription)
        val url = subscription.url
        if (body.isNullOrBlank()) {
            return SubscriptionCheckResult(name, url, false, "内容为空")
        }
        return try {
            val json = JsonParser.parseString(body)
            if (!json.isJsonObject) {
                return SubscriptionCheckResult(name, url, false, "格式异常（不是 JSON 对象）")
            }
            val obj = json.asJsonObject
            val spiderNode = obj.get("spider")
            val hasSpider = spiderNode != null && !spiderNode.isJsonNull
            val siteCount = (obj.get("sites")?.takeIf { it.isJsonArray }?.asJsonArray)?.size() ?: 0
            val lineCount = (obj.get("urls")?.takeIf { it.isJsonArray }?.asJsonArray)?.size() ?: 0
            val storeCount = (obj.get("storeHouse")?.takeIf { it.isJsonArray }?.asJsonArray)?.size() ?: 0
            val liveCount = (obj.get("lives")?.takeIf { it.isJsonArray }?.asJsonArray)?.size() ?: 0
            if (siteCount == 0 && !hasSpider && lineCount == 0 && storeCount == 0 && liveCount == 0) {
                return SubscriptionCheckResult(name, url, false, "内容异常（缺少 sites/spider 等配置）")
            }
            val detail = when {
                siteCount > 0 -> "可用（$siteCount 个源）"
                lineCount > 0 -> "可用（$lineCount 条线路）"
                storeCount > 0 -> "可用（$storeCount 个仓库）"
                liveCount > 0 -> "可用（$liveCount 个直播源）"
                else -> "可用"
            }
            SubscriptionCheckResult(name, url, true, detail)
        } catch (th: Throwable) {
            SubscriptionCheckResult(name, url, false, "格式异常（JSON 解析失败）")
        }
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
     * 检测完把可用订阅排到前面，异常项沉到末尾；本地/未检测的排在两者之间。
     * 组内保持原有顺序（稳定排序），置顶与当前选中的优先级仍由 SubscriptionAdapter 保证。
     */
    private fun reorderByCheckResult() {
        if (checkResults.isEmpty()) return
        val status = HashMap<String, Int>()
        for (result in checkResults) {
            status[subscriptionKey(result.url)] = if (result.ok) 0 else 2
        }
        val reordered = mSubscriptions.sortedBy { status[subscriptionKey(it.url)] ?: 1 }
        mSubscriptions.clear()
        mSubscriptions.addAll(reordered)
        mSubscriptionAdapter.setNewData(mSubscriptions)
        Hawk.put<List<Subscription>?>(HawkConfig.SUBSCRIPTIONS, mSubscriptions)
    }

    private fun showCheckResultDialog() {
        if (isFinishing || isDestroyed) return
        val total = checkResults.size
        val okCount = checkResults.count { it.ok }
        val badList = checkResults.filter { !it.ok }
        val localCount = mSubscriptions.size - total
        val seconds = ((System.currentTimeMillis() - checkStartTime) / 1000).coerceAtLeast(0)
        val text = buildString {
            append("检测 $total 个远程订阅")
            if (localCount > 0) append("，另有 $localCount 个本地订阅未检测")
            append("\n可用 $okCount 个，异常 ${badList.size} 个")
            if (seconds > 0) append("（耗时 ${seconds}s）")
            if (badList.isEmpty()) {
                append("\n\n全部订阅可用。")
            } else {
                append("\n\n异常订阅：")
                for (item in badList) {
                    append("\n× ").append(item.name).append("\n     ").append(item.reason)
                }
            }
            if (badList.isNotEmpty()) {
                append("\n\n可用订阅已排到列表前面，异常项沉到末尾。")
            }
            append("\n（长按文字可选中复制）")
        }
        val dialog = android.app.AlertDialog.Builder(this)
            .setTitle("订阅检测结果")
            .setMessage(text)
            .setPositiveButton("复制结果") { _: android.content.DialogInterface, _: Int ->
                ClipboardUtils.copyText(text)
                ToastUtils.showShort("已复制检测结果")
            }
            .setNegativeButton("关闭", null)
            .create()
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
        // 更新缓存
        Hawk.put(HawkConfig.API_URL, mSelectedUrl)
        Hawk.put<List<Subscription>?>(HawkConfig.SUBSCRIPTIONS, mSubscriptions)
    }

    override fun finish() {
        val destination = destinationAfterFinish
        if (destination != null || (!TextUtils.isEmpty(mSelectedUrl) && mBeforeUrl != mSelectedUrl)) {
            val intent = Intent(this, MainActivity::class.java)
            intent.putExtra(MainActivity.EXTRA_START_DESTINATION, destination ?: R.id.navigation_home)
            if (mBeforeUrl != mSelectedUrl) {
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
        OkGo.getInstance().cancelTag(CHECK_SUBSCRIPTIONS_TAG)
    }
}
