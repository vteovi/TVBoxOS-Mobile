package com.github.tvbox.osc.ui.activity

import android.content.DialogInterface
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import androidx.recyclerview.widget.DiffUtil
import com.blankj.utilcode.util.ToastUtils
import com.github.tvbox.osc.R
import com.github.tvbox.osc.api.ApiConfig
import com.github.tvbox.osc.base.BaseVbActivity
import com.github.tvbox.osc.bean.IJKCode
import com.github.tvbox.osc.constant.IntentKey
import com.github.tvbox.osc.databinding.ActivitySettingBinding
import com.github.tvbox.osc.ui.adapter.SelectDialogAdapter
import com.github.tvbox.osc.ui.adapter.SelectDialogAdapter.SelectDialogInterface
import com.github.tvbox.osc.ui.dialog.BackupDialog
import com.github.tvbox.osc.ui.dialog.LiveApiDialog
import com.github.tvbox.osc.ui.dialog.ResetAppDialog
import com.github.tvbox.osc.ui.dialog.SelectDialog
import com.github.tvbox.osc.util.FastClickCheckUtil
import com.github.tvbox.osc.util.ExternalPlayerHelper
import com.github.tvbox.osc.util.AppResetHelper
import com.github.tvbox.osc.util.BackupManager
import com.github.tvbox.osc.util.FileUtils
import com.github.tvbox.osc.util.HawkConfig
import com.github.tvbox.osc.util.HistoryHelper
import com.github.tvbox.osc.util.OkGoHelper
import com.github.tvbox.osc.util.py.NativePythonEngine
import com.github.tvbox.osc.util.PlayerHelper
import com.github.tvbox.osc.util.PosterStyleHelper
import com.github.tvbox.osc.util.LocalImport
import com.github.tvbox.osc.util.Utils
import android.app.Activity
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.result.contract.ActivityResultContract
import com.blankj.utilcode.util.AppUtils
import com.github.tvbox.osc.base.App
import com.github.tvbox.osc.data.AppDataManager
import com.lxj.xpopup.XPopup
import com.orhanobut.hawk.Hawk
import okhttp3.HttpUrl
import org.json.JSONObject
import tv.danmaku.ijk.media.player.IjkMediaPlayer
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * @author pj567
 * @date :2020/12/23
 * @description:
 */
class SettingActivity : BaseVbActivity<ActivitySettingBinding>() {

    private companion object {
        const val REQUEST_IMPORT_LIVE_SOURCE = 9203
    }

