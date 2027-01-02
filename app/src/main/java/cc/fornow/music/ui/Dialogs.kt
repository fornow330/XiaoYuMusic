package cc.fornow.music.ui

import android.app.Activity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.content.ClipData
import android.content.Intent
import android.content.ClipboardManager
import android.content.Context
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import cc.fornow.music.App
import cc.fornow.music.data.Collect
import cc.fornow.music.data.Enricher
import cc.fornow.music.data.Library
import cc.fornow.music.data.MetaFetcher
import cc.fornow.music.data.MetaOverride
import cc.fornow.music.data.MetaStore
import cc.fornow.music.data.Track
import cc.fornow.music.play.PlayerHub
import cc.fornow.music.play.SleepTimer
import cc.fornow.music.util.fmtSize
import cc.fornow.music.util.fmtTime
import cc.fornow.music.util.isUnknown
import cc.fornow.music.util.stripLrc
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

object Dialogs {

    fun openUrl(ctx: Context, url: String) {
        val ok = runCatching {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)))
        }.isSuccess
        if (ok) return
        // 复制时不再自己弹「已复制」：调用方紧跟着还有一句说明，两个 toast 会挤在一起
        copyQuiet(ctx, url)
        toast(ctx, "没有可用的浏览器，链接已复制")
    }

    fun copyText(ctx: Context, text: String) {
        copyQuiet(ctx, text)
        toast(ctx, "已复制")
    }

    private fun copyQuiet(ctx: Context, text: String) {
        runCatching {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("text", text))
        }
    }

    /**
     * 跑联网任务时保证进度框一定关掉。
     * progress() 建的是 setCancelable(false) 的框：查询抛异常时旧代码直接跳出协程，
     * 那个框就永远挂在屏幕上、点不掉，只能杀进程。
     * 取消（页面销毁）照原样抛出，其余异常折成 Result.failure 交给调用方如实提示。
     */
    private suspend fun <T> withProgress(
        dlg: androidx.appcompat.app.AlertDialog,
        block: suspend () -> T
    ): Result<T> = try {
        Result.success(block())
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    } finally {
        runCatching { dlg.dismiss() }
    }

    /** 检查更新：版本号在 GitHub，下载地址给云盘 */
    fun checkUpdate(activity: AppCompatActivity) {
        val dlg = progress(activity, "正在检查更新…")
        activity.lifecycleScope.launch {
            val r = withProgress(dlg) { cc.fornow.music.data.Update.check() }
            if (activity.isFinishing ||
                (android.os.Build.VERSION.SDK_INT >= 17 && activity.isDestroyed)
            ) return@launch
            if (r.isFailure) {
                toast(activity, "检查更新失败：${r.exceptionOrNull()?.message ?: "网络异常"}")
                return@launch
            }
            val info = r.getOrNull()
            if (info == null) {
                toast(activity, "3 秒内没取到版本信息（网络不通或镜像都超时），稍后再试")
                return@launch
            }
            if (info.versionCode <= cc.fornow.music.BuildConfig.VERSION_CODE) {
                toast(activity, "已是最新版本 v${cc.fornow.music.BuildConfig.VERSION_NAME}")
                return@launch
            }
            val url = info.downloadUrl.ifBlank { cc.fornow.music.data.Update.REPO_URL }
            MaterialAlertDialogBuilder(activity)
                .setTitle("发现新版本 v${info.versionName}")
                .setMessage(
                    buildString {
                        append("当前版本：v").append(cc.fornow.music.BuildConfig.VERSION_NAME).append('\n')
                        append("最新版本：v").append(info.versionName).append("\n\n")
                        if (info.notes.isNotBlank()) append(info.notes).append("\n\n")
                        append("下载地址（云盘「小羽音乐」文件夹）：\n").append(url)
                    }
                )
                .setPositiveButton("打开下载页") { _, _ -> openUrl(activity, url) }
                .setNeutralButton("复制链接") { _, _ -> copyText(activity, url) }
                .setNegativeButton("以后再说", null)
                .show()
        }
    }

    fun toast(ctx: Context, msg: String) {
        Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
    }

    // ---------------- 播放速度 / 睡眠定时 ----------------

    /** 播放速度：ExoPlayer 自带，改完立即生效，重启后沿用 */
    fun playbackSpeed(activity: AppCompatActivity) {
        val speeds = floatArrayOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)
        val cur = App.settings.playbackSpeed
        val labels = speeds.map { v ->
            val tag = when (v) {
                0.5f -> "0.5×（慢放）"
                0.75f -> "0.75×"
                1f -> "1.0×（原速）"
                1.25f -> "1.25×"
                1.5f -> "1.5×"
                else -> "2.0×（快放）"
            }
            if (kotlin.math.abs(v - cur) < 0.01f) "$tag  ✓" else tag
        }.toTypedArray()
        MaterialAlertDialogBuilder(activity)
            .setTitle("播放速度")
            .setItems(labels) { _, which ->
                val v = speeds[which]
                App.settings.playbackSpeed = v
                // 只改速度不必把播放器建出来：没有播放器时，下次创建会自己按设置设好
                runCatching { PlayerHub.exoOrNull?.setPlaybackSpeed(v) }
                toast(
                    activity,
                    if (v == 1f) "已恢复原速"
                    else "播放速度 ${v.toString().trimEnd('0').trimEnd('.')}×"
                )
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 睡眠定时：到点暂停，不做闹钟级精确 */
    fun sleepTimer(activity: AppCompatActivity) {
        // -1 是"自定义分钟数"：固定档位以前只有 15/30/45/60/90，想听 20 分钟、
        // 或者想定到 2 小时，只能选个接近的凑合
        val mins = intArrayOf(0, 15, 30, 45, 60, 90, -1)
        val left = SleepTimer.remainingMinutes
        val labels = mins.map { m ->
            when {
                m == 0 -> if (left > 0) "关闭定时（还剩约 $left 分钟）" else "关闭定时"
                m == -1 -> "自定义分钟数…"
                else -> "$m 分钟后暂停"
            }
        }.toTypedArray()
        MaterialAlertDialogBuilder(activity)
            .setTitle("睡眠定时")
            .setItems(labels) { _, which ->
                val m = mins[which]
                when {
                    m == 0 -> {
                        SleepTimer.cancel()
                        toast(activity, "已关闭睡眠定时")
                    }
                    m < 0 -> customSleep(activity)
                    else -> {
                        SleepTimer.start(activity, m)
                        toast(activity, "$m 分钟后自动暂停播放")
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 自定义睡眠定时分钟数：填 1–720（12 小时），超出就提示，不做静默纠正 */
    private fun customSleep(activity: AppCompatActivity) {
        val pad = (16 * activity.resources.displayMetrics.density).toInt()
        val input = android.widget.EditText(activity).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            hint = "分钟数，1–720"
            setText(
                SleepTimer.remainingMinutes.takeIf { it > 0 }?.toString() ?: "45"
            )
            setSelection(text.length)
            setPadding(pad, pad, pad, pad)
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle("睡眠定时：自定义")
            .setView(input)
            .setPositiveButton("开始") { _, _ ->
                val n = input.text.toString().trim().toIntOrNull()
                if (n == null || n <= 0 || n > 720) {
                    toast(activity, "填 1–720 之间的分钟数")
                    return@setPositiveButton
                }
                SleepTimer.start(activity, n)
                toast(activity, "$n 分钟后自动暂停播放")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    // ---------------- 歌词校准 ----------------

    /**
     * 全局歌词偏移：所有没单独校准过的歌统一用这个值。
     * 以前只有逐曲校准，蓝牙耳机有固定 300ms 延迟的人，几千首得校准几千遍。
     */
    fun globalLyricOffset(activity: AppCompatActivity, onChanged: () -> Unit) {
        val cur = App.settings.lyricOffsetMs
        // 把当前值并进档位：从备份恢复、或老版本写进过非常规值时，
        // 固定档位里一个都对不上，菜单里会一个勾都没有，看着像"没生效"
        val steps = (intArrayOf(-1000, -500, -300, -200, -100, 0, 100, 200, 300, 500, 1000) + cur)
            .distinct().sorted().toIntArray()
        val labels = steps.map { v ->
            val tag = when {
                v == 0 -> "不偏移（默认）"
                v > 0 -> "+${v}ms（歌词提前）"
                else -> "${v}ms（歌词延后）"
            }
            if (v == cur) "$tag  ✓" else tag
        }.toTypedArray()
        MaterialAlertDialogBuilder(activity)
            .setTitle("歌词整体偏移（当前 ${if (cur >= 0) "+" else ""}${cur}ms）")
            .setItems(labels) { _, which ->
                val v = steps[which]
                App.settings.lyricOffsetMs = v
                toast(
                    activity,
                    if (v == 0) "已取消全局歌词偏移" else "全局歌词偏移 ${if (v > 0) "+" else ""}${v}ms"
                )
                onChanged()
            }
            .setNeutralButton("说明", null)
            .setNegativeButton("取消", null)
            .show()
    }

    /** 歌词整体快慢微调：正数 = 歌词提前，负数 = 歌词延后 */
    fun lyricOffset(activity: AppCompatActivity, track: Track, onChanged: () -> Unit) {
        // 逐曲校准过就用逐曲值，否则从全局默认值起步：以前这里从 0 起步，
        // 全局默认设了 -200，进校准一看还是「不偏移」，用户会以为没生效
        val per = track.meta?.lyrOffsetMs ?: 0
        val global = App.settings.lyricOffsetMs
        val cur = cc.fornow.music.util.lyricOffsetOf(track)
        val from = if (per == 0 && global != 0) "，来自全局默认" else ""
        // 逐曲档位比全局档位窄：全局设了 ±1000 时这里原来没有对应项可打勾
        val steps = (intArrayOf(-500, -200, -100, 0, 100, 200, 500) + cur)
            .distinct().sorted().toIntArray()
        val labels = steps.map { v ->
            val tag = when {
                v == 0 -> "归零（不偏移）"
                v > 0 -> "+${v}ms（歌词提前）"
                else -> "${v}ms（歌词延后）"
            }
            if (v == cur) "$tag  ✓" else tag
        }.toTypedArray()
        MaterialAlertDialogBuilder(activity)
            .setTitle("歌词校准（当前 ${if (cur >= 0) "+" else ""}${cur}ms$from）")
            .setItems(labels) { _, which ->
                applyOffset(activity, track, steps[which], onChanged)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun applyOffset(activity: AppCompatActivity, track: Track, v: Int, onChanged: () -> Unit) {
        val base = track.meta
        // 这首歌压根没有补全记录，又选了「归零」：什么都不用做。
        // 以前这里会 new 一个 MetaOverride 存回去 —— toJson 里 lyrOffset=0 不写，
        // 落盘就是一个 {}，读回来是一条"全空但存在"的记录，
        // 界面凭 meta != null 把它当成已补全，而且这条空记录自己永远显示不出来
        if (base == null && v == 0) {
            toast(activity, "这首歌没有歌词偏移，不用归零")
            return
        }
        val o = base?.copy() ?: MetaOverride()
        o.lyrOffsetMs = v
        val nothingElse = o.title.isNullOrBlank() && o.artist.isNullOrBlank() &&
            o.album.isNullOrBlank() && o.year <= 0 && o.genre.isNullOrBlank() &&
            o.coverPath.isNullOrBlank() && o.lyrics.isNullOrBlank()
        if (v == 0 && nothingElse && base != null) {
            // 归零之后这条记录就只剩一个 0 了，等同没有：整条删掉，别留空壳
            cc.fornow.music.util.Covers.discard(base.coverPath)
            MetaStore.remove(track.path)
            track.meta = null
            Library.refreshMetaAsync(activity.lifecycleScope, onChanged)
            val g = cc.fornow.music.App.settings.lyricOffsetMs
            toast(
                activity,
                if (g == 0) "歌词已归零"
                else "已取消这首的单独校准，回到全局默认 ${if (g > 0) "+" else ""}${g}ms"
            )
            return
        }
        MetaStore.put(track.path, o)
        track.meta = o
        // 整表重排在后台做，回来再通知界面
        Library.refreshMetaAsync(activity.lifecycleScope, onChanged)
        toast(activity, if (v == 0) "歌词已归零" else "歌词偏移 ${if (v > 0) "+" else ""}${v}ms")
    }

    // ---------------- 收藏 / 播放列表 ----------------

    fun toggleFavorite(activity: AppCompatActivity, track: Track, onChanged: () -> Unit) {
        val added = Collect.toggleFavorite(track.path)
        toast(activity, if (added) "已收藏：${displayTitleOf(track)}" else "已取消收藏")
        onChanged()
    }

    private fun displayTitleOf(t: Track): String = t.displayTitle

    /** 选择已有歌单或新建一个，把这首歌放进去 */
    fun addToPlaylist(activity: AppCompatActivity, track: Track, onChanged: () -> Unit) {
        val names = Collect.playlistNames()
        val items = ArrayList<String>()
        items.add("＋ 新建播放列表")
        names.forEach { name ->
            val mark = if (Collect.contains(name, track.path)) "（已在其中）" else ""
            items.add("$name$mark")
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle("加入播放列表")
            .setItems(items.toTypedArray()) { _, which ->
                if (which == 0) {
                    createPlaylist(activity) { name -> addOne(activity, name, track, onChanged) }
                } else {
                    val name = names[which - 1]
                    if (Collect.contains(name, track.path)) {
                        toast(activity, "已在「$name」里了")
                    } else {
                        addOne(activity, name, track, onChanged)
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 多选批量加入歌单 */
    fun addManyToPlaylist(activity: AppCompatActivity, tracks: List<Track>, onChanged: () -> Unit) {
        if (tracks.isEmpty()) return
        val names = Collect.playlistNames()
        val items = ArrayList<String>()
        items.add("＋ 新建播放列表")
        names.forEach { items.add("$it（${Collect.playlistSize(it)} 首）") }
        MaterialAlertDialogBuilder(activity)
            .setTitle("把 ${tracks.size} 首加入播放列表")
            .setItems(items.toTypedArray()) { _, which ->
                if (which == 0) {
                    createPlaylist(activity) { name -> addMany(activity, name, tracks, onChanged) }
                } else {
                    addMany(activity, names[which - 1], tracks, onChanged)
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    fun createPlaylist(activity: AppCompatActivity, onCreated: (String) -> Unit = {}) {
        val et = EditText(activity).apply {
            hint = "播放列表名称"
            setSingleLine(true)
            setTextColor(0xFFF1F1F4.toInt())
            setPadding(48, 24, 48, 8)
        }
        // 正按钮先不挂回调：setPositiveButton 的点击永远会关对话框，
        // 名称为空或重名时就只能弹一句 toast，用户还得从头再点一遍「新建播放列表」
        val dlg = MaterialAlertDialogBuilder(activity)
            .setTitle("新建播放列表")
            .setView(et)
            .setPositiveButton("创建", null)
            .setNegativeButton("取消", null)
            .create()
        dlg.setOnShowListener {
            dlg.getButton(androidx.appcompat.app.AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener {
                    val name = et.text.toString().trim()
                    when {
                        name.isBlank() -> toast(activity, "名称不能为空")
                        Collect.createPlaylist(name) -> {
                            toast(activity, "已创建「$name」")
                            dlg.dismiss()
                            onCreated(name)
                        }
                        else -> toast(activity, "已经有同名播放列表了，换一个名字")
                    }
                }
        }
        dlg.show()
    }

    private fun addOne(activity: AppCompatActivity, name: String, track: Track, onChanged: () -> Unit) {
        Collect.addTo(name, track.path)
        toast(activity, "已加入「$name」")
        // 歌单也是合并写（400ms 一次）：加完立刻退后台/被划掉，这条就没了
        App.scope.launch { runCatching { Collect.flushNow() } }
        onChanged()
    }

    /**
     * 批量加入歌单：几百首在主线程逐首 addTo + 一次落盘，放在后台做完再提示。
     */
    private fun addMany(
        activity: AppCompatActivity,
        name: String,
        tracks: List<Track>,
        onChanged: () -> Unit
    ) {
        activity.lifecycleScope.launch {
            val added = withContext(Dispatchers.IO) {
                var n = 0
                tracks.forEach { if (Collect.addTo(name, it.path)) n++ }
                runCatching { Collect.flushNow() }
                n
            }
            if (activity.isFinishing || activity.isDestroyed) return@launch
            toast(
                activity,
                if (added == 0) "这 ${tracks.size} 首都已经在「$name」里了"
                else "已加入「$name」：$added 首（${tracks.size - added} 首原本就在）"
            )
            onChanged()
        }
    }

    // ---------------- 写回文件标签 ----------------

    /**
     * @param requestWrite 需要系统授权时由调用方发起（Android 11+ 必须走 MediaStore 写请求）
     */
    fun writeTags(
        activity: AppCompatActivity,
        track: Track,
        requestWrite: (Track) -> Unit,
    ) {
        if (!cc.fornow.music.data.TagWriter.isSupported(track)) {
            toast(activity, cc.fornow.music.data.TagWriter.MSG_NOT_MP3)
            return
        }
        val has = track.meta
        if (has == null || (has.title.isNullOrBlank() && has.artist.isNullOrBlank() &&
                has.album.isNullOrBlank() && has.year <= 0 && has.genre.isNullOrBlank())
        ) {
            toast(activity, "还没有可写入的信息，先补全或手动修改")
            return
        }
        // 记录里有封面路径不等于文件还在：补全缓存被清过/手删过都会留下空路径，
        // 以前这里照样写「含封面」，写完之后发现文件里没有封面
        val coverFile = has.coverPath?.let { java.io.File(it) }
        val coverOk = coverFile != null && coverFile.isFile && coverFile.length() > 0
        val summary = buildString {
            append("会把以下信息写入文件本身（ID3v2.3")
            if (coverOk) append("，含封面")
            append("）：\n\n")
            // 这里和真正落盘的规则保持一致：没有真歌名就不写歌名，
            // 不能把「displayTitle 兜底出来的文件名」写进摘要，否则会让人以为歌名会被改成文件名
            val wTitle = has.title?.takeIf { !isUnknown(it) }
            if (wTitle.isNullOrBlank()) append("歌名：（不改，保留文件里原有的）").append('\n')
            else append("歌名：").append(wTitle).append('\n')
            if (!isUnknown(track.displayArtist)) append("艺术家：").append(track.displayArtist).append('\n')
            if (!isUnknown(track.displayAlbum)) append("专辑：").append(track.displayAlbum).append('\n')
            if (track.displayYear > 0) append("年份：").append(track.displayYear).append('\n')
            // 曲风在写入判断里算"有信息"，摘要里不列出来就会出现"会写入以下信息"却一条都看不到
            if (track.displayGenre.isNotBlank()) append("曲风：").append(track.displayGenre).append('\n')
            if (coverOk) append("封面：会嵌入文件\n")
            append("\n文件里的其它信息（作曲、编曲、内嵌歌词等）会原样保留。")
            append("\n音频内容不做任何改动。")
        }
        MaterialAlertDialogBuilder(activity)
            .setTitle("写入文件标签")
            .setMessage(summary)
            .setPositiveButton("写入") { _, _ ->
                // 11 及以上走 MediaStore 写请求；10 及以下走存储写权限
                // （清单里已声明 maxSdkVersion=29 并开了 requestLegacyExternalStorage，
                //  以前这里对 Android 10 直接拒绝，明明能写却提示"不允许改写"）
                requestWrite(track)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 已有写入权限（或低版本直接写）时真正落盘 */
    fun runWrite(activity: AppCompatActivity, track: Track, onChanged: () -> Unit) {
        val dlg = progress(activity, "正在写入文件标签…")
        activity.lifecycleScope.launch {
            val r = withProgress(dlg) { cc.fornow.music.data.TagWriter.write(activity, track) }
            if (activity.isFinishing ||
                (android.os.Build.VERSION.SDK_INT >= 17 && activity.isDestroyed)
            ) return@launch
            val msg = r.getOrNull()
                ?: "写入失败：${r.exceptionOrNull()?.message ?: "未知错误"}（写入可能未完成，建议重新扫描曲库确认这首）"
            toast(activity, msg)
            if (msg.startsWith("已写入")) {
                // 标签变了只需刷新这一首：以前这里跑整个 Library.scan，几千首全查一遍
                // 只为让一首歌的标题/歌手变新，写完标签要白等好几秒。
                // 这首歌已经被删/移走（refreshOne 返回 false）时才退回全量扫描
                withContext(Dispatchers.IO) {
                    val app = activity.applicationContext
                    if (!Library.refreshOne(app, track.id, App.settings)) {
                        Library.scan(app, App.settings)
                        Library.refreshMeta()
                    }
                }
                onChanged()
            }
        }
    }

    /**
     * @param onFolderOnly 非空时菜单里多一项「只看这个文件夹」。
     *   歌曲页传进来，播放页「更多」不传——在那里切筛选会把人从播放页拽走，没意义。
     * @param removeFromPlaylist 当前正按某个歌单筛选时传歌单名：多一项「从该歌单移除」。
     *   以前进了歌单想把某首拿出去，只能删整个歌单再重建。
     */
    fun trackMenu(
        activity: Activity,
        anchor: View,
        track: Track,
        onChanged: () -> Unit,
        onFolderOnly: ((String) -> Unit)? = null,
        removeFromPlaylist: String? = null
    ) {
        val popup = PopupMenu(activity, anchor)
        val fav = Collect.isFavorite(track.path)
        // 插播放最上面：它是最"当场就要用"的一个动作，藏在高亮/校准后面不好找
        popup.menu.add(0, 10, 0, "下一首播放")
        popup.menu.add(0, 6, 0, if (fav) "取消收藏" else "收藏")
        popup.menu.add(0, 7, 1, "加入播放列表")
        if (!removeFromPlaylist.isNullOrBlank()) {
            popup.menu.add(0, 12, 2, "从「$removeFromPlaylist」移除")
        }
        // 有播放记录才给这一项：本来就是 0 次的话没有可清的
        val playedTimes = cc.fornow.music.data.PlayCount.of(track.path)
        if (playedTimes > 0) popup.menu.add(0, 13, 2, "清除播放次数（$playedTimes 次）")
        popup.menu.add(0, 9, 2, "识别歌名/歌手")
        popup.menu.add(0, 1, 3, "补全歌曲信息")
        popup.menu.add(0, 2, 3, "歌曲信息 / 手动修改")
        popup.menu.add(0, 3, 4, "查看歌词")
        // 抓错了歌词却没有"删掉"的入口，只能反复点重新获取。有歌词才给这一项
        if (!track.meta?.lyrics.isNullOrBlank()) popup.menu.add(0, 15, 4, "清除已获取的歌词")
        val offNow = cc.fornow.music.util.lyricOffsetOf(track)
        popup.menu.add(
            0, 8, 5,
            if (offNow == 0) "歌词校准" else "歌词校准（${if (offNow > 0) "+" else ""}${offNow}ms）"
        )
        popup.menu.add(0, 4, 6, "隐藏这首歌")
        if (onFolderOnly != null) {
            val dir = track.folder
            if (dir.isNotBlank()) popup.menu.add(0, 11, 8, "只看这个文件夹（${dir.substringAfterLast('/')}）")
        }
        popup.menu.add(0, 14, 7, "导出封面到相册")
        popup.menu.add(0, 5, 7, "复制文件路径")
        popup.setOnMenuItemClickListener { item ->
            val act = activity as? AppCompatActivity
            when (item.itemId) {
                1 -> act?.let { enrich(it, track, onChanged) }
                2 -> act?.let { showInfo(it, track, onChanged) }
                3 -> act?.let { showLyrics(it, track, onChanged) }
                15 -> act?.let { clearLyrics(it, track, onChanged) }
                4 -> hideTrack(activity, track, onChanged)
                5 -> copyPath(activity, track.path)
                6 -> act?.let { toggleFavorite(it, track, onChanged) }
                7 -> act?.let { addToPlaylist(it, track, onChanged) }
                12 -> act?.let {
                    val name = removeFromPlaylist
                    if (name.isNullOrBlank()) return@let
                    if (Collect.removeFrom(name, track.path)) {
                        toast(it, "已从「$name」移除")
                        // 歌单是合并写，改完立刻退后台/被划掉也要真正落盘
                        App.scope.launch { runCatching { Collect.flushNow() } }
                        onChanged()
                    } else {
                        toast(it, "这首已经不在「$name」里了")
                    }
                }
                8 -> act?.let { lyricOffset(it, track, onChanged) }
                13 -> {
                    // 单曲次数清零：以前只能整体清空全部统计，想拿掉一首"其实只点开过一次"的
                    // 歌就得把整份记录一起删了
                    val n = cc.fornow.music.data.PlayCount.remove(track.path)
                    toast(activity, if (n > 0) "已清除这首的播放次数（原来 $n 次）" else "这首本来没有播放记录")
                    onChanged()
                }
                14 -> act?.let { saveCover(it, track) }
                9 -> act?.let { identify(it, track, onChanged) }
                11 -> onFolderOnly?.invoke(track.folder)
                10 -> if (PlayerHub.insertNext(activity, track)) {
                    val hint = PlayerHub.insertHint()
                    toast(
                        activity,
                        "已插到下一首：${track.displayTitle}" + if (hint != null) "\n$hint" else ""
                    )
                } else {
                    toast(activity, "插入失败，先放一首歌再试")
                }
            }
            true
        }
        runCatching { popup.show() }
    }

    private fun copyPath(activity: Activity, path: String) {
        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("path", path))
        toast(activity, "路径已复制")
    }

    private fun hideTrack(activity: Activity, track: Track, onChanged: () -> Unit) {
        val hidden = App.settings.hiddenPaths
        hidden.add(track.path)
        App.settings.hiddenPaths = hidden
        if (activity is AppCompatActivity) {
            activity.lifecycleScope.launch {
                // 隐藏只是过滤条件，重算即可，不用重扫全盘
                withContext(Dispatchers.IO) { Library.rebuild(App.settings) }
                toast(activity, "已隐藏：${track.displayTitle}（可在设置页「隐藏的歌曲」全部恢复）")
                onChanged()
            }
        }
    }

    // ---------------- 歌曲信息 ----------------

    fun showInfo(activity: AppCompatActivity, track: Track, onChanged: () -> Unit) {
        val sb = StringBuilder()
        sb.append("标题：").append(track.displayTitle).append('\n')
        sb.append("艺术家：").append(track.displayArtist).append('\n')
        // 没专辑时 displayAlbum 会兜底成"未知专辑"，这里不列
        if (!isUnknown(track.meta?.album ?: track.album)) {
            sb.append("专辑：").append(track.displayAlbum).append('\n')
        }
        if (track.displayYear > 0) sb.append("年份：").append(track.displayYear).append('\n')
        if (track.displayGenre.isNotBlank()) sb.append("曲风：").append(track.displayGenre).append('\n')
        sb.append("时长：").append(fmtTime(track.duration)).append('\n')
        // 加进曲库的日期：判断"这首是不是刚下进来的"比文件名靠谱，
        // 有些机器读不到这列（为 0）时不显示，别摆一行 1970
        if (track.dateAdded > 0) {
            sb.append("加入曲库：").append(
                java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT)
                    .format(java.util.Date(track.dateAdded * 1000L))
            ).append('\n')
        }
        val played = cc.fornow.music.data.PlayCount.of(track.path)
        sb.append("播放次数：").append(if (played > 0) "$played 次" else "还没播放过").append('\n')
        sb.append("大小：").append(fmtSize(track.size)).append('\n')
        sb.append("格式：").append(track.ext.uppercase().ifBlank { "未知" }).append('\n')
        // 只知道有记录就写"已补全"会骗人：只存了歌词或歌词校准也算有记录
        val m = track.meta
        val hasBasic = m != null && (!m.title.isNullOrBlank() || !m.artist.isNullOrBlank() ||
            !m.album.isNullOrBlank() || m.year > 0 || !m.genre.isNullOrBlank())
        sb.append("补充信息：").append(
            when {
                m == null -> "无"
                hasBasic -> "已补全（${m.source ?: "手动"}）"
                else -> "仅有歌词/歌词校准"
            }
        ).append('\n')
        if (!m?.lyrics.isNullOrBlank()) sb.append("歌词：已获取").append('\n')
        // 显示"实际生效"的偏移：逐曲校准优先，没校准过就用设置里的全局默认。
        // 只读 meta.lyrOffsetMs 的话，设了全局 +300 的用户在这里看到的是"没有偏移"，对不上耳朵
        val offsetNow = cc.fornow.music.util.lyricOffsetOf(track)
        if (offsetNow != 0) {
            val per = m?.lyrOffsetMs ?: 0
            sb.append("歌词偏移：").append(if (offsetNow > 0) "+" else "")
                .append(offsetNow).append("ms")
                .append(if (per == 0) "（全局默认）" else "（这首单独校准）")
                .append('\n')
        }
        // 拆开写：一行完整路径在手机上层数一多就折成两三行，文件名和目录各自看不出边界
        sb.append("文件名：").append(track.path.substringAfterLast('/')).append('\n')
        sb.append("所在文件夹：").append('\n')
            .append(track.path.substringBeforeLast('/', "")).append('\n')
        sb.append("完整路径：").append('\n').append(track.path)

        val d = activity.resources.displayMetrics.density
        val tv = TextView(activity).apply {
            text = sb.toString()
            setTextIsSelectable(true)
            setLineSpacing(4f * d, 1f)
            // 原来是裸 px：密度 3 的屏上等于 16dp/10dp，密度 1 的老机器上只有 48px 里的一半都不到，
            // 正文几乎贴边。统一按 dp 走
            setPadding((16 * d).toInt(), (12 * d).toInt(), (16 * d).toInt(), 0)
            setTextColor(0xFFF1F1F4.toInt())
            textSize = 13f
        }
        val scroll = ScrollView(activity).apply { addView(tv) }
        MaterialAlertDialogBuilder(activity)
            .setTitle("歌曲信息")
            .setView(scroll)
            .setPositiveButton("补全信息") { _, _ -> enrich(activity, track, onChanged) }
            .setNeutralButton("手动修改") { _, _ -> manualEdit(activity, track, onChanged) }
            .setNegativeButton("关闭", null)
            .show()
    }

    fun manualEdit(activity: AppCompatActivity, track: Track, onChanged: () -> Unit) {
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 16, 48, 0)
        }
        // 预填不能用 displayXxx 的兜底值，否则一保存就把"未知艺术家/未知专辑"写进记录里
        // 预填只用手上真有的信息：meta 优先，其次文件标签本身；
        // 不能用 displayTitle（会退到文件名），否则什么都不改只点保存，就把文件名当成歌名记进补全表
        val title = makeInput(activity, "歌名", track.meta?.title ?: track.title)
        val artist = makeInput(
            activity, "艺术家",
            track.meta?.artist ?: track.artist.takeIf { !isUnknown(it) }.orEmpty()
        )
        val album = makeInput(
            activity, "专辑",
            track.meta?.album ?: track.album.takeIf { !isUnknown(it) }.orEmpty()
        )
        val year = makeInput(activity, "年份", if (track.displayYear > 0) track.displayYear.toString() else "")
        year.inputType = InputType.TYPE_CLASS_NUMBER
        val genre = makeInput(activity, "曲风", track.displayGenre)
        box.addView(title.parent as View)
        box.addView(artist.parent as View)
        box.addView(album.parent as View)
        box.addView(year.parent as View)
        box.addView(genre.parent as View)

        MaterialAlertDialogBuilder(activity)
            .setTitle("手动修改信息")
            .setView(ScrollView(activity).apply { addView(box) })
            .setPositiveButton("保存") { _, _ ->
                val o = track.meta?.copy() ?: MetaOverride()
                o.title = cleaned(title.text.toString())
                o.artist = cleaned(artist.text.toString())
                o.album = cleaned(album.text.toString())
                o.year = (year.text.toString().trim().toIntOrNull() ?: 0).coerceIn(0, 2100)
                o.genre = cleaned(genre.text.toString())
                o.source = "手动"
                // 判空要连歌词校准一起看：只做过「歌词校准」的歌（meta 里只有 lyrOffsetMs），
                // 以前打开手动修改、什么都不改点保存，会被判成"什么都没填"整条删掉，
                // 用户辛苦对齐的偏移就这么没了
                val empty = o.title.isNullOrBlank() && o.artist.isNullOrBlank() &&
                    o.album.isNullOrBlank() && o.year <= 0 && o.genre.isNullOrBlank() &&
                    o.coverPath.isNullOrBlank() && o.lyrics.isNullOrBlank() && o.lyrOffsetMs == 0
                if (empty) {
                    // 全空就等于"什么都没填"，别留一条空记录占着补全表。
                    // 联网补全下的封面图也一起删掉：sweep 只回收 auto_ 前缀那批，
                    // md5_时间戳.jpg 没人再引用就永远留在私有目录里
                    cc.fornow.music.util.Covers.discard(track.meta?.coverPath)
                    MetaStore.remove(track.path)
                    track.meta = null
                } else {
                    MetaStore.put(track.path, o)
                    track.meta = o
                }
                toast(activity, if (empty) "已清空这首歌的补充信息" else "已保存")
                Library.refreshMetaAsync(activity.lifecycleScope, onChanged)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 空串和"未知xx"都当没填，别写进补全记录 */
    private fun cleaned(s: String): String? =
        s.trim().ifBlank { null }?.takeIf { !isUnknown(it) }

    private fun makeInput(ctx: Context, hint: String, value: String): EditText {
        val d = ctx.resources.displayMetrics.density
        val wrap = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, (6 * d).toInt(), 0, 0)
        }
        val tv = TextView(ctx).apply {
            text = hint
            textSize = 11.5f
            setTextColor(0xFF83838E.toInt())
        }
        val et = EditText(ctx).apply {
            setText(value)
            setSingleLine(true)
            textSize = 14f
            setTextColor(0xFFF1F1F4.toInt())
        }
        wrap.addView(tv)
        wrap.addView(et)
        return et
    }

    // ---------------- 歌词 ----------------

    /**
     * 通知栏 / 锁屏自检：把"系统那边到底哪一环关着"直接列出来。
     *
     * 这两处都不显示时，能出问题的地方只有几个：应用通知总开关、媒体通知渠道被关、
     * 播放服务没起来、ROM 的锁屏通知开关。让用户对着这几行看，比反复猜快得多。
     */
    fun notifSelfCheck(activity: AppCompatActivity) {
        val ctx = activity.applicationContext
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        val sb = StringBuilder()
        sb.append("Android ").append(android.os.Build.VERSION.RELEASE)
            .append("（API ").append(android.os.Build.VERSION.SDK_INT).append("）\n\n")
        val enabled = androidx.core.app.NotificationManagerCompat.from(ctx).areNotificationsEnabled()
        sb.append("① 应用通知总开关：")
            .append(if (enabled) "已开启" else "★ 已关闭 —— 通知栏和锁屏都不会出现播放控制").append('\n')
        val chan = { id: String, name: String ->
            val txt = if (android.os.Build.VERSION.SDK_INT < 26) {
                "系统版本低，无渠道"
            } else {
                when (nm.getNotificationChannel(id)?.importance) {
                    null -> "还没创建（播放一次后会有）"
                    android.app.NotificationManager.IMPORTANCE_NONE -> "★ 已被关闭"
                    android.app.NotificationManager.IMPORTANCE_MIN,
                    android.app.NotificationManager.IMPORTANCE_LOW -> "正常"
                    else -> "正常"
                }
            }
            sb.append("② 渠道「").append(name).append("」：").append(txt).append('\n')
        }
        chan(cc.fornow.music.play.LyricNotificationProvider.CHANNEL, "播放与歌词")
        val inst = cc.fornow.music.play.PlaybackService.INSTANCE
        sb.append("③ 播放服务：")
            .append(if (inst == null) "未启动（先放一首歌）" else inst.debugInfo())
            .append('\n')
        sb.append("④ 当前曲目：").append(cc.fornow.music.play.PlayerHub.current(ctx)?.displayTitle ?: "无")
            .append('\n')
        sb.append("⑤ 通知栏歌词开关：").append(if (App.settings.notifyLyric) "开" else "关")
            .append(if (android.os.Build.VERSION.SDK_INT >= 33) "（13 及以上歌词改由系统媒体卡渲染）" else "")
            .append('\n')
        sb.append("⑥ 桌面歌词悬浮窗权限：")
            .append(if (android.provider.Settings.canDrawOverlays(ctx)) "已授权" else "未授权").append('\n')
        // 播放器状态：出现"队列有歌但播放器 0 首"就能直接判定是播放器与队列脱节，
        // 那种情况下按钮点了才完全没反应
        sb.append("⑦ 播放器：")
        val p = cc.fornow.music.play.PlayerHub.exoOrNull
        if (p == null) {
            sb.append("还没创建（还没放过歌）").append('\n')
        } else {
            sb.append("队列 ").append(p.mediaItemCount).append(" 首，当前第 ")
                .append(p.currentMediaItemIndex + 1).append(" 首，")
                .append(
                    when (p.playbackState) {
                        androidx.media3.common.Player.STATE_IDLE -> "空闲"
                        androidx.media3.common.Player.STATE_BUFFERING -> "缓冲中"
                        androidx.media3.common.Player.STATE_READY -> "就绪"
                        else -> "播放结束"
                    }
                )
                .append(if (p.playWhenReady) "，应播放" else "，应暂停")
                .append("；内存队列 ").append(cc.fornow.music.play.PlayerHub.queue.size).append(" 首；")
                .append(
                    when (p.repeatMode) {
                        androidx.media3.common.Player.REPEAT_MODE_ONE -> "单曲循环"
                        androidx.media3.common.Player.REPEAT_MODE_ALL -> "列表循环"
                        else -> "顺序播放"
                    }
                )
                .append('\n')
        }
        // 系统里到底有没有这条通知：0 条说明通知压根没发出去（权限/渠道/前台服务被拒），
        // 有 1 条却看不见，才是 ROM 折叠或锁屏显示被单独关掉
        val active = if (android.os.Build.VERSION.SDK_INT >= 23) {
            nm.activeNotifications?.filter { it.packageName == ctx.packageName }?.size ?: 0
        } else 0
        sb.append("⑧ 本应用当前活跃通知：").append(active).append(" 条")
            .append(if (active == 0) "（播放时应当有 1 条媒体卡；为 0 说明没发出去）" else "")
            .append('\n')
        sb.append("\n前两项里出现 ★ 就是系统层面关着，点下面的「通知设置」打开即可。")
        sb.append("\n如果都正常还不显示，多半是 ROM 的「锁屏通知」被单独关掉了：")
        sb.append("到系统设置的锁屏/通知里，把小羽音乐的通知允许在锁屏显示。")

        val d = activity.resources.displayMetrics.density
        val tv = TextView(activity).apply {
            text = sb.toString()
            setTextIsSelectable(true)
            setLineSpacing(6f * d, 1f)
            setPadding((16 * d).toInt(), (12 * d).toInt(), (16 * d).toInt(), 0)
            setTextColor(0xFFF1F1F4.toInt())
            textSize = 13f
        }
        val scroll = ScrollView(activity).apply { addView(tv) }
        MaterialAlertDialogBuilder(activity)
            .setTitle("通知栏 / 锁屏自检")
            .setView(scroll)
            // 三个动作收进二级菜单：发测试通知（分辨权限/渠道）、刷新媒体通知
            // （分辨是不是首次 startForeground 没成功）、复制诊断（整段贴给开发者看）
            .setNeutralButton("诊断动作") { _, _ ->
                MaterialAlertDialogBuilder(activity)
                    .setTitle("诊断动作")
                    .setItems(
                        arrayOf("发一条测试通知", "刷新媒体通知", "复制诊断信息")
                    ) { _, w ->
                        when (w) {
                            0 -> testNotification(activity)
                            1 -> {
                                val svc = cc.fornow.music.play.PlaybackService.INSTANCE
                                if (svc == null) {
                                    toast(activity, "播放服务还没起来，先放一首歌")
                                } else {
                                    svc.refreshNotification()
                                    toast(activity, "已请求系统重画媒体通知")
                                }
                            }
                            else -> copyText(activity, sb.toString())
                        }
                    }
                    .setNegativeButton("取消", null)
                    .show()
            }
            .setPositiveButton("通知设置") { _, _ ->
                runCatching {
                    if (android.os.Build.VERSION.SDK_INT >= 26) {
                        activity.startActivity(
                            Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, activity.packageName)
                        )
                    } else {
                        activity.startActivity(
                            Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                                .setData(android.net.Uri.parse("package:" + activity.packageName))
                        )
                    }
                }
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    /**
     * 发一条普通通知，用来分开判断两件事：
     * 通知本身发不出去（权限/渠道），还是媒体卡没画出来（会话/ROM）。
     */
    private fun testNotification(activity: AppCompatActivity) {
        val ctx = activity.applicationContext
        ensurePlainChannel(ctx)
        val n = androidx.core.app.NotificationCompat.Builder(ctx, cc.fornow.music.play.LyricNotificationProvider.CHANNEL)
            .setSmallIcon(cc.fornow.music.R.drawable.ic_music)
            .setContentTitle("小羽音乐 · 通知测试")
            .setContentText("看到这条，说明通知能正常发出；播放时锁屏/通知栏没有媒体卡，就是系统没认这个会话")
            .setStyle(androidx.core.app.NotificationCompat.BigTextStyle().bigText(
                "看到这条，说明通知能正常发出。\n如果这条能出现、但播放时通知栏和锁屏没有媒体卡，"
                    + "问题在系统侧：ROM 的「锁屏通知」开关，或者系统没把这个播放会话认成当前媒体会话。"
            ))
            .setAutoCancel(true)
            .build()
        val nm = androidx.core.app.NotificationManagerCompat.from(ctx)
        // Android 13+ 发通知要 POST_NOTIFICATIONS：没有它 notify() 会被系统静默丢弃
        // （部分 ROM 还会抛 SecurityException）。先显式查一次，把原因说给用户听
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            androidx.core.content.ContextCompat.checkSelfPermission(
                ctx, android.Manifest.permission.POST_NOTIFICATIONS
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            toast(activity, "没有「通知」权限：到系统设置里允许「小羽音乐」发通知再试")
            return
        }
        // 没有通知权限时 notify 会被系统直接丢弃，先说清楚原因，
        // 不要让用户以为"点了没反应"
        if (!nm.areNotificationsEnabled()) {
            toast(activity, "这个应用的通知被关掉了：到系统设置里打开「小羽音乐」的通知再试")
            return
        }
        val r = runCatching { nm.notify(4321, n) }
        if (r.isSuccess) {
            toast(activity, "已发测试通知，看看通知栏有没有出现")
        } else {
            toast(activity, "发不出去：${r.exceptionOrNull()?.message}")
        }
    }

    /** 测试通知用的渠道：跟播放通知同一个，缺了就建 */
    private fun ensurePlainChannel(ctx: Context) {
        if (android.os.Build.VERSION.SDK_INT < 26) return
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        val id = cc.fornow.music.play.LyricNotificationProvider.CHANNEL
        if (nm.getNotificationChannel(id) != null) return
        nm.createNotificationChannel(
            android.app.NotificationChannel(
                id, "播放控制", android.app.NotificationManager.IMPORTANCE_LOW
            ).apply { setShowBadge(false) }
        )
    }

    /**
     * 把当前曲目的封面存进相册（Pictures/XiaoYuMusic）。
     * API 29+ 直接插 MediaStore，不需要任何权限；更老的系统上退回「分享封面」，
     * 由接收方应用自己去保存（那套系统写公共目录要运行时权限，不值当为一次导出申请）
     */
    fun saveCover(activity: AppCompatActivity, track: Track) {
        cc.fornow.music.util.Covers.ensureAsync(activity, track) { f ->
            // ensureAsync 的回调可能在抽封面的后台线程上，所有界面动作都要回主线程
            activity.runOnUiThread {
                if (f == null) {
                    toast(activity.applicationContext, "这首歌没有可用的封面")
                    return@runOnUiThread
                }
                val safe = track.displayTitle
                    .replace(Regex("[\\\\/:*?\"<>|\n\r\t]"), "_")
                    .trim().ifBlank { "封面" }
                val name = "小羽音乐-${safe.take(40)}.jpg"
                activity.lifecycleScope.launch {
                    val res = if (android.os.Build.VERSION.SDK_INT >= 29) {
                        withContext(Dispatchers.IO) {
                            runCatching {
                                val cv = android.content.ContentValues().apply {
                                    put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, name)
                                    put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                                    put(
                                        android.provider.MediaStore.Images.Media.RELATIVE_PATH,
                                        "Pictures/XiaoYuMusic"
                                    )
                                    put(android.provider.MediaStore.Images.Media.IS_PENDING, 1)
                                }
                                val cr = activity.contentResolver
                                val base = android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                                val uri = cr.insert(base, cv)
                                    ?: throw IllegalStateException("系统拒绝写入相册")
                                // 写完再把它标成"已完成"，否则相册里会出现一张永远转圈的空图
                                (cr.openOutputStream(uri)
                                    ?: throw IllegalStateException("打不开相册文件")).use { out ->
                                    f.inputStream().use { it.copyTo(out) }
                                }
                                val done = android.content.ContentValues().apply {
                                    put(android.provider.MediaStore.Images.Media.IS_PENDING, 0)
                                }
                                cr.update(uri, done, null, null)
                            }
                        }
                    } else null
                    when {
                        res?.isSuccess == true -> toast(activity, "已存到相册：Pictures/XiaoYuMusic")
                        res != null ->
                            toast(activity, "保存失败：${res.exceptionOrNull()?.message ?: "未知原因"}")
                        // 老系统：交给分享面板，微信/相册应用都能收
                        else -> shareImage(activity, f)
                    }
                }
            }
        }
    }

    /**
     * 删掉这首歌已获取的歌词。
     * 以前抓错了（同名歌、翻唱、纯音乐）只能反复"重新获取"，一旦联网又抓回同一份错的，
     * 没法先回到"没有歌词"的状态。
     */
    private fun clearLyrics(activity: AppCompatActivity, track: Track, onChanged: () -> Unit) {
        val m = track.meta
        if (m == null || m.lyrics.isNullOrBlank()) {
            toast(activity, "这首歌没有已获取的歌词")
            return
        }
        val o = m.copy()
        o.lyrics = null
        // 只清歌词：这条记录如果还存着别的（手动改的标题、校准、封面）就留着，否则整条删掉
        val stillUsed = !o.title.isNullOrBlank() || !o.artist.isNullOrBlank() ||
            !o.album.isNullOrBlank() || o.year > 0 || !o.genre.isNullOrBlank() ||
            !o.coverPath.isNullOrBlank() || o.lyrOffsetMs != 0
        // 重新抓取也不会再自动带回来：autoEnrich 只补没有歌词的，
        // 用户要的正是"现在这首歌没有歌词"这个状态
        if (stillUsed) {
            cc.fornow.music.data.MetaStore.put(track.path, o)
            track.meta = o
        } else {
            cc.fornow.music.data.MetaStore.remove(track.path)
            track.meta = null
        }
        toast(activity, "已清除《${track.displayTitle}》的歌词")
        Library.refreshMetaAsync(activity.lifecycleScope, onChanged)
    }

    private fun shareImage(activity: AppCompatActivity, f: java.io.File) {
        val ok = runCatching {
            val uri = androidx.core.content.FileProvider.getUriForFile(
                activity, "${activity.packageName}.fileprovider", f
            )
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "image/*"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            activity.startActivity(Intent.createChooser(send, "保存封面"))
        }.isSuccess
        if (!ok) toast(activity, "没有能接收图片的应用")
    }

    /**
     * 把当前歌词原样存成 .lrc 分享出去（别的播放器、电脑上也能用）。
     * 缓存目录里只留最近一份，避免每导一次就多一个文件。
     */
    fun exportLrc(activity: AppCompatActivity, track: Track) {
        val raw = track.lyricsRaw
        if (raw.isNullOrBlank()) {
            toast(activity, "还没有歌词，先联网获取")
            return
        }
        activity.lifecycleScope.launch {
            val file = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = java.io.File(activity.cacheDir, "export").apply { mkdirs() }
                    dir.listFiles { f -> f.name.endsWith(".lrc", ignoreCase = true) }
                        ?.forEach { it.delete() }
                    val name = track.displayTitle
                        .replace(Regex("[\\\\/:*?\"<>|\n\r\t]"), "_")
                        .trim()
                        .ifBlank { "歌词" }
                    val f = java.io.File(dir, name.take(60) + ".lrc")
                    f.writeText(raw)
                    f
                }.getOrNull()
            }
            if (activity.isFinishing ||
                (android.os.Build.VERSION.SDK_INT >= 17 && activity.isDestroyed)
            ) return@launch
            if (file == null) {
                toast(activity, "导出失败：写不进缓存目录")
                return@launch
            }
            val ok = runCatching {
                val uri = androidx.core.content.FileProvider.getUriForFile(
                    activity, "${activity.packageName}.fileprovider", file
                )
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "*/*"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_SUBJECT, "歌词：${track.displayTitle}")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                activity.startActivity(Intent.createChooser(send, "导出歌词"))
            }.isSuccess
            if (!ok) toast(activity, "没有接收应用，文件已生成：${file.absolutePath}")
        }
    }

    fun showLyrics(activity: AppCompatActivity, track: Track, onChanged: () -> Unit) {
        val raw = track.lyricsRaw
        if (raw.isNullOrBlank()) {
            MaterialAlertDialogBuilder(activity)
                .setTitle("还没有歌词")
                .setMessage("要联网获取《${track.displayTitle}》的歌词吗？")
                .setPositiveButton("联网获取") { _, _ -> fetchLyrics(activity, track, onChanged) }
                .setNegativeButton("取消", null)
                .show()
            return
        }
        val plain = stripLrc(raw)
        if (plain.isBlank()) {
            // 有些条目只带时间轴、没有正文，直接弹空框会让人以为坏了
            MaterialAlertDialogBuilder(activity)
                .setTitle("歌词")
                .setMessage("这条歌词只有时间轴，没有可用文本。可以换一首，或点「重新获取」试试。")
                .setPositiveButton("重新获取") { _, _ -> fetchLyrics(activity, track, onChanged) }
                .setNegativeButton("关闭", null)
                .show()
            return
        }
        val dl = activity.resources.displayMetrics.density
        val tv = TextView(activity).apply {
            text = plain
            setTextIsSelectable(true)
            setLineSpacing(14f, 1.05f)
            // 原来是裸 px（密度 1 的机器上只有 48px≈16dp，正文几乎贴边）
            setPadding((16 * dl).toInt(), (14 * dl).toInt(), (16 * dl).toInt(), (14 * dl).toInt())
            setTextColor(0xFFE8E8EE.toInt())
            textSize = 14f
        }
        val scroll = ScrollView(activity).apply { addView(tv) }
        MaterialAlertDialogBuilder(activity)
            .setTitle("歌词")
            .setView(scroll)
            // 导出放主要位置：抓到的歌词只有本应用能用太浪费，存成 .lrc 电脑/车机也能读
            .setPositiveButton("导出 .lrc") { _, _ -> exportLrc(activity, track) }
            .setNeutralButton("重新获取") { _, _ -> fetchLyrics(activity, track, onChanged) }
            .setNegativeButton("关闭", null)
            .show()
    }

    private fun fetchLyrics(activity: AppCompatActivity, track: Track, onChanged: () -> Unit) {
        val dlg = progress(activity, "正在获取歌词…")
        activity.lifecycleScope.launch {
            val r = withProgress(dlg) {
                MetaFetcher.lyrics(
                    track.displayTitle, track.displayArtist, track.displayAlbum, track.duration / 1000
                )
            }
            if (activity.isFinishing || (android.os.Build.VERSION.SDK_INT >= 17 && activity.isDestroyed)) return@launch
            if (r.isFailure) {
                toast(activity, "获取歌词失败：${r.exceptionOrNull()?.message ?: "网络异常"}")
                return@launch
            }
            val lyr = r.getOrNull()
            val text = lyr?.synced?.ifBlank { null } ?: lyr?.plain
            if (text.isNullOrBlank() || stripLrc(text).isBlank()) {
                toast(activity, "没找到可用歌词")
                return@launch
            }
            val o = track.meta?.copy() ?: MetaOverride()
            // 只有真的换到了另一份歌词才清偏移。以前是无条件清零：
            // 用户校准好的歌，手滑点一下「重新获取」抓到一模一样的词，辛苦对齐的偏移就没了
            val sameLyrics = text == o.lyrics
            o.lyrics = text
            if (!sameLyrics) o.lyrOffsetMs = 0
            MetaStore.put(track.path, o)
            track.meta = o
            // 和 Enricher.fetchLyrics 保持一致：立刻落盘。只走合并写的话，
            // 用户抓完歌词马上切歌/退后台把进程划掉，这份歌词就白抓了
            withContext(Dispatchers.IO) {
                MetaStore.flush()
                Library.refreshMeta()
            }
            // 落盘这一下要几十毫秒，期间用户可能已经退出去了；
            // showLyrics 里是直接 popup 一个 AlertDialog，页面没了再 show() 会 BadTokenException 崩掉
            if (activity.isFinishing ||
                (android.os.Build.VERSION.SDK_INT >= 17 && activity.isDestroyed)
            ) return@launch
            onChanged()
            showLyrics(activity, track, onChanged)
        }
    }

    // ---------------- 联网补全 ----------------

    /**
     * 识别歌名/歌手：读文件标签 + 拆文件名拿到线索，联网核对后落成补全记录。
     * 给"歌名歌手全空、列表里只剩文件名"的歌用。
     */
    fun identify(activity: AppCompatActivity, track: Track, onChanged: () -> Unit) {
        val dlg0 = progress(activity, "正在读取文件信息…")
        activity.lifecycleScope.launch {
            // 读 ID3/FLAC/M4A 标签是真实文件 IO（有的文件头几 MB 要读），别压在 UI 线程上
            val local = withContext(Dispatchers.IO) {
                runCatching { cc.fornow.music.data.Identifier.localGuess(track) }.getOrDefault(emptyList())
            }
            runCatching { dlg0.dismiss() }
            // 读标签是异步的，回来时用户可能已经退出：这时 show() 会 BadTokenException 崩掉
            if (activity.isFinishing || activity.isDestroyed) return@launch
            identifyWith(activity, track, local, onChanged)
        }
    }

    private fun identifyWith(
        activity: AppCompatActivity,
        track: Track,
        local: List<cc.fornow.music.data.Identifier.Guess>,
        onChanged: () -> Unit
    ) {
        if (local.isEmpty()) {
            MaterialAlertDialogBuilder(activity)
                .setTitle("识别歌名/歌手")
                .setMessage(
                    "这个文件里没有写歌名/歌手标签，文件名里也拆不出线索。\n\n" +
                        "可以把文件重命名成「歌手 - 歌名.mp3」再识别一次，或者直接手动填。"
                )
                .setPositiveButton("手动修改") { _, _ -> manualEdit(activity, track, onChanged) }
                .setNegativeButton("知道了", null)
                .show()
            return
        }
        val dlg = progress(activity, "正在识别「${track.fileName}」…")
        activity.lifecycleScope.launch {
            // 本地线索上面已经读过一遍了（identify() 里再读一次等于把 ID3 标签读两遍）
            val r = withProgress(dlg) { cc.fornow.music.data.Identifier.identify(track, local) }
            if (activity.isFinishing ||
                (android.os.Build.VERSION.SDK_INT >= 17 && activity.isDestroyed)
            ) return@launch
            if (r.isFailure) {
                toast(activity, "识别失败：${r.exceptionOrNull()?.message ?: "网络异常"}")
                return@launch
            }
            val m = r.getOrNull()
            if (m == null) {
                // 本地有线索，只是网上核对不上：把线索直接摊开，让用户自己决定用不用
                val hint = local.joinToString("\n") {
                    val a = if (it.artist.isBlank()) "" else "${it.artist} - "
                    "· $a${it.title}（${it.from}）"
                }
                MaterialAlertDialogBuilder(activity)
                    .setTitle("没能在网上核对到")
                    .setMessage("本地读到的线索：\n$hint\n\n可以先用这些信息（之后再联网补封面和歌词），也可以手动改。")
                    .setPositiveButton("用本地线索") { _, _ ->
                        val g = local.first()
                        val o = track.meta?.copy() ?: MetaOverride()
                        // 歌名/歌手被换掉了，之前那份歌词是对着另一首歌抓的，
                        // 留着它，播放页就会滚一首完全不相干的词
                        val changed = (g.title.isNotBlank() && g.title != o.title) ||
                            (g.artist.isNotBlank() && g.artist != o.artist)
                        if (changed) {
                            o.lyrics = null
                            o.lyrOffsetMs = 0
                        }
                        o.title = g.title
                        if (g.artist.isNotBlank()) o.artist = g.artist
                        o.source = "识别"
                        MetaStore.put(track.path, o)
                        track.meta = o
                        toast(activity, "已按本地线索保存：${g.title}")
                        Library.refreshMetaAsync(activity.lifecycleScope, onChanged)
                    }
                    .setNeutralButton("手动修改") { _, _ -> manualEdit(activity, track, onChanged) }
                    .setNegativeButton("取消", null)
                    .show()
                return@launch
            }
            val c = m.candidate
            MaterialAlertDialogBuilder(activity)
                .setTitle("识别到：${c.title}")
                .setMessage(
                    buildString {
                        append("歌名：").append(c.title).append('\n')
                        append("歌手：").append(c.artist.ifBlank { "未知" }).append('\n')
                        if (c.album.isNotBlank()) append("专辑：").append(c.album).append('\n')
                        if (c.year > 0) append("年份：").append(c.year).append('\n')
                        append("来源：").append(c.source)
                            .append("（本地线索：").append(m.guess.from).append("）")
                    }
                )
                .setPositiveButton("用这个") { _, _ ->
                    val p2 = progress(activity, "正在保存封面与歌词…")
                    activity.lifecycleScope.launch {
                        // 走 withProgress：setCancelable(false) 的框只有靠它保证一定关掉。
                        // 这里原来是手工 dismiss，中途抛异常（取消/IO 故障）框就永远挂在屏幕上点不掉
                        val ok = withProgress(p2) {
                            Enricher.apply(activity.applicationContext, track, c)
                        }.getOrDefault(false)
                        // 和下面 enrich() 的同类分支保持一致：抓封面+歌词可能跑几秒，
                        // 回来时页面已关就只把补全结果刷进库，不再对着销毁的 Activity 弹 toast。
                        // 这里不能借 activity.lifecycleScope（已取消，合并窗口里的记录会丢），
                        // 直接用 App.scope 落盘
                        if (activity.isFinishing ||
                            (android.os.Build.VERSION.SDK_INT >= 17 && activity.isDestroyed)
                        ) {
                            App.scope.launch {
                                runCatching { MetaStore.flush() }
                                runCatching { Library.refreshMeta() }
                            }
                            return@launch
                        }
                        toast(activity, if (ok) "已识别并保存：${c.title}" else "保存失败，请稍后再试")
                        // 统一入口：重读补全记录 + 重排 + 落盘，别让 400ms 合并窗口把改动吞掉
                        Library.refreshMetaAsync(activity.lifecycleScope, onChanged)
                    }
                }
                .setNeutralButton("看其他结果") { _, _ -> enrich(activity, track, onChanged) }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    fun enrich(activity: AppCompatActivity, track: Track, onChanged: () -> Unit) {
        val dlg = progress(activity, "正在搜索「${track.displayTitle}」…")
        activity.lifecycleScope.launch {
            // 文件名线索先落地：本地解析几乎不耗时，联网前列表里就已经有像样的歌名歌手
            withContext(Dispatchers.IO) { runCatching { cc.fornow.music.data.Identifier.applyFileNameHint(track) } }
            val r = withProgress(dlg) {
                MetaFetcher.search(
                    track.displayTitle, track.displayArtist, track.displayAlbum, track.duration / 1000
                )
            }
            if (activity.isFinishing || (android.os.Build.VERSION.SDK_INT >= 17 && activity.isDestroyed)) return@launch
            if (r.isFailure) {
                toast(activity, "联网搜索失败：${r.exceptionOrNull()?.message ?: "网络异常"}，稍后再试")
                return@launch
            }
            // 本地候选排在最前面：文件名里解析出来的歌名歌手，零等待就能选，
            // 联网查不到的那些歌（小众/翻唱/现场）也不至于完全没得补
            val fn = cc.fornow.music.data.Identifier.fileNameInfo(track)
            val list = ArrayList<MetaFetcher.Candidate>()
            if (fn != null && fn.title.isNotBlank()) {
                list.add(
                    MetaFetcher.Candidate(
                        title = fn.title,
                        artist = fn.artist,
                        album = "",
                        year = fn.year,
                        genre = "",
                        artworkUrl = null,
                        source = "文件名",
                        durationSec = (track.duration / 1000).toInt(),
                        score = 0
                    )
                )
            }
            list.addAll(r.getOrNull().orEmpty())
            if (list.isEmpty()) {
                toast(activity, "没有搜到匹配结果，可以试试手动修改信息后再补全")
                return@launch
            }
            val labels = list.map {
                buildString {
                    append(it.title).append(" — ").append(it.artist)
                    append("\n")
                    append(it.album.ifBlank { "未知专辑" })
                    if (it.year > 0) append(" · ").append(it.year)
                    if (it.durationSec > 0) append(" · ").append(fmtTime(it.durationSec * 1000L))
                    append("  [").append(it.source).append("]")
                }
            }.toTypedArray()
            MaterialAlertDialogBuilder(activity)
                .setTitle("选择匹配的信息")
                .setItems(labels) { _, which ->
                    val c = list[which]
                    val p = progress(activity, "正在保存封面与歌词…")
                    activity.lifecycleScope.launch {
                        val ok = withProgress(p) {
                            Enricher.apply(activity.applicationContext, track, c)
                        }.getOrDefault(false)
                        if (activity.isFinishing || activity.isDestroyed) return@launch
                        if (ok) {
                            toast(activity, "已补全：${track.displayTitle}")
                            // 统一入口：重读补全记录 + 重排 + 落盘。
                            // 只调 refreshMeta 的话，补全完立刻退后台，这批补全记录还在 400ms 合并窗口里
                            Library.refreshMetaAsync(activity.lifecycleScope, onChanged)
                        } else {
                            toast(activity, "保存失败，请稍后再试")
                        }
                    }
                }
                .setNegativeButton("取消", null)
                .show()
        }
    }

    fun progress(activity: Activity, msg: String): androidx.appcompat.app.AlertDialog {
        val dlg = MaterialAlertDialogBuilder(activity)
            .setMessage(msg)
            .setCancelable(false)
            .create()
        try {
            dlg.show()
        } catch (_: Exception) {
            // 页面已经关掉了，别崩
        }
        return dlg
    }
}
