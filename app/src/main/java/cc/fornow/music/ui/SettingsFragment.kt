package cc.fornow.music.ui

import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.os.Bundle
import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.materialswitch.MaterialSwitch
import cc.fornow.music.App
import cc.fornow.music.BuildConfig
import cc.fornow.music.R
import cc.fornow.music.data.Collect
import cc.fornow.music.data.Enricher
import cc.fornow.music.data.Backup
import cc.fornow.music.data.M3u
import cc.fornow.music.data.Library
import cc.fornow.music.data.MetaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class SettingsFragment : Fragment(R.layout.fragment_settings) {

    private lateinit var minDuration: EditText
    private lateinit var excludeKeywords: EditText
    private lateinit var excludeRegex: EditText
    private lateinit var includeRegex: EditText
    private lateinit var autoEnrich: MaterialSwitch
    private lateinit var libInfo: TextView
    private lateinit var enrichInfo: TextView
    private lateinit var hiddenInfo: TextView
    private lateinit var about: TextView
    private lateinit var collectInfo: TextView
    private lateinit var overlayInfo: TextView
    private lateinit var soundInfo: TextView

    /** 选一份别人导出的 m3u/m3u8 回来，按路径匹配进新歌单 */
    private val pickM3u = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        val act = activity as? AppCompatActivity ?: return@registerForActivityResult
        act.lifecycleScope.launch {
            val bytes = withContext(Dispatchers.IO) {
                runCatching { act.contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
            }
            if (bytes == null || bytes.isEmpty()) {
                Dialogs.toast(act, "读不了这个文件，确认选的是 m3u/m3u8 播放列表")
                return@launch
            }
            val name = runCatching {
                act.contentResolver.query(uri, null, null, null, null)?.use { c ->
                    val i = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (i >= 0 && c.moveToFirst()) c.getString(i) else null
                }
            }.getOrNull().orEmpty()
            val r = withContext(Dispatchers.IO) {
                runCatching { M3u.importBytes(bytes, name) }
                    .getOrElse { M3u.ImportResult(null, 0, 0, "导入失败：${it.message}") }
            }
            Dialogs.toast(act, r.msg)
            if (r.matched > 0) {
                // 收藏/歌单页的数据来自 Collect，让它重读一遍
                runCatching { (activity as? MainActivity)?.refreshLibraryViews() }
                runCatching { reloadSettingsUi() }
            }
        }
    }

    /** 选一份备份 JSON 回来 */
    private val pickBackup = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@registerForActivityResult
        val act = activity as? AppCompatActivity ?: return@registerForActivityResult
        act.lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching {
                    act.contentResolver.openInputStream(uri)?.use { String(it.readBytes(), Charsets.UTF_8) }
                }.getOrNull()
            }
            if (text.isNullOrBlank()) {
                Dialogs.toast(act, "读不了这个文件，确认选的是导出的备份 JSON")
                return@launch
            }
            val r = withContext(Dispatchers.IO) {
                runCatching { Backup.restore(act, text) }
                    .getOrElse { Backup.Result(false, "恢复失败：${it.message}") }
            }
            Dialogs.toast(act, r.msg)
            if (r.ok) {
                // 设置/收藏/歌单/补全全都换了一批，界面和曲库都要重读
                runCatching { reloadSettingsUi() }
                runCatching { refreshInfo() }
                // 备份里可能带着另一套主题色：底栏和整页控件当场按新主色重染，
                // 不然要等下一次 onResume 才变，看起来像没恢复
                runCatching { (activity as? MainActivity)?.applyAccent() }
                // 补全记录是磁盘上的，曲库里每个 Track.meta 还指着恢复前的快照。
                // 不重绑的话歌曲列表/播放页显示的还是旧歌名、旧封面、旧歌词，
                // 用户只会觉得"备份恢复没生效"，非得再重扫一次库才看到变化
                runCatching {
                    Library.refreshMetaAsync(act.lifecycleScope) {
                        (activity as? MainActivity)?.refreshLibraryViews()
                    }
                }
                cc.fornow.music.play.PlayerHub.refreshGain(applyNow = true)
                cc.fornow.music.play.Fade.refresh()
                // 恢复的不只是"设置项里的值"：通知栏歌词、桌面歌词、均衡器都是
                // 真实的运行时状态，只写进 SharedPreferences 的话界面显示"已开启"、
                // 实际一点效果都没有，得手动关一次再开才行。这里按恢复后的设置重挂一遍
                runCatching { cc.fornow.music.play.PlaybackService.INSTANCE?.applyNotifMode() }
                runCatching {
                    val dl = cc.fornow.music.play.DesktopLyrics
                    if (App.settings.desktopLyrics) {
                        if (dl.canDraw(act)) dl.show(act)
                        else {
                            // 没悬浮窗权限就先把开关关掉，别留个"开着但看不见"的状态
                            App.settings.desktopLyrics = false
                            Dialogs.toast(act, "备份里的桌面歌词需要悬浮窗权限，已先关闭")
                        }
                    } else dl.hide()
                }
                runCatching {
                    val eq = cc.fornow.music.play.Eq
                    val wantEq = App.settings.eqEnabled || App.settings.bassBoost > 0
                    if (wantEq) {
                        val sid = cc.fornow.music.play.PlayerHub.exoOrNull?.audioSessionId ?: 0
                        if (sid > 0) eq.attach(sid)
                        // attach 命中"同一个音频会话"时会直接早退，不会重推电平，
                        // 而恢复备份时恰恰就是这种情况（播放器一直在、会话没变）。
                        // 必须显式 applyAll 一次，把恢复出来的 eqBands/bassBoost 真正推上去
                        eq.applyAll()
                    } else eq.release()
                }
            }
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val s = App.settings

        minDuration = view.findViewById(R.id.minDuration)
        excludeKeywords = view.findViewById(R.id.excludeKeywords)
        excludeRegex = view.findViewById(R.id.excludeRegex)
        includeRegex = view.findViewById(R.id.includeRegex)
        autoEnrich = view.findViewById(R.id.autoEnrich)
        libInfo = view.findViewById(R.id.libInfo)
        enrichInfo = view.findViewById(R.id.enrichInfo)
        hiddenInfo = view.findViewById(R.id.hiddenInfo)
        about = view.findViewById(R.id.about)

        minDuration.setText(s.minDurationSec.toString())
        excludeKeywords.setText(s.excludeKeywords)
        excludeRegex.setText(s.excludeRegex)
        includeRegex.setText(s.includeRegex)
        autoEnrich.isChecked = s.autoEnrich
        bindAutoEnrichSwitch()

        about.text = buildString {
            append("小羽音乐 v").append(BuildConfig.VERSION_NAME).append('\n')
            append("作者：fornow").append('\n')
            append("交流群：728403008").append('\n')
            append('\n')
            append("极简本地音乐播放器。只播放本机已有的音频，不上传任何文件。")
            append("联网仅用于：按歌名/歌手搜索准确信息（iTunes、Deezer、网易云、酷狗、MusicBrainz）")
            append("和歌词（网易云、酷狗、lrclib），")
            // 说"不改动原文件"是不对的：应用里有「写入文件标签」，那条是主动改 MP3 标签
            append("结果默认只保存在应用内，不改动原文件（只有你手动点「写入文件标签」时才会写 MP3 标签）。")
            append('\n')
            append("开源协议：GPL-3.0　｜　源码：").append(cc.fornow.music.data.Update.REPO)
        }

        view.findViewById<View>(R.id.btnScan).setOnClickListener {
            if (saveFilters()) rescan()
        }
        view.findViewById<View>(R.id.btnApplyFilter).setOnClickListener {
            if (!saveFilters()) return@setOnClickListener
            snapshot = formKey()
            rebuild { Dialogs.toast(requireContext(), "过滤规则已应用：${Library.tracks.size} 首") }
        }
        view.findViewById<View>(R.id.btnPermission).setOnClickListener {
            if (cc.fornow.music.util.hasAudioPermission(requireContext())) {
                Dialogs.toast(requireContext(), "已获得「音乐和音频」权限，可以直接扫描")
            } else {
                (activity as? MainActivity)?.requestMusicPermission()
            }
        }
        view.findViewById<View>(R.id.btnAllFiles).setOnClickListener { askAllFiles() }
        view.findViewById<View>(R.id.btnNotifSelfCheck).setOnClickListener {
            Dialogs.notifSelfCheck(requireActivity() as AppCompatActivity)
        }
        view.findViewById<View>(R.id.btnCheckUpdate).setOnClickListener { Dialogs.checkUpdate(requireActivity() as AppCompatActivity) }
        view.findViewById<View>(R.id.btnDrive).setOnClickListener {
            Dialogs.openUrl(requireContext(), cc.fornow.music.data.Update.DRIVE_URL)
        }
        view.findViewById<View>(R.id.btnSource).setOnClickListener {
            Dialogs.openUrl(requireContext(), cc.fornow.music.data.Update.REPO_URL)
        }
        view.findViewById<View>(R.id.btnEnrichAll).setOnClickListener { enrichAll() }
        view.findViewById<View>(R.id.btnClearMeta).setOnClickListener { confirmClearMeta() }
        view.findViewById<View>(R.id.btnRestoreHidden).setOnClickListener { restoreHidden() }
        view.findViewById<View>(R.id.btnDuplicates).setOnClickListener { showDuplicates() }
        // 以前均衡器只有播放页「更多」里能进，想调一下得先进播放页
        view.findViewById<View>(R.id.btnEqSettings).setOnClickListener {
            EqPanel.show(requireActivity() as AppCompatActivity)
        }

        collectInfo = view.findViewById(R.id.collectInfo)
        view.findViewById<View>(R.id.btnManagePlaylist).setOnClickListener { managePlaylists() }
        view.findViewById<View>(R.id.btnPruneCollect).setOnClickListener { pruneCollect() }
        view.findViewById<View>(R.id.btnExportM3u).setOnClickListener {
            if (Collect.playlistNames().isEmpty() && Collect.favoritesCount() == 0) {
                Dialogs.toast(requireContext(), "还没有收藏或歌单可以导出")
                return@setOnClickListener
            }
            runCatching { M3u.share(requireActivity() as AppCompatActivity) }
                .onFailure { Dialogs.toast(requireContext(), "导出失败：${it.message}") }
        }
        view.findViewById<View>(R.id.btnImportM3u).setOnClickListener {
            // m3u 没有统一 MIME，别家导出的常被标成 octet-stream，只能放开选
            runCatching { pickM3u.launch(arrayOf("*/*")) }
                .onFailure { Dialogs.toast(requireContext(), "打不开文件选择器：${it.message}") }
        }
        view.findViewById<View>(R.id.btnSpeed).setOnClickListener { Dialogs.playbackSpeed(requireActivity() as AppCompatActivity) }
        view.findViewById<View>(R.id.btnEq).setOnClickListener { EqPanel.show(requireActivity() as AppCompatActivity) }
        view.findViewById<View>(R.id.btnCrossfade).setOnClickListener { cycleCrossfade() }
        view.findViewById<View>(R.id.btnReplayGain).setOnClickListener { toggleReplayGain() }
        view.findViewById<View>(R.id.btnWaveDelay).setOnClickListener { cycleWaveDelay() }
        view.findViewById<View>(R.id.btnWaveGain).setOnClickListener { cycleWaveGain() }
        view.findViewById<View>(R.id.btnApeCache).setOnClickListener { clearApeCache() }
        view.findViewById<View>(R.id.btnBackup).setOnClickListener {
            runCatching { Backup.share(requireActivity() as AppCompatActivity) }
                .onFailure { Dialogs.toast(requireContext(), "导出失败：${it.message}") }
        }
        view.findViewById<View>(R.id.btnRestore).setOnClickListener {
            runCatching {
                pickBackup.launch(arrayOf("application/json", "text/plain", "application/octet-stream"))
            }.onFailure { Dialogs.toast(requireContext(), "打不开文件选择器：${it.message}") }
        }
        overlayInfo = view.findViewById(R.id.overlayInfo)
        soundInfo = view.findViewById(R.id.soundInfo)
        view.findViewById<View>(R.id.btnOverlayFont).setOnClickListener { cycleOverlayFont() }
        view.findViewById<View>(R.id.btnLyricFont).setOnClickListener { cycleLyricFont() }
        view.findViewById<View>(R.id.btnGlobalLyricOffset).setOnClickListener {
            Dialogs.globalLyricOffset(requireActivity() as AppCompatActivity) { reloadSettingsUi() }
        }
        view.findViewById<MaterialSwitch>(R.id.notifyLyric).apply {
            isChecked = s.notifyLyric
            bindNotifyLyricSwitch(this)
        }
        view.findViewById<MaterialSwitch>(R.id.overlayAccent).apply {
            isChecked = s.overlayAccent
            bindOverlayAccentSwitch(this)
        }

        updateLibInfo()
        snapshot = formKey()
    }

    /**
     * 开关的监听单独挂出来。
     * reloadSettingsUi() 里直接给 isChecked 赋值同样会触发 OnCheckedChangeListener：
     * 恢复备份时会莫名弹一句「已开启：打开歌曲列表时后台补全…」，通知歌词那边还会再跑一次
     * applyNotifMode（甚至弹一次权限提示）。所以设值前先摘监听，设完再挂回来。
     */
    private fun bindAutoEnrichSwitch() {
        autoEnrich.setOnCheckedChangeListener { _, checked ->
            App.settings.autoEnrich = checked
            if (checked) {
                Dialogs.toast(
                    requireContext(),
                    "已开启：打开歌曲列表时后台补全前 24 首缺封面或缺歌词的歌"
                )
            }
        }
    }

    private fun bindNotifyLyricSwitch(sw: MaterialSwitch) {
        sw.setOnCheckedChangeListener { _, checked ->
            App.settings.notifyLyric = checked
            // 服务在跑（有歌在放/暂停着）就立刻换通知样式
            val svc = cc.fornow.music.play.PlaybackService.INSTANCE
            if (svc != null) svc.applyNotifMode()
            else Dialogs.toast(requireContext(), "已保存，下次播放时生效")
            // 系统通知权限被关时，开了也是白开，别只回一句"已保存"
            if (checked && !androidx.core.app.NotificationManagerCompat
                    .from(requireContext()).areNotificationsEnabled()
            ) {
                Dialogs.toast(
                    requireContext(),
                    "已开启，但系统里的通知权限是关闭的，通知栏歌词不会出现；到系统设置里允许本应用发通知"
                )
            }
        }
    }

    private fun bindOverlayAccentSwitch(sw: MaterialSwitch) {
        sw.setOnCheckedChangeListener { _, checked ->
            App.settings.overlayAccent = checked
            cc.fornow.music.play.DesktopLyrics.refreshNow()
        }
    }

    private var snapshot = ""

    /** 判断过滤条件是否被改过，改过才重算列表，避免"设了不生效"的错觉 */
    private fun formKey(): String = listOf(
        minDuration.text.toString().trim(),
        excludeKeywords.text.toString().trim(),
        excludeRegex.text.toString().trim(),
        includeRegex.text.toString().trim()
    ).joinToString("\u0001")

    override fun onPause() {
        super.onPause()
        applyFormIfChanged()
    }

    /** 页签是 show/hide，切走时 onPause 不会触发，得靠 hidden 回调把改动落地 */
    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (hidden) {
            applyFormIfChanged()
            // 切到别的页签就停掉批量补全，别让进度框挂在看不见的页面上
            stopEnrich = true
            enrichJob?.cancel()
            enrichJob = null
            runCatching { enrichDlg?.dismiss() }
        } else if (::libInfo.isInitialized) updateLibInfo()
    }

    private fun applyFormIfChanged() {
        if (!::minDuration.isInitialized) return
        if (!saveFilters()) return
        val key = formKey()
        if (key == snapshot) return
        snapshot = key
        rebuild()
    }

    override fun onResume() {
        super.onResume()
        if (::libInfo.isInitialized) updateLibInfo()
    }

    override fun onDestroyView() {
        // 补全线程在 IO 线程里认标记，这里同时把协程取消掉，避免旧轮次继续联网
        stopEnrich = true
        enrichJob?.cancel()
        enrichJob = null
        super.onDestroyView()
    }

    private fun saveFilters(): Boolean {
        val s = App.settings
        val re = excludeRegex.text.toString().trim()
        val ir = includeRegex.text.toString().trim()
        for ((name, value) in listOf("排除正则" to re, "保留正则" to ir)) {
            if (value.isNotEmpty()) {
                try {
                    Regex(value)
                } catch (e: Exception) {
                    Dialogs.toast(requireContext(), "${name}写法有误：${e.message}")
                    return false
                }
            }
        }
        // 留空 = 不限时长（0），不要把用户清空的动作当成"回到默认 40 秒"
        val durRaw = minDuration.text.toString().trim()
        val durNew = if (durRaw.isEmpty()) {
            0
        } else {
            val dur = durRaw.toIntOrNull()
            if (dur == null) {
                // 以前填错字直接当 0，等于把"只看 40 秒以上"悄悄放宽成"全部显示"
                Dialogs.toast(requireContext(), "最短时长请填数字（秒），留空表示不限")
                return false
            }
            dur.coerceIn(0, 7200)
        }
        // 只在值真的变了才写：这个函数在每次 onPause / 切页签时都会跑，
        // 以前无条件写 4 个 SharedPreferences（每个都是一次 edit + apply 落盘），
        // 来回切几次页签就在主线程上白写十几遍，什么都没改也照样写
        if (s.minDurationSec != durNew) s.minDurationSec = durNew
        val kw = excludeKeywords.text.toString().trim()
        if (s.excludeKeywords != kw) s.excludeKeywords = kw
        if (s.excludeRegex != re) s.excludeRegex = re
        if (s.includeRegex != ir) s.includeRegex = ir
        return true
    }

    private fun rebuild(onDone: (() -> Unit)? = null) {
        if (!isAdded) return
        viewLifecycleOwner.lifecycleScope.launch {
            withContext(Dispatchers.IO) { Library.rebuild(App.settings) }
            if (!isAdded) return@launch
            updateLibInfo()
            (activity as? MainActivity)?.refreshLibraryViews()
            onDone?.invoke()
        }
    }

    private var scanning = false

    private fun rescan() {
        if (!isAdded || scanning) return
        // 用户可能刚改完最短时长/排除词就点了「重新扫描」，而这一下并不离开页面，
        // onPause 不会触发，表单没落盘的话扫描用的还是旧条件——改完规则点扫描像没生效。
        // 这里先按表单落一次（正则/时长写错时 saveFilters 自己会 toast 并返回 false）
        if (!saveFilters()) return
        scanning = true
        val appCtx = requireContext().applicationContext
        libInfo.text = "正在扫描…"
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { Library.scan(appCtx, App.settings) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // 同 MainActivity：权限被收回/卷被卸载时查询会抛异常，以前会直接崩，
                // 而且 libInfo 永远停在「正在扫描…」
                // 崩在 requireContext 上就白改了：页面可能已经 detached
                val c = context
                if (::libInfo.isInitialized) libInfo.text = "扫描失败：${e.message ?: "未知错误"}"
                if (c != null) Dialogs.toast(c, "扫描失败：${e.message ?: "未知错误"}")
                return@launch
            } finally {
                scanning = false
            }
            if (!isAdded) return@launch
            updateLibInfo()
            (activity as? MainActivity)?.refreshLibraryViews()
            Dialogs.toast(requireContext(), "扫描完成：${Library.tracks.size} 首")
        }
    }

    fun refreshInfo() {
        if (::libInfo.isInitialized) updateLibInfo()
    }

    /**
     * 把设置页的输入框与开关按当前设置重读一遍。
     * 恢复备份只会改 SharedPreferences，界面控件还停在恢复前的值，
     * 用户看到"最短时长 40 秒"其实已经是备份里的 0，随手点一下扫描又把它写回去，
     * 备份设置等于被界面覆盖掉。
     */
    private fun reloadSettingsUi() {
        if (!::minDuration.isInitialized) return
        val s = App.settings
        minDuration.setText(s.minDurationSec.toString())
        excludeKeywords.setText(s.excludeKeywords)
        excludeRegex.setText(s.excludeRegex)
        includeRegex.setText(s.includeRegex)
        autoEnrich.setOnCheckedChangeListener(null)
        autoEnrich.isChecked = s.autoEnrich
        bindAutoEnrichSwitch()
        view?.findViewById<MaterialSwitch>(R.id.notifyLyric)?.let {
            it.setOnCheckedChangeListener(null)
            it.isChecked = s.notifyLyric
            bindNotifyLyricSwitch(it)
        }
        view?.findViewById<MaterialSwitch>(R.id.overlayAccent)?.let {
            it.setOnCheckedChangeListener(null)
            it.isChecked = s.overlayAccent
            bindOverlayAccentSwitch(it)
        }
        snapshot = formKey()
        updateLibInfo()
    }

    /** 歌单列表：点一个进去可以删除（删除只是去掉歌单本身，不动文件） */
    private fun managePlaylists() {
        val names = cc.fornow.music.data.Collect.playlistNames()
        if (names.isEmpty()) {
            Dialogs.toast(requireContext(), "还没有播放列表，在歌曲菜单里「加入播放列表 → 新建」即可")
            return
        }
        val labels = names.map { "$it（${cc.fornow.music.data.Collect.playlistSize(it)} 首）" }.toTypedArray()
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("管理播放列表")
            .setItems(labels) { _, which ->
                val name = names[which]
                // 以前点进去只能删，想改个名字只能先删再重建（里面的歌也跟着没了）
                MaterialAlertDialogBuilder(requireContext())
                    .setTitle(name)
                    .setMessage("只改播放列表本身，歌曲文件不受影响。")
                    .setPositiveButton("重命名") { _, _ -> renamePlaylist(name) }
                    .setNeutralButton("删除") { _, _ -> deletePlaylistConfirm(name) }
                    .setNegativeButton("取消", null)
                    .show()
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun deletePlaylistConfirm(name: String) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("删除「$name」")
            .setMessage("只删除这个播放列表，歌曲文件不受影响。")
            .setPositiveButton("删除") { _, _ ->
                cc.fornow.music.data.Collect.deletePlaylist(name)
                updateLibInfo()
                (activity as? MainActivity)?.refreshLibraryViews()
                Dialogs.toast(requireContext(), "已删除「$name」")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun renamePlaylist(old: String) {
        val et = EditText(requireContext()).apply {
            setText(old)
            setSingleLine(true)
            setSelection(0, old.length)
            setTextColor(0xFFF1F1F4.toInt())
            setPadding(48, 24, 48, 8)
        }
        // 正按钮不挂回调：名字为空或重名时要留在框里改，而不是关掉重来
        val dlg = MaterialAlertDialogBuilder(requireContext())
            .setTitle("重命名播放列表")
            .setView(et)
            .setPositiveButton("保存", null)
            .setNegativeButton("取消", null)
            .create()
        dlg.setOnShowListener {
            dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val to = et.text.toString().trim()
                when {
                    to.isBlank() -> Dialogs.toast(requireContext(), "名称不能为空")
                    to == old -> dlg.dismiss()
                    cc.fornow.music.data.Collect.renamePlaylist(old, to) -> {
                        dlg.dismiss()
                        // 合并写：改完立刻被划掉也要真正落盘
                        App.scope.launch { runCatching { cc.fornow.music.data.Collect.flushNow() } }
                        updateLibInfo()
                        (activity as? MainActivity)?.refreshLibraryViews()
                        Dialogs.toast(requireContext(), "已改名为「$to」")
                    }
                    else -> Dialogs.toast(requireContext(), "已经有同名播放列表了，换一个名字")
                }
            }
        }
        dlg.show()
    }

    private fun pruneCollect() {
        // 收藏/歌单可能上千条、补全记录要重写分片文件，全放主线程会卡住界面
        viewLifecycleOwner.lifecycleScope.launch {
            val (removed, metaRemoved) = withContext(Dispatchers.IO) {
                val r = cc.fornow.music.data.Collect.prune()
                // 歌单/收藏清了，补全记录里对应的条目也该一起清：文件都没了，
                // 这些记录只会让"补全记录 N 条"这个数字一直虚高
                val alive = Library.allTracks.mapTo(HashSet()) { it.path }
                val m = MetaStore.prune(alive)
                if (m > 0) Library.refreshMeta()
                r to m
            }
            if (!isAdded) return@launch
            updateLibInfo()
            (activity as? MainActivity)?.refreshLibraryViews()
            Dialogs.toast(
                requireContext(),
                when {
                    removed == 0 && metaRemoved == 0 ->
                        "收藏、歌单和补全记录都是有效的，没有失效条目"
                    else ->
                        "已清理 ${removed + metaRemoved} 条失效记录" +
                            "（收藏/歌单 $removed 条，补全记录 $metaRemoved 条）"
                }
            )
        }
    }

    private fun toggleReplayGain() {
        val s = App.settings
        s.replayGain = !s.replayGain
        // 立刻生效：重算当前曲目的增益（并马上重设音量，关掉时要能听出恢复），
        // 再让淡入淡出按新基准重排
        cc.fornow.music.play.PlayerHub.refreshGain(applyNow = true)
        cc.fornow.music.play.Fade.refresh()
        runCatching {
            requireView().findViewById<TextView>(R.id.btnReplayGain).text =
                if (s.replayGain) "回放增益：开" else "回放增益：关"
        }
        Dialogs.toast(
            requireContext(),
            if (s.replayGain) "已开启：按文件里写好的增益值拉平响度（没有增益信息的歌不受影响）"
            else "已关闭：恢复原始音量"
        )
    }

    /**
     * 波形延迟：0 / 75 / 150 / 250 / 400ms 五档。
     * 觉得波形比鼓点"抢"就往后加，觉得"慢半拍"就往前减——每台机器的 AudioTrack 缓冲不一样。
     */
    private fun cycleWaveDelay() {
        val s = App.settings
        val order = intArrayOf(0, 75, 150, 250, 400)
        val at = order.indexOf(s.waveDelayMs).let { if (it < 0) 2 else it }
        val next = order[(at + 1) % order.size]
        s.waveDelayMs = next
        cc.fornow.music.play.PcmTap.delayMs = next.toLong()
        applyWaveLabels()
        Dialogs.toast(
            requireContext(),
            if (next == 0) "波形不再延迟（会比声音略快）" else "波形延后 ${next}ms 显示"
        )
    }

    /** 波形灵敏度：80% / 100% / 130% / 160% 四档，只放大画法，不改动音频本身 */
    private fun cycleWaveGain() {
        val s = App.settings
        val order = intArrayOf(80, 100, 130, 160)
        val at = order.indexOf(s.waveGainPct).let { if (it < 0) 1 else it }
        val next = order[(at + 1) % order.size]
        s.waveGainPct = next
        cc.fornow.music.play.PcmTap.gain = (next / 100f).coerceIn(0.5f, 2f)
        applyWaveLabels()
        Dialogs.toast(requireContext(), "波形灵敏度 ${next}%（播放音量不受影响）")
    }

    private fun applyWaveLabels() {
        val s = App.settings
        runCatching {
            requireView().findViewById<TextView>(R.id.btnWaveDelay).text = "延迟 ${s.waveDelayMs}ms"
            requireView().findViewById<TextView>(R.id.btnWaveGain).text = "灵敏度 ${s.waveGainPct}%"
        }
        runCatching {
            val mb = cc.fornow.music.data.ApeCache.totalBytes(requireContext()) / 1024f / 1024f
            requireView().findViewById<TextView>(R.id.btnApeCache).text =
                "ape 转码缓存 " + String.format(java.util.Locale.US, "%.1f", mb) + "MB"
        }
    }

    /**
     * 「所有文件访问」：Android 11 起 File API 读不到共享存储里的非媒体文件，
     * 同目录的 .lrc 歌词因此整套失效（联网搜不到的小众/翻唱歌，本地往往本来就有词）。
     * 授权后 LocalLrc 的 File.list 才能生效，文件夹页也才列得出目录。
     */
    private fun askAllFiles() {
        val ctx = requireContext()
        if (android.os.Build.VERSION.SDK_INT < 30) {
            Dialogs.toast(ctx, "本机系统不需要这个授权，同目录 .lrc 可以直接读")
            return
        }
        if (android.os.Environment.isExternalStorageManager()) {
            Dialogs.toast(ctx, "已授权：同目录 .lrc 歌词与文件夹列表都能读了")
            return
        }
        MaterialAlertDialogBuilder(ctx)
            .setTitle("授予「所有文件访问」")
            .setMessage(
                "Android 11 起，本应用只能通过媒体库读到歌，读不到同目录下的 .lrc 歌词，" +
                    "文件夹页也列不出目录。\n\n" +
                    "授权后：本地同名歌词会自动生效（联网搜不到的小众、翻唱、现场版往往本地本来就有词），" +
                    "文件夹筛选也能正常工作。\n\n" +
                    "不授权不影响播放、联网歌词等其它功能。授权在系统设置里随时可以收回。"
            )
            .setPositiveButton("去授权") { _, _ ->
                val ok = runCatching {
                    startActivity(
                        android.content.Intent(
                            android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                            android.net.Uri.parse("package:" + ctx.packageName)
                        )
                    )
                }.isSuccess
                if (!ok) {
                    runCatching {
                        startActivity(
                            android.content.Intent(
                                android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION
                            )
                        )
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * ape 转出来的 m4a 存在应用私有目录，一首歌几 MB。听得多时会一直涨，
     * 这里让用户能看到占用、能一键清掉（下次播到再自动重转）。
     */
    private fun clearApeCache() {
        val ctx = requireContext()
        val mb = cc.fornow.music.data.ApeCache.totalBytes(ctx) / 1024f / 1024f
        if (mb < 0.1f) {
            Dialogs.toast(ctx, "没有需要清理的 ape 转码缓存")
            return
        }
        MaterialAlertDialogBuilder(ctx)
            .setTitle("清理 ape 转码缓存")
            .setMessage(
                String.format(java.util.Locale.US, "当前占用 %.1fMB。\n", mb) +
                    "清掉之后，下次播放 .ape 会重新转一次（一首歌几秒到几十秒）。"
            )
            .setPositiveButton("清理") { _, _ ->
                if (cc.fornow.music.data.ApeCache.clear(ctx)) {
                    applyWaveLabels()
                    Dialogs.toast(ctx, "已清理")
                } else {
                    Dialogs.toast(ctx, "正在转码，等这首转完再清理")
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun cycleCrossfade() {
        val s = App.settings
        val order = intArrayOf(0, 3, 5, 8)
        val at = order.indexOf(s.crossfadeSec).let { if (it < 0) 0 else it }
        val next = order[(at + 1) % order.size]
        s.crossfadeSec = next
        cc.fornow.music.play.Fade.refresh()
        updateLibInfo()
        Dialogs.toast(
            requireContext(),
            if (next == 0) "已关闭交叉淡入淡出（无缝播放仍然有效）" else "已开启：每首结尾/开头 ${next} 秒淡出淡入"
        )
    }

    private fun cycleOverlayFont() {
        val s = App.settings
        val order = intArrayOf(14, 16, 18, 20, 24)
        val at = order.indexOf(s.overlayFontSize).let { if (it < 0) 1 else it }
        val next = order[(at + 1) % order.size]
        s.overlayFontSize = next
        cc.fornow.music.play.DesktopLyrics.refreshNow()
        updateLibInfo()
        Dialogs.toast(requireContext(), "桌面歌词字号 ${next}sp")
    }

    /** 播放页歌词字号：四档循环，改完下次滑到歌词页就按新字号排 */
    private fun cycleLyricFont() {
        val s = App.settings
        val next = ((s.lyricScale + 1) % 4)
        s.lyricScale = next
        requireView().findViewById<TextView>(R.id.btnLyricFont).text = lyricFontName(next)
        Dialogs.toast(
            requireContext(),
            when (next) {
                0 -> "播放页歌词：小字号"
                2 -> "播放页歌词：大字号"
                3 -> "播放页歌词：特大字号"
                else -> "播放页歌词：标准字号"
            }
        )
    }

    /** 「歌词整体偏移」按钮上的当前值：0 显示「不偏移」 */
    private fun offsetName(v: Int): String =
        if (v == 0) "不偏移" else (if (v > 0) "+${v}ms" else "${v}ms")

    private fun lyricFontName(v: Int): String = when (v) {
        0 -> "小"
        2 -> "大"
        3 -> "特大"
        else -> "标准"
    }

    private fun updateLibInfo() {
        libInfo.text = buildString {
            append("已收录 ").append(Library.tracks.size).append(" 首")
            append(" · 扫描到 ").append(Library.allTracks.size).append(" 个音频文件")
            append('\n')
            append("补全记录 ").append(MetaStore.size()).append(" 条")
            val last = App.settings.lastScanAt
            if (last > 0) {
                append('\n')
                append("上次扫描：")
                append(java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date(last)))
            }
            if (Library.permissionDenied) append("\n需要「音乐和音频」权限")
        }
        val hidden = App.settings.hiddenPaths.size
        hiddenInfo.text = if (hidden == 0) "没有被单独隐藏的歌曲"
        else "已单独隐藏 $hidden 首（按文件路径记住，不受文件夹规则影响）"
        enrichInfo.text = "提示：没有歌名歌手的歌会先从文件标签和文件名里识别，再联网核对；" +
            "其余同时并发查 iTunes、Deezer、网易云、酷狗、MusicBrainz、lrclib 六个源，" +
            "谁先返回高分结果就用谁，并顺带抓封面与歌词；" +
            "缺封面或缺歌词都会补，速度取决于网络。这些接口的稳定性不受本应用控制，失效的源会自动跳过。"

        if (::collectInfo.isInitialized) {
            val names = cc.fornow.music.data.Collect.playlistNames()
            collectInfo.text = "收藏 ${cc.fornow.music.data.Collect.favoritesCount()} 首 · " +
                "播放列表 ${names.size} 个" +
                if (names.isEmpty()) "" else "（${names.joinToString("、")}）"
        }
        runCatching {
            val ok = android.os.Build.VERSION.SDK_INT < 30 ||
                android.os.Environment.isExternalStorageManager()
            requireView().findViewById<TextView>(R.id.btnAllFiles).text =
                if (ok) "所有文件访问：已授权" else "所有文件访问：未授权"
        }
        if (::soundInfo.isInitialized) {
            val s2 = App.settings
            val speed = String.format(java.util.Locale.US, "%.2f", s2.playbackSpeed)
                .trimEnd('0').trimEnd('.')
            soundInfo.text = buildString {
                append("当前：")
                append(if (s2.playbackSpeed == 1f) "原速" else "速度 ${speed}×")
                append(" · 无缝播放已开启")
                if (s2.crossfadeSec > 0) append(" · 交叉淡入淡出 ${s2.crossfadeSec}s")
                append('\n')
                if (s2.eqEnabled) {
                    append("均衡器已启用")
                    if (s2.bassBoost > 0) append("（低音增强 ${s2.bassBoost / 10}%）")
                } else {
                    append("均衡器未启用（系统均衡器，段数随机型）")
                }
            }
            runCatching {
                requireView().findViewById<TextView>(R.id.btnCrossfade).text =
                    if (s2.crossfadeSec == 0) "淡入淡出：关" else "淡入淡出：${s2.crossfadeSec}s"
                requireView().findViewById<TextView>(R.id.btnReplayGain).text =
                    if (s2.replayGain) "回放增益：开" else "回放增益：关"
                requireView().findViewById<TextView>(R.id.btnLyricFont).text =
                    lyricFontName(s2.lyricScale)
                requireView().findViewById<TextView>(R.id.btnGlobalLyricOffset).text =
                    offsetName(s2.lyricOffsetMs)
                requireView().findViewById<TextView>(R.id.btnWaveDelay).text =
                    "延迟 ${s2.waveDelayMs}ms"
                requireView().findViewById<TextView>(R.id.btnWaveGain).text =
                    "灵敏度 ${s2.waveGainPct}%"
            }
            // 设置里是"开"不等于浮窗真的在屏幕上：缺悬浮窗权限或服务没跑时都不显示，
            // 一律写"已开启"会骗人
            val overlay = cc.fornow.music.play.DesktopLyrics
            val canDraw = overlay.canDraw(requireContext())
            overlayInfo.text = when {
                !s2.desktopLyrics ->
                    "未开启（播放页「更多 → 桌面歌词」开关；锁屏上会被系统隐藏，属 Android 限制）"
                !canDraw ->
                    "已开启，但缺少「显示在其他应用上层」权限，浮窗没能显示\n到系统设置里打开该权限后，在播放页重新打开一次"
                overlay.isShowing ->
                    "已开启 · 字号 ${s2.overlayFontSize}sp · 双击浮窗收起"
                else ->
                    "已开启 · 字号 ${s2.overlayFontSize}sp（当前没有浮窗，开始播放后会自动出现）"
            }
        }
    }

    private fun restoreHidden() {
        val hidden = App.settings.hiddenPaths
        if (hidden.isEmpty()) {
            Dialogs.toast(requireContext(), "没有被隐藏的歌曲")
            return
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("恢复隐藏的歌曲")
            .setMessage("会把 ${hidden.size} 首被单独隐藏的歌曲放回列表。")
            .setPositiveButton("恢复") { _, _ ->
                App.settings.hiddenPaths = HashSet()
                updateLibInfo()
                rebuild()
                Dialogs.toast(requireContext(), "已全部恢复")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /**
     * 找重复歌曲：同名（忽略大小写/首尾空白）+ 时长差 ≤3 秒就算同一首的不同副本。
     * 只看「标题+时长」，不碰音质与文件名，判定保守一点——
     * 宁可漏报也不要把 live 版和录音室版混成一组批量隐藏。
     */
    private fun findDuplicates(): List<List<cc.fornow.music.data.Track>> {
        val out = ArrayList<List<cc.fornow.music.data.Track>>()
        val byTitle = Library.tracks.groupBy {
            it.displayTitle.trim().lowercase(java.util.Locale.ROOT)
        }
        for ((_, list) in byTitle) {
            if (list.size < 2) continue
            // 同一标题下按时长再聚一次：同名不同长的多半是不同版本，别归一组
            val rest = ArrayList(list)
            while (rest.isNotEmpty()) {
                val base = rest.removeAt(0)
                val group = ArrayList<cc.fornow.music.data.Track>(listOf(base))
                val it2 = rest.iterator()
                while (it2.hasNext()) {
                    val o = it2.next()
                    if (kotlin.math.abs(o.duration - base.duration) <= 3000L) {
                        group.add(o)
                        it2.remove()
                    }
                }
                if (group.size > 1) out.add(group)
            }
        }
        return out.sortedByDescending { it.size }
    }

    private fun showDuplicates() {
        // 几千首分组 + 逐组按时长聚类，放主线程会顿一下：扔到 IO 算完再回主线程弹窗
        viewLifecycleOwner.lifecycleScope.launch {
            val groups = withContext(Dispatchers.IO) { findDuplicates() }
            if (!isAdded) return@launch
            if (groups.isEmpty()) {
                Dialogs.toast(requireContext(), "没有发现重复歌曲（同名且时长相差 3 秒以内）")
                return@launch
            }
            // 每组留体积最大的那首（一般是无损/高码率），其余当多余副本
            val extras = ArrayList<cc.fornow.music.data.Track>()
            val sb = StringBuilder()
            // 隐藏名单按"全部组"统计：明细只列前 12 组，以前连隐藏名单也只收前 12 组，
            // 按钮写着「隐藏多余的 N 首」，点完列表里还剩一堆重复，看着像按钮没生效
            groups.forEach { g ->
                val keep = g.maxByOrNull { it.size } ?: g[0]
                // 一组超过 3 个副本时，没列出来的那些也要算进"要隐藏"的名单
                extras.addAll(g.filter { it !== keep })
            }
            val shown = groups.take(12)
            shown.forEach { g ->
                val keep = g.maxByOrNull { it.size } ?: g[0]
                sb.append("· ").append(keep.displayTitle)
                    .append("（").append(g.size).append(" 个副本，留最大那个 ")
                    .append(cc.fornow.music.util.fmtSize(keep.size)).append("）\n")
                g.filter { it !== keep }.take(3).forEach {
                    sb.append("    ").append(it.displayArtist.ifBlank { "未知歌手" })
                        .append(" · ").append(cc.fornow.music.util.fmtSize(it.size))
                        .append(" · ").append(it.ext.uppercase()).append('\n')
                }
            }
            if (groups.size > shown.size) {
                sb.append("…… 还有 ").append(groups.size - shown.size)
                    .append(" 组未列出（隐藏时会一并处理）\n")
            }
            sb.append("\n多余的副本共 ").append(extras.size)
                .append(" 首，隐藏不会动文件，可在上面「全部恢复」找回。")
            MaterialAlertDialogBuilder(requireContext())
                .setTitle("发现 ${groups.size} 组重复歌曲")
                .setMessage(sb.toString())
                .setPositiveButton("隐藏多余的 ${extras.size} 首") { _, _ ->
                    val hidden = App.settings.hiddenPaths
                    extras.forEach { hidden.add(it.path) }
                    App.settings.hiddenPaths = hidden
                    updateLibInfo()
                    rebuild()
                    Dialogs.toast(requireContext(), "已隐藏 ${extras.size} 首重复副本")
                }
                .setNegativeButton("只看不改", null)
                .show()
        }
    }

    private fun confirmClearMeta() {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("清除补全数据")
            .setMessage("会删除所有联网补全的歌名、封面和歌词记录（原文件不受影响）。")
            .setPositiveButton("清除") { _, _ ->
                // 删封面目录 + 重写 8 个分片，几千首时是一坨真 IO，别压在主线程
                val appCtx = requireContext().applicationContext
                viewLifecycleOwner.lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        MetaStore.clear()
                        runCatching {
                            val dir = java.io.File(appCtx.filesDir, "covers")
                            dir.deleteRecursively()
                            // 目录要立刻建回来：Covers 在 App.onCreate 里只 init 一次，
                            // 目录被删掉后 autoPath() 指向不存在的父目录，抽内嵌封面会一直失败，
                            // 表现为"清空一次补全后本地封面全没了，重启 App 才好"
                            dir.mkdirs()
                        }
                        Library.refreshMeta()
                    }
                    if (!isAdded) return@launch
                    updateLibInfo()
                    (parentFragmentManager.findFragmentByTag("f0") as? SongsFragment)?.onMetaCleared()
                    (activity as? MainActivity)?.refreshLibraryViews()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private var enrichDlg: androidx.appcompat.app.AlertDialog? = null
    /** 当前这一轮补全的协程：切标签/重开要真正取消它，只置标记会留下一个还在跑的旧轮次 */
    private var enrichJob: kotlinx.coroutines.Job? = null
    @Volatile
    private var stopEnrich = false

    private fun enrichAll() {
        val act = activity as? AppCompatActivity ?: return
        if (enrichDlg?.isShowing == true) {
            Dialogs.toast(requireContext(), "正在补全中，先等这一轮跑完")
            return
        }
        // 上一轮可能还在收尾（切标签时只是置了停止标记），先彻底取消，否则两轮会同时跑
        enrichJob?.cancel()
        stopEnrich = false
        // 缺封面或缺歌词都算没补全；之前只看封面，导致"有封面没歌词"的歌永远补不到。
        // 「手动」填过的歌要排除：autoEnrich 会直接跳过它们，留在列表里就是每轮白跑、进度还涨
        val todo = Library.tracks.filter {
            it.meta?.source != "手动" &&
                // 本地就有同名 .lrc 的歌不算"缺歌词"：以前它们每轮都被拉去联网抓一遍，
                // 抓不到又留着，白耗几百次请求（lrcPath 是扫描时探好的，这里零 IO）
                (
                    it.meta?.coverPath.isNullOrBlank() ||
                        (it.meta?.lyrics.isNullOrBlank() && it.lrcPath == null)
                    )
        }
        if (todo.isEmpty()) {
            Dialogs.toast(requireContext(), "封面和歌词都已齐全")
            return
        }
        val dlg = MaterialAlertDialogBuilder(act)
            .setTitle("正在补全信息")
            .setMessage("0 / ${todo.size}")
            .setNegativeButton("停止") { _, _ -> stopEnrich = true }
            .setCancelable(true)
            .create()
        dlg.setOnDismissListener { stopEnrich = true }
        dlg.show()
        enrichDlg = dlg

        val appCtx = requireContext().applicationContext
        enrichJob = viewLifecycleOwner.lifecycleScope.launch {
            val total = todo.size
            val doneC = java.util.concurrent.atomic.AtomicInteger(0)
            val okC = java.util.concurrent.atomic.AtomicInteger(0)
            val queue = java.util.concurrent.ConcurrentLinkedQueue(todo)
            // 正常跑完 = 没被取消、也没抛异常：finally 里就不用再补一次 refreshMeta
            var finishedNormally = false
            try {
                // 先给"连歌名都没有"的歌做一轮识别：读文件自带标签、拆「歌手 - 歌名」文件名，
                // 拿到的线索联网核对后再走补全。不先做这步，它们的查询词就是文件名（含音质/编号），
                // 基本一个都查不到
                val nameless = todo.filter { cc.fornow.music.data.Identifier.nameless(it) }.take(80)
                if (nameless.isNotEmpty()) {
                    withContext(Dispatchers.Main) {
                        if (dlg.isShowing) dlg.setMessage("0 / $total\n先识别 ${nameless.size} 首没有名字的歌…")
                    }
                    withContext(Dispatchers.IO) {
                        // 这里必须用可以 break 的 for：以前是 forEach + return@forEach，
                        // 那只是跳过当前这一首，点了「停止」后面几十首照样一首首去联网识别，
                        // 每首最长 4.5 秒预算，框上写着"正在识别"，实际停不下来
                        for (t in nameless) {
                            if (stopEnrich) break
                            val m = runCatching { cc.fornow.music.data.Identifier.identify(t) }.getOrNull()
                                ?: continue
                            if (Enricher.apply(appCtx, t, m.candidate)) {
                                okC.incrementAndGet()
                                // 已经识别并落库了：从补全队列里拿掉，否则下一阶段会用同一首
                                // 再查一遍网（白费一轮请求），进度条的数字也跟着重复涨
                                queue.remove(t)
                                // 这一首也算处理完了：这里不计数的话，收尾提示会是
                                // 「成功 30 / 50 首」，剩下 20 首像凭空消失了
                                doneC.incrementAndGet()
                            }
                        }
                    }
                    withContext(Dispatchers.IO) {
                        MetaStore.flush()
                        // 重读补全结果 + 按当前排序重排 + 重算文件夹，几千首时不能压在主线程
                        Library.refreshMeta()
                    }
                }
                // 4 路并发：单首内部已经是多源并行，这里再压一压总时长
                coroutineScope {
                    repeat(4) {
                        launch(Dispatchers.IO) {
                            // 连续查不到就退避：源站限流时死命重试只会更慢，还会被封 IP
                            var failStreak = 0
                            while (!stopEnrich) {
                                val t = queue.poll() ?: break
                                if (Enricher.autoEnrich(appCtx, t)) {
                                    okC.incrementAndGet()
                                    failStreak = 0
                                } else {
                                    failStreak = (failStreak + 1).coerceAtMost(6)
                                }
                                if (failStreak >= 2) {
                                    val wait = (400L shl (failStreak - 1)).coerceAtMost(6_000L)
                                    delay(wait)
                                }
                                val d = doneC.incrementAndGet()
                                withContext(Dispatchers.Main) {
                                    if (dlg.isShowing) dlg.setMessage("$d / $total\n${t.displayTitle}")
                                }
                            }
                        }
                    }
                }
                withContext(Dispatchers.IO) { MetaStore.flush() }
                finishedNormally = true
            } finally {
                // 取消（切标签/销毁）时也要把进度框收掉、把引用清干净
                runCatching { dlg.dismiss() }
                enrichDlg = null
                enrichJob = null
                // 只有"被取消"才需要在这里兜一次 refreshMeta：以前不分正常结束还是取消，
                // 正常跑完时 finally 里一次 + 下面又一次，几千首的排序白算两遍
                if (!finishedNormally) {
                    withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                        runCatching { Library.refreshMeta() }
                    }
                }
            }
            withContext(Dispatchers.IO) { Library.refreshMeta() }
            if (isAdded) {
                updateLibInfo()
                val done = doneC.get()
                val msg = if (stopEnrich && done < total)
                    "已停止：处理 $done / $total 首，成功 ${okC.get()} 首"
                else "补全完成：成功 ${okC.get()} / $total 首"
                Dialogs.toast(requireContext(), msg)
                (activity as? MainActivity)?.refreshLibraryViews()
            }
        }
    }
}