    private val backupSaf = registerForActivityResult(
        object : ActivityResultContract<String, Uri?>() {
            override fun createIntent(context: Context, input: String): Intent =
                Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    setType("application/json")
                    putExtra(Intent.EXTRA_TITLE, input)
                }

            override fun parseResult(resultCode: Int, intent: Intent?): Uri? =
                if (resultCode == Activity.RESULT_OK) intent?.data else null
        }
    ) { uri -> uri?.let { doBackupToUri(it) } }

    private val restoreSaf = registerForActivityResult(
        object : ActivityResultContract<Unit, Uri?>() {
            override fun createIntent(context: Context, input: Unit): Intent =
                Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    setType("application/json")
                }

            override fun parseResult(resultCode: Int, intent: Intent?): Uri? =
                if (resultCode == Activity.RESULT_OK) intent?.data else null
        }
    ) { uri -> uri?.let { doRestoreFromUri(it) } }

    private fun doBackupToUri(uri: Uri) {
        try {
            val tmpFile = File(cacheDir, "tvbox_backup.json")
            if (BackupManager.exportBackup(tmpFile)) {
                contentResolver.openOutputStream(uri)?.use { os ->
                    FileInputStream(tmpFile).use { it.copyTo(os) }
                }
                ToastUtils.showShort("备份成功")
            } else {
                ToastUtils.showShort("备份失败")
            }
        } catch (e: Throwable) {
            e.printStackTrace()
            ToastUtils.showShort("备份失败: ${e.message}")
        } finally {
            File(cacheDir, "tvbox_backup.json").delete()
        }
    }

    private fun doRestoreFromUri(uri: Uri) {
        val tmpFile = File(cacheDir, "tvbox_restore.json")
        try {
            contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tmpFile).use { input.copyTo(it) }
            }
            if (BackupManager.importBackup(tmpFile)) {
                ToastUtils.showShort("恢复成功,即将重启应用!")
                Handler(Looper.getMainLooper()).postDelayed({ AppUtils.relaunchApp(true) }, 2000)
            } else {
                ToastUtils.showShort("恢复失败:文件格式错误")
            }
        } catch (e: Throwable) {
            e.printStackTrace()
            ToastUtils.showShort("恢复失败: ${e.message}")
        } finally {
            tmpFile.delete()
        }
    }

    private var homeRec = Hawk.get(HawkConfig.HOME_REC, 0)
    private var dnsOpt = Hawk.get(HawkConfig.DOH_URL, 0)
    private var currentLiveApi = Hawk.get(HawkConfig.LIVE_URL, "")
    private var posterSize = Hawk.get(HawkConfig.POSTER_SIZE, 1)
    private var posterStyle = PosterStyleHelper.getStyle()
    private var showViewSwitch = Hawk.get(HawkConfig.SHOW_VIEW_SWITCH, false)
    override fun init() {

        mBinding.titleBar.leftView.setOnClickListener { onBackPressed() }
        mBinding.tvMediaCodec.text = Hawk.get(HawkConfig.IJK_CODEC, "")

        mBinding.tvDns.text = OkGoHelper.dnsHttpsList[Hawk.get(HawkConfig.DOH_URL, 0)]
        mBinding.tvHomeRec.text = getHomeRecName(Hawk.get(HawkConfig.HOME_REC, 0))
        mBinding.tvPosterSize.text = getPosterSizeName(Hawk.get(HawkConfig.POSTER_SIZE, 1))
        mBinding.tvHistoryNum.text =
            HistoryHelper.getHistoryNumName(Hawk.get(HawkConfig.HISTORY_NUM, 0))
        mBinding.tvScaleType.text = PlayerHelper.getScaleName(Hawk.get(HawkConfig.PLAY_SCALE, 0))
        mBinding.tvPlay.text = PlayerHelper.getPlayerName(Hawk.get(HawkConfig.PLAY_TYPE, 0))
        mBinding.tvExternalPlayer.text = ExternalPlayerHelper.displayName(
            Hawk.get(HawkConfig.EXTERNAL_PLAYER_PKG, "") ?: "",
            Hawk.get(HawkConfig.EXTERNAL_PLAYER_LABEL, "") ?: ""
        )
        mBinding.tvRenderType.text =
            PlayerHelper.getRenderName(Hawk.get(HawkConfig.PLAY_RENDER, 0))

        mBinding.tvLiveApi.text = shortSourceName(currentLiveApi, "跟随订阅")

        mBinding.switchPrivateBrowsing.setChecked(Hawk.get(HawkConfig.PRIVATE_BROWSING, false))
        mBinding.llPrivateBrowsing.setOnClickListener { view: View? ->
            val newConfig = !Hawk.get(HawkConfig.PRIVATE_BROWSING, false)
            mBinding.switchPrivateBrowsing.setChecked(newConfig)
            Hawk.put(HawkConfig.PRIVATE_BROWSING, newConfig)
        }

        // 海报样式：竖向 / 横向 / 瀑布流（原来的「横版海报」开关）
        mBinding.tvPosterStyle.text = PosterStyleHelper.name(posterStyle)
        mBinding.llPosterStyle.setOnClickListener { v: View? ->
            FastClickCheckUtil.check(v)
            val types = ArrayList<Int>()
            types.add(PosterStyleHelper.STYLE_PORTRAIT)
            types.add(PosterStyleHelper.STYLE_LANDSCAPE)
            types.add(PosterStyleHelper.STYLE_WATERFALL)
            val dialog = SelectDialog<Int>(this@SettingActivity)
            dialog.setTip("海报样式")
            dialog.setAdapter(object : SelectDialogInterface<Int?> {
                override fun click(value: Int?, pos: Int) {
                    val style = value ?: PosterStyleHelper.STYLE_PORTRAIT
                    // setStyle 内部会失效缓存、重算海报解码尺寸
                    PosterStyleHelper.setStyle(style)
                    mBinding.tvPosterStyle.text = PosterStyleHelper.name(style)
                }

                override fun getDisplay(value: Int?): String {
                    return PosterStyleHelper.name(value ?: PosterStyleHelper.STYLE_PORTRAIT)
                }
            }, object : DiffUtil.ItemCallback<Int>() {
                override fun areItemsTheSame(oldItem: Int, newItem: Int): Boolean {
                    return oldItem == newItem
                }

                override fun areContentsTheSame(oldItem: Int, newItem: Int): Boolean {
                    return oldItem == newItem
                }
            }, types, PosterStyleHelper.getStyle())
            dialog.show()
        }

        // 首页搜索框右侧的视图切换按钮
        mBinding.switchViewSwitch.setChecked(showViewSwitch)
        mBinding.llViewSwitch.setOnClickListener { view: View? ->
            val newConfig = !Hawk.get(HawkConfig.SHOW_VIEW_SWITCH, false)
            mBinding.switchViewSwitch.setChecked(newConfig)
            Hawk.put(HawkConfig.SHOW_VIEW_SWITCH, newConfig)
        }

        mBinding.llLiveApi.setOnClickListener {
            XPopup.Builder(mContext)
                .autoFocusEditText(false)
                .asCustom(LiveApiDialog(this) { pickLiveSource() })
                .show()
        }

        val defaultBgPlayTypePos = Hawk.get(HawkConfig.BACKGROUND_PLAY_TYPE, 0)
        val bgPlayTypes = ArrayList<String>()
        bgPlayTypes.add("关闭")
        bgPlayTypes.add("开启")
        bgPlayTypes.add("画中画")
        mBinding.tvBackgroundPlayType.text = bgPlayTypes[defaultBgPlayTypePos]
        mBinding.llBackgroundPlay.setOnClickListener { view: View? ->
            FastClickCheckUtil.check(view)
            val dialog = SelectDialog<String>(this@SettingActivity)
            dialog.setTip("请选择")
            dialog.setAdapter(object : SelectDialogInterface<String?> {
                override fun click(value: String?, pos: Int) {
                    mBinding.tvBackgroundPlayType.text = value
                    Hawk.put(HawkConfig.BACKGROUND_PLAY_TYPE, pos)
                }

                override fun getDisplay(name: String?): String {
                    return name?:""
                }
            },SelectDialogAdapter.stringDiff, bgPlayTypes, defaultBgPlayTypePos)
            dialog.show()
        }

        mBinding.tvSpeed.text = Hawk.get(HawkConfig.VIDEO_SPEED, 2.0f).toString()
        mBinding.llPressSpeed.setOnClickListener {
            val types = ArrayList<String>()
            types.add("2.0")
            types.add("3.0")
            types.add("4.0")
            types.add("5.0")
            types.add("6.0")
            types.add("8.0")
            types.add("10.0")
            val defaultPos = types.indexOf(Hawk.get(HawkConfig.VIDEO_SPEED, 2.0f).toString())
            val dialog = SelectDialog<String>(this@SettingActivity)
            dialog.setTip("请选择")
            dialog.setAdapter(object : SelectDialogInterface<String?> {
                override fun click(value: String?, pos: Int) {
                    Hawk.put(HawkConfig.VIDEO_SPEED, value?.toFloat())
                    mBinding.tvSpeed.text = value
                }

                override fun getDisplay(name: String?): String {
                    return name ?: ""
                }
            }, SelectDialogAdapter.stringDiff, types, defaultPos)
            dialog.show()
        }

        mBinding.llBackup.setOnClickListener { v: View? ->
            FastClickCheckUtil.check(v)
            val dialog = BackupDialog(this@SettingActivity, object : BackupDialog.OnActionListener {
                override fun onBackup() {
                    val name = "TVBox-Backup-" +
                        SimpleDateFormat("yyyyMMdd-HHmmss", Locale.getDefault()).format(Date()) + ".json"
                    backupSaf.launch(name)
                }

                override fun onRestore() {
                    restoreSaf.launch(Unit)
                }
            })
            dialog.show()
        }

        mBinding.llDeviceSync.setOnClickListener { v: View? ->
            FastClickCheckUtil.check(v)
            jumpActivity(DeviceSyncActivity::class.java)
        }

        refreshPythonStatus()
        refreshApiUaStatus()

        mBinding.llPython.setOnClickListener { v: View? ->
            FastClickCheckUtil.check(v)
            if (!NativePythonEngine.isAvailable()) {
                ToastUtils.showShort("当前安装包未内置 Python 运行时")
                return@setOnClickListener
            }
            if (NativePythonEngine.isRuntimeReady()) {
                ToastUtils.showShort("Python 运行时就绪，.py 爬虫源可以直接使用")
                return@setOnClickListener
            }
            ToastUtils.showShort("正在初始化 Python 运行时，稍候…")
            Thread {
                // selfCheck 会把失败原因带回来（含 Chaquopy 首次启动的原始异常），
                // 弹窗里可长按复制，不用再让用户去抓 logcat
                val result = NativePythonEngine.selfCheck(this@SettingActivity)
                runOnUiThread {
                    refreshPythonStatus()
                    if (result.startsWith("不可用")) {
                        androidx.appcompat.app.AlertDialog.Builder(this@SettingActivity)
                            .setTitle("Python 运行时不可用")
                            .setMessage(result)
                            .setPositiveButton("知道了", null)
                            .show()
                    } else {
                        ToastUtils.showShort("Python 运行时就绪")
                    }
                }
            }.start()
        }

        mBinding.llApiUa.setOnClickListener { v: View? ->
            FastClickCheckUtil.check(v)
            showUaPicker()
        }

        mBinding.llDns.setOnClickListener { v: View? ->
            FastClickCheckUtil.check(v)
            val dohUrl = Hawk.get(HawkConfig.DOH_URL, 0)
            val dialog = SelectDialog<String>(this@SettingActivity)
            dialog.setTip("请选择安全DNS")
            dialog.setAdapter(object : SelectDialogInterface<String?> {
                override fun click(value: String?, pos: Int) {
                    mBinding.tvDns.text = OkGoHelper.dnsHttpsList[pos]
                    Hawk.put(HawkConfig.DOH_URL, pos)
                    val url = OkGoHelper.getDohUrl(pos)
                    OkGoHelper.dnsOverHttps.setUrl(if (url.isEmpty()) null else HttpUrl.get(url))
                    IjkMediaPlayer.toggleDotPort(pos > 0)
                }

                override fun getDisplay(name: String?): String {
                    return name ?: ""
                }
            },SelectDialogAdapter.stringDiff, OkGoHelper.dnsHttpsList, dohUrl)
            dialog.show()
        }

        mBinding.llMediaCodec.setOnClickListener { v: View? ->
            val ijkCodes = ApiConfig.get().ijkCodes
            if (ijkCodes == null || ijkCodes.size == 0) return@setOnClickListener
            FastClickCheckUtil.check(v)
            var defaultPos = 0
            val ijkSel = Hawk.get(HawkConfig.IJK_CODEC, "")
            for (j in ijkCodes.indices) {
                if (ijkSel == ijkCodes[j].name) {
                    defaultPos = j
                    break
                }
            }
            val dialog = SelectDialog<IJKCode>(this@SettingActivity)
            dialog.setTip("请选择IJK解码")
            dialog.setAdapter(object : SelectDialogInterface<IJKCode?> {
                override fun click(value: IJKCode?, pos: Int) {
                    value?.selected(true)
                    mBinding.tvMediaCodec.text = value?.name
                }

                override fun getDisplay(code: IJKCode?): String {
                    return code?.name ?: ""
                }
            }, object : DiffUtil.ItemCallback<IJKCode>() {
                override fun areItemsTheSame(oldItem: IJKCode, newItem: IJKCode): Boolean {
                    return oldItem === newItem
                }

                override fun areContentsTheSame(oldItem: IJKCode, newItem: IJKCode): Boolean {
                    return oldItem.name.contentEquals(newItem.name)
                }
            }, ijkCodes, defaultPos)
            dialog.show()
        }

        mBinding.llScale.setOnClickListener { v: View? ->
            FastClickCheckUtil.check(v)
            val defaultPos = Hawk.get(HawkConfig.PLAY_SCALE, 0)
            val players = ArrayList<Int>()
            players.add(0)
            players.add(1)
            players.add(2)
            players.add(3)
            players.add(4)
            players.add(5)
            val dialog = SelectDialog<Int>(this@SettingActivity)
            dialog.setTip("请选择画面缩放")
            dialog.setAdapter(object : SelectDialogInterface<Int?> {
                override fun click(value: Int?, pos: Int) {
                    Hawk.put(HawkConfig.PLAY_SCALE, value)
                    mBinding.tvScaleType.text = value?.let { PlayerHelper.getScaleName(it) }
                }

                override fun getDisplay(value: Int?): String {
                    return PlayerHelper.getScaleName(value ?: 0)
                }
            }, object : DiffUtil.ItemCallback<Int>() {
                override fun areItemsTheSame(oldItem: Int, newItem: Int): Boolean {
                    return oldItem == newItem
                }

                override fun areContentsTheSame(oldItem: Int, newItem: Int): Boolean {
                    return oldItem == newItem
                }
            }, players, defaultPos)
            dialog.show()
        }

        mBinding.llPlay.setOnClickListener { v: View? ->
            FastClickCheckUtil.check(v)
            val playerType = Hawk.get(HawkConfig.PLAY_TYPE, 0)
            var defaultPos = 0
            val players = PlayerHelper.getExistPlayerTypes()
            val renders = ArrayList<Int>()
            for (p in players.indices) {
                renders.add(p)
                if (players[p] == playerType) {
                    defaultPos = p
                }
            }
            val dialog = SelectDialog<Int>(this@SettingActivity)
            dialog.setTip("请选择默认播放器")
            dialog.setAdapter(object : SelectDialogInterface<Int?> {
                override fun click(value: Int?, pos: Int) {
                    val thisPlayerType = players[pos]
                    Hawk.put(HawkConfig.PLAY_TYPE, thisPlayerType)
                    mBinding.tvPlay.text = PlayerHelper.getPlayerName(thisPlayerType)
                    PlayerHelper.init()
                }

                override fun getDisplay(value: Int?): String {
                    return PlayerHelper.getPlayerName(players[value?:0])
                }
            }, object : DiffUtil.ItemCallback<Int>() {
                override fun areItemsTheSame(oldItem: Int, newItem: Int): Boolean {
                    return oldItem == newItem
                }

                override fun areContentsTheSame(oldItem: Int, newItem: Int): Boolean {
                    return oldItem == newItem
                }
            }, renders, defaultPos)
            dialog.show()
        }

        // 外部播放默认播放器：选具体播放器后，点「外部播放」直接拉起，不再询问
        mBinding.llExternalPlayer.setOnClickListener { v: View? ->
            FastClickCheckUtil.check(v)
            showExternalPlayerPicker()
        }

        mBinding.llRender.setOnClickListener { v: View? ->
            FastClickCheckUtil.check(v)
            val defaultPos = Hawk.get(HawkConfig.PLAY_RENDER, 0)
            val renders = ArrayList<Int>()
            renders.add(0)
            renders.add(1)
            val dialog = SelectDialog<Int>(this@SettingActivity)
            dialog.setTip("请选择默认渲染方式")
            dialog.setAdapter(object : SelectDialogInterface<Int?> {
                override fun click(value: Int?, pos: Int) {
                    Hawk.put(HawkConfig.PLAY_RENDER, value)
                    mBinding.tvRenderType.text = PlayerHelper.getRenderName(value?:0)
                    PlayerHelper.init()
                }

                override fun getDisplay(value: Int?): String {
                    return PlayerHelper.getRenderName(value?:0)
                }
            }, object : DiffUtil.ItemCallback<Int>() {
                override fun areItemsTheSame(oldItem: Int, newItem: Int): Boolean {
                    return oldItem == newItem
                }

                override fun areContentsTheSame(oldItem: Int, newItem: Int): Boolean {
                    return oldItem == newItem
                }
            }, renders, defaultPos)
            dialog.show()
        }
        mBinding.llHomeRec.setOnClickListener { v: View? ->
            FastClickCheckUtil.check(v)
            val defaultPos = Hawk.get(HawkConfig.HOME_REC, 0)
            val types = ArrayList<Int>()
            types.add(0)
            types.add(1)
            types.add(2)
            val dialog = SelectDialog<Int>(this@SettingActivity)
            dialog.setTip("主页内容显示")
            dialog.setAdapter(object : SelectDialogInterface<Int?> {
                override fun click(value: Int?, pos: Int) {
                    Hawk.put(HawkConfig.HOME_REC, value)
                    mBinding.tvHomeRec.text = getHomeRecName(value?:0)
                }

                override fun getDisplay(value: Int?): String {
                    return getHomeRecName(value?:0)
                }
            }, object : DiffUtil.ItemCallback<Int>() {
                override fun areItemsTheSame(oldItem: Int, newItem: Int): Boolean {
                    return oldItem == newItem
                }

                override fun areContentsTheSame(oldItem: Int, newItem: Int): Boolean {
                    return oldItem == newItem
                }
            }, types, defaultPos)
            dialog.show()
        }

        mBinding.llPosterSize.setOnClickListener { v: View? ->
            FastClickCheckUtil.check(v)
            val defaultPos = Hawk.get(HawkConfig.POSTER_SIZE, 1)
            val types = ArrayList<Int>()
            types.add(0)
            types.add(1)
            types.add(2)
            val dialog = SelectDialog<Int>(this@SettingActivity)
            dialog.setTip("海报尺寸")
            dialog.setAdapter(object : SelectDialogInterface<Int?> {
                override fun click(value: Int?, pos: Int) {
                    Hawk.put(HawkConfig.POSTER_SIZE, value)
                    mBinding.tvPosterSize.text = getPosterSizeName(value?:1)
                    // 列数变了，海报解码尺寸要按新布局重算
                    com.github.tvbox.osc.ui.adapter.GridAdapter.resetDecodeSize()
                }

                override fun getDisplay(value: Int?): String {
                    return getPosterSizeName(value?:1)
                }
            }, object : DiffUtil.ItemCallback<Int>() {
                override fun areItemsTheSame(oldItem: Int, newItem: Int): Boolean {
                    return oldItem == newItem
                }

                override fun areContentsTheSame(oldItem: Int, newItem: Int): Boolean {
                    return oldItem == newItem
                }
            }, types, defaultPos)
            dialog.show()
        }
        
        mBinding.llHistoryNum.setOnClickListener { v: View? ->
            FastClickCheckUtil.check(v)
            val defaultPos = Hawk.get(HawkConfig.HISTORY_NUM, 0)
            val types = ArrayList<Int>()
            types.add(0)
            types.add(1)
            types.add(2)
            val dialog = SelectDialog<Int>(this@SettingActivity)
            dialog.setTip("保留历史记录数量")
            dialog.setAdapter(object : SelectDialogInterface<Int?> {
                override fun click(value: Int?, pos: Int) {
                    Hawk.put(HawkConfig.HISTORY_NUM, value)
                    mBinding.tvHistoryNum.text = HistoryHelper.getHistoryNumName(value?:0)
                }

                override fun getDisplay(value: Int?): String {
                    return HistoryHelper.getHistoryNumName(value?:0)
                }
            }, object : DiffUtil.ItemCallback<Int>() {
                override fun areItemsTheSame(oldItem: Int, newItem: Int): Boolean {
                    return oldItem == newItem
                }

                override fun areContentsTheSame(oldItem: Int, newItem: Int): Boolean {
                    return oldItem == newItem
                }
            }, types, defaultPos)
            dialog.show()
        }
        mBinding.llClearCache.setOnClickListener { view: View ->
            XPopup.Builder(this)
                .isDarkTheme(Utils.isDarkTheme())
                .asConfirm("提示", "确定清空吗？") { onClickClearCache(view) }.show()
        }
        mBinding.llResetApp.setOnClickListener {
            ResetAppDialog(this@SettingActivity, object : ResetAppDialog.OnActionListener {
                override fun onReset() {
                    confirmResetApp()
                }
            }).show()
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            mBinding.llTheme.visibility = View.GONE
        }
        val oldTheme = Hawk.get(HawkConfig.THEME_TAG, 0)
        val themes = arrayOf("跟随系统", "浅色", "深色")
        mBinding.tvTheme.text = themes[oldTheme]
        mBinding.llTheme.setOnClickListener(View.OnClickListener { view: View? ->
            FastClickCheckUtil.check(view)
            val types = ArrayList<Int>()
            types.add(0)
            types.add(1)
            types.add(2)
            val dialog = SelectDialog<Int>(this@SettingActivity)
            dialog.setTip("请选择")
            dialog.setAdapter(object : SelectDialogInterface<Int?> {
                override fun click(value: Int?, pos: Int) {
                    mBinding.tvTheme.text = themes[value?:0]
                    Hawk.put(HawkConfig.THEME_TAG, value)
                }

                override fun getDisplay(value: Int?): String {
                    return themes[value?:0]
                }
            }, object : DiffUtil.ItemCallback<Int>() {
                override fun areItemsTheSame(oldItem: Int, newItem: Int): Boolean {
                    return oldItem == newItem
                }

                override fun areContentsTheSame(oldItem: Int, newItem: Int): Boolean {
                    return oldItem == newItem
                }
            }, types, oldTheme)
            dialog.setOnDismissListener { dialog1: DialogInterface? ->
                if (oldTheme != Hawk.get(HawkConfig.THEME_TAG, 0)) {
                    Utils.initTheme()
                    val bundle = Bundle()
                    bundle.putBoolean(IntentKey.CACHE_CONFIG_CHANGED, true)
                    jumpActivity(MainActivity::class.java, bundle)
                }
            }
            dialog.show()
        })

        mBinding.switchVideoPurify.setChecked(Hawk.get(HawkConfig.VIDEO_PURIFY, true))
        // toggle purify video -------------------------------------
        mBinding.llVideoPurify.setOnClickListener { v: View? ->
            FastClickCheckUtil.check(v)
            val newConfig = !Hawk.get(HawkConfig.VIDEO_PURIFY, true)
            mBinding.switchVideoPurify.setChecked(newConfig)
            Hawk.put(HawkConfig.VIDEO_PURIFY, newConfig)
        }
        mBinding.switchIjkCachePlay.setChecked(Hawk.get(HawkConfig.IJK_CACHE_PLAY, false))
        mBinding.llIjkCachePlay.setOnClickListener { v: View? ->
            FastClickCheckUtil.check(v)
            val newConfig = !Hawk.get(HawkConfig.IJK_CACHE_PLAY, false)
            mBinding.switchIjkCachePlay.setChecked(newConfig)
            Hawk.put(HawkConfig.IJK_CACHE_PLAY, newConfig)
        }
    }

    override fun onBackPressed() {
        if (homeRec != Hawk.get(HawkConfig.HOME_REC, 0) || dnsOpt != Hawk.get(
                HawkConfig.DOH_URL,
                0
            ) || currentLiveApi != Hawk.get(HawkConfig.LIVE_URL, "")
            || posterSize != Hawk.get(HawkConfig.POSTER_SIZE, 1)
            || posterStyle != PosterStyleHelper.getStyle()
        ) { // 首页类型/dns/doh/直播源/海报尺寸/海报样式有更改,需重载页面
            //AppManager.getInstance().finishAllActivity()
            if (currentLiveApi == Hawk.get(HawkConfig.LIVE_URL, "")) { //未更改直播源,不需重载api等
                val bundle = Bundle()
                bundle.putBoolean(IntentKey.CACHE_CONFIG_CHANGED, true)
                jumpActivity(MainActivity::class.java, bundle)
            } else {
                jumpActivity(MainActivity::class.java)
            }
            overridePendingTransition(R.anim.fade_in, R.anim.fade_out)
        } else {
            super.onBackPressed()
        }
    }

    /** 内置 UA 预设：都是各家客户端真实发出的串，源站白名单多半就比这几个 */
    private val uaPresetLabels = arrayOf(
        "okhttp/3.15（TVBox · 影视TV）",
        "okhttp/3.12.13（OK影视 3.x）",
        "okhttp/5.5.1（FongMi 当前）",
        "okhttp（只匹配前缀）",
        "Chrome 151 桌面版"
    )

    private val uaPresetValues = arrayOf(
        "okhttp/3.15",
        "okhttp/3.12.13",
        "okhttp/5.5.1",
        "okhttp",
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/151.0.0.0 Safari/537.36"
    )

    /** 先让用户从内置 UA 里挑，最后一项才是自己手输。 */
    private fun showUaPicker() {
        val current = Hawk.get(HawkConfig.API_UA, "") ?: ""
        val labels = ArrayList(uaPresetLabels.toList())
        labels.add("自定义输入…")
        val currentIndex = uaPresetValues.indexOf(current).let { if (it < 0) 0 else it }
        val dialog = SelectDialog<String>(this)
        dialog.setTip("接口 User-Agent")
        dialog.setAdapter(object : SelectDialogInterface<String?> {
            override fun click(value: String?, pos: Int) {
                dialog.dismiss()
                if (pos >= uaPresetValues.size) showUaInputDialog()
                else applyApiUa(uaPresetValues[pos])
            }

            override fun getDisplay(name: String?): String = name ?: ""
        }, SelectDialogAdapter.stringDiff, labels, currentIndex)
        dialog.show()
    }

    /** 自由输入任意 UA，留空即恢复默认。 */
    private fun showUaInputDialog() {
        XPopup.Builder(this@SettingActivity)
            .isDarkTheme(Utils.isDarkTheme())
            .asInputConfirm(
                "自定义 User-Agent",
                "留空恢复默认（okhttp/3.15）；改动后需重新加载订阅",
                Hawk.get(HawkConfig.API_UA, ""),
                "okhttp/3.15",
                { text ->
                    applyApiUa((text ?: "").trim())
                },
                null,
                R.layout.dialog_input
            ).show()
    }

    private fun applyApiUa(ua: String) {
        Hawk.put(HawkConfig.API_UA, ua)
        // OkGo 的全局头是静态的，改完要立刻同步，否则直连源还在用旧的 UA
        OkGoHelper.applyUserAgent()
        refreshApiUaStatus()
        ToastUtils.showShort(if (ua.isEmpty()) "已恢复默认 UA，立即生效" else "已切换为 $ua，立即生效")
    }

    /** 设置页显示自定义接口 UA（空 = 默认 okhttp/3.15）。 */
    private fun refreshApiUaStatus() {
        val ua = Hawk.get(HawkConfig.API_UA, "") ?: ""
        mBinding.tvApiUa.text = when {
            ua.isEmpty() -> "默认"
            ua.startsWith("Mozilla/") -> "Chrome"
            else -> shortSourceName(ua, "默认")
        }
    }

    /** 设置页显示内置 CPython 运行时的状态（未内置 / 点击初始化 / 已就绪）。 */
    private fun refreshPythonStatus() {
        mBinding.tvPythonStatus.text = when {
            !NativePythonEngine.isAvailable() -> "未内置"
            NativePythonEngine.isRuntimeReady() -> "已就绪"
            NativePythonEngine.lastError.isNotEmpty() -> "初始化失败（点击查看原因）"
            else -> "点击初始化"
        }
    }

    private fun pickLiveSource() {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("text/plain", "application/json", "application/octet-stream"))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }, REQUEST_IMPORT_LIVE_SOURCE)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        if (requestCode == REQUEST_IMPORT_LIVE_SOURCE) {
            val name = getDisplayName(uri)
            // 复制到 App 内部私有目录, 以 file:// 路径存储, 重启后仍可读, 无需任何存储权限
            val privateUrl = LocalImport.copyToPrivate(this, uri, "lives", name)
            if (privateUrl == null) {
                ToastUtils.showShort("直播源文件复制失败")
                return
            }
            Hawk.put(HawkConfig.LIVE_URL, privateUrl)
            mBinding.tvLiveApi.text = "本地文件"
            ToastUtils.showShort("直播源已导入")
        }
    }

    private fun getDisplayName(uri: Uri): String {
        var name: String? = null
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) name = cursor.getString(idx)
                }
            }
        } catch (_: Exception) {
        }
        if (name.isNullOrEmpty()) name = uri.lastPathSegment
        if (name.isNullOrEmpty()) name = "live.txt"
        return name!!
    }

    private fun onClickClearCache(v: View) {
        FastClickCheckUtil.check(v)
        val cachePath = FileUtils.getCachePath()
        val cacheDir = File(cachePath)
        if (!cacheDir.exists()) return
        Thread {
            try {
                FileUtils.cleanDirectory(cacheDir)
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }.start()
        ToastUtils.showLong("缓存已清空")
    }

    /**
     * 「重置软件」的二次确认。
     *
     * 说明弹窗关掉之后隔一小段再弹，避免两个窗口叠在一起（第二个会被前一个的退出动画盖住）。
     */
    private fun confirmResetApp() {
        Handler(Looper.getMainLooper()).postDelayed({
            if (isFinishing) return@postDelayed
            XPopup.Builder(this)
                .isDarkTheme(Utils.isDarkTheme())
                .asConfirm(
                    "最后确认",
                    "所有设置、订阅源、观看历史和收藏都会被清除，且无法恢复。\n确定重置吗？"
                ) { doResetApp() }
                .show()
        }, 150)
    }

    /**
     * 真正执行重置：清设置、清历史收藏、清私有目录与缓存目录，然后重启进程。
     *
     * 必须重启：Hawk、数据库、配置缓存都已经清空，但内存里还是旧对象，不重启等于没重置干净。
     */
    private fun doResetApp() {
        AppResetHelper.resetAll(object : AppResetHelper.Callback {
            override fun onFinished(success: Boolean, message: String?) {
                if (isFinishing) return
                ToastUtils.showLong(if (success) "已重置，正在重启…" else (message ?: "重置未完成"))
                Handler(Looper.getMainLooper()).postDelayed({
                    AppUtils.relaunchApp(true)
                }, 1500)
            }
        })
    }

    /**
     * 「外部播放器」选择框：第一项固定是「系统选择器」，后面是设备上**所有**能接住
     * 视频地址的应用（原生 queryIntentActivities 查出来的，不只 MX/VLC 那几个）。
     * 按包名记住选择，点「外部播放」时直接调起它。
     */
    private fun showExternalPlayerPicker() {
        val currentPkg = Hawk.get(HawkConfig.EXTERNAL_PLAYER_PKG, "") ?: ""
        val currentLabel = Hawk.get(HawkConfig.EXTERNAL_PLAYER_LABEL, "") ?: ""
        val packages = ArrayList<String>()
        val labelOf = HashMap<String, String>()
        packages.add("")
        labelOf[""] = "系统选择器（每次点「外部播放」时挑应用）"
        for (player in ExternalPlayerHelper.listVideoPlayers()) {
            if (packages.contains(player.packageName)) continue
            packages.add(player.packageName)
            labelOf[player.packageName] = player.label
        }
        // 选过但设备上已经找不到（卸载了）：仍留一项，让用户看得见并能改回系统选择器
        if (currentPkg.isNotEmpty() && !packages.contains(currentPkg)) {
            packages.add(currentPkg)
            labelOf[currentPkg] = ExternalPlayerHelper.displayName(currentPkg, currentLabel) + " · 当前选择"
        }
        val defaultPos = packages.indexOf(currentPkg).let { if (it < 0) 0 else it }
        val dialog = SelectDialog<String>(this@SettingActivity)
        dialog.setTip("外部播放器")
        dialog.setAdapter(object : SelectDialogInterface<String?> {
            override fun click(value: String?, pos: Int) {
                dialog.dismiss()
                val pkg = packages.getOrNull(pos) ?: ""
                val label = if (pkg.isEmpty()) "" else (labelOf[pkg] ?: "")
                Hawk.put(HawkConfig.EXTERNAL_PLAYER_PKG, pkg)
                Hawk.put(HawkConfig.EXTERNAL_PLAYER_LABEL, label)
                mBinding.tvExternalPlayer.text = ExternalPlayerHelper.displayName(pkg, label)
                ToastUtils.showShort(
                    if (pkg.isEmpty()) "已恢复为每次询问" else "已设为 $label，点「外部播放」直接使用"
                )
            }

            override fun getDisplay(value: String?): String {
                return labelOf[value ?: ""] ?: (value ?: "")
            }
        }, SelectDialogAdapter.stringDiff, packages, defaultPos)
        dialog.show()
    }

    private fun getHomeRecName(type: Int): String {
        return when (type) {
            0 -> "豆瓣热播"
            1 -> "站点推荐"
            else -> "关闭"
        }
    }

    private fun getPosterSizeName(type: Int): String {
        return when (type) {
            0 -> "小"
            2 -> "大"
            else -> "中"
        }
    }

    private fun shortSourceName(value: String, empty: String): String {
        if (value.isEmpty()) return empty
        return if (value.length > 24) value.substring(0, 10) + "..." + value.substring(value.length - 10) else value
    }
}
