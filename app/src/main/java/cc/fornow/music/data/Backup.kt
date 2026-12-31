package cc.fornow.music.data

import android.content.Context
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 备份与恢复。
 *
 * 备份的只是"应用内数据"：设置、收藏、歌单、补全信息（标题/歌手/封面路径/歌词/校准）。
 * 不含音频文件本身，换机后把歌拷过去、路径一致就能接着用。
 * 格式是单个 JSON，导出到 cache 目录后走系统分享（FileProvider）。
 */
object Backup {

    private const val APP = "XiaoYuMusic"
    private const val FORMAT = 1

    data class Result(val ok: Boolean, val msg: String)

    fun buildJson(ctx: Context): String {
        val s = Settings(ctx)
        val root = JSONObject()
        root.put("app", APP)
        root.put("format", FORMAT)
        root.put("time", System.currentTimeMillis())

        val st = JSONObject()
        st.put("minDurationSec", s.minDurationSec)
        st.put("excludeKeywords", s.excludeKeywords)
        st.put("excludeRegex", s.excludeRegex)
        st.put("includeRegex", s.includeRegex)
        st.put("onlySelected", s.onlySelectedFolders)
        st.put("autoEnrich", s.autoEnrich)
        st.put("sortMode", s.sortMode)
        st.put("excludedFolders", JSONArray(s.excludedFolders.toList()))
        st.put("includedFolders", JSONArray(s.includedFolders.toList()))
        st.put("hiddenPaths", JSONArray(s.hiddenPaths.toList()))
        st.put("desktopLyrics", s.desktopLyrics)
        st.put("playbackSpeed", s.playbackSpeed.toDouble())
        st.put("crossfadeSec", s.crossfadeSec)
        st.put("eqEnabled", s.eqEnabled)
        st.put("eqBands", JSONArray(s.eqBands))
        st.put("bassBoost", s.bassBoost)
        st.put("overlayFont", s.overlayFontSize)
        st.put("lyricScale", s.lyricScale)
        st.put("overlayAccent", s.overlayAccent)
        st.put("notifyLyric", s.notifyLyric)
        st.put("replayGain", s.replayGain)
        // 主题色（跟随封面主色后每个 App 色都不一样了）和波形画法是这轮新增的偏好，
        // 不进备份的话换机/恢复后一律回到默认紫 + 丝滑波形，用户会以为备份没恢复全
        st.put("themeAccent", cc.fornow.music.util.Themer.accent)
        st.put("waveStyle", ctx.getSharedPreferences("xy_music", Context.MODE_PRIVATE)
            .getInt("wave_style", cc.fornow.music.ui.WaveView.STYLE_SILK))
        root.put("settings", st)

        root.put("favorites", JSONArray(Collect.favoritePaths()))
        val pl = JSONObject()
        Collect.playlistNames().forEach { name ->
            val arr = JSONArray()
            Collect.playlistPaths(name).forEach { arr.put(it) }
            pl.put(name, arr)
        }
        root.put("playlists", pl)

        val meta = JSONObject()
        MetaStore.all().forEach { (path, m) -> meta.put(path, m.toJson()) }
        root.put("meta", meta)
        // 播放统计也带上：换机恢复后「最近播放」「最常播放」两档不至于一片空白
        root.put("recent", JSONArray(Recent.list()))
        val plays = JSONObject()
        PlayCount.snapshot().forEach { (path, n) -> plays.put(path, n) }
        root.put("plays", plays)
        return root.toString()
    }

    /** 导出到 cache/export/，返回文件（分享用） */
    fun exportFile(ctx: Context): File {
        val dir = File(ctx.cacheDir, "export")
        if (!dir.isDirectory) dir.mkdirs()
        // 只留最近一份，别让 cache 里攒一堆。但只清自己的 .json：
        // 这个目录同时是 M3u.build 写导出播放列表的地方，以前整目录清空，
        // 用户刚导出的 m3u8（分享选错应用、想再分享一次）会凭空消失
        dir.listFiles()?.forEach { f ->
            if (f.isFile && f.name.endsWith(".json", ignoreCase = true)) runCatching { f.delete() }
        }
        val f = File(dir, "小羽音乐-备份-${stamp()}.json")
        f.writeText(buildJson(ctx))
        return f
    }

    /** 导出并弹出系统分享，让用户存到网盘/发给自己 */
    fun share(activity: androidx.appcompat.app.AppCompatActivity) {
        activity.lifecycleScope.launch {
            val file = try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { exportFile(activity) }
            } catch (e: Exception) {
                cc.fornow.music.ui.Dialogs.toast(activity, "导出失败：${e.message ?: "无法写入缓存目录"}")
                return@launch
            }
            try {
                val uri = androidx.core.content.FileProvider.getUriForFile(
                    activity, "${activity.packageName}.fileprovider", file
                )
                val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                    type = "application/json"
                    putExtra(android.content.Intent.EXTRA_STREAM, uri)
                    putExtra(android.content.Intent.EXTRA_SUBJECT, "小羽音乐备份")
                    addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                activity.startActivity(android.content.Intent.createChooser(send, "保存备份文件"))
            } catch (e: Exception) {
                cc.fornow.music.ui.Dialogs.toast(
                    activity, "没有接收应用，文件已生成：${file.absolutePath}"
                )
            }
        }
    }

    /**
     * 从备份 JSON 恢复；返回是否成功。
     *
     * 调用方在 IO 线程跑（读文件 + 解析几千条记录），但"把记录绑回曲库、重建过滤/排序、
     * 改播放速度和增益、套均衡器"这一段必须回主线程：ExoPlayer 的方法只能在创建它的
     * 线程上调，之前从 IO 线程直接调 `setPlaybackSpeed`/`refreshGain` 会被内部检查拒掉，
     * 异常又被 runCatching 吞了，表现就是"恢复完播放速度还是旧的、增益没生效"。
     */
    suspend fun restore(ctx: Context, text: String): Result {
        val root = runCatching { JSONObject(text) }.getOrNull()
            ?: return Result(false, "不是有效的备份文件")
        if (root.optString("app") != APP) return Result(false, "这个文件不是小羽音乐的备份")
        val s = Settings(ctx)

        root.optJSONObject("settings")?.let { st ->
            runCatching {
                if (st.has("minDurationSec")) s.minDurationSec = st.optInt("minDurationSec", 40)
                if (st.has("excludeKeywords")) s.excludeKeywords = st.optString("excludeKeywords", Settings.DEFAULT_KEYWORDS)
                if (st.has("excludeRegex")) s.excludeRegex = st.optString("excludeRegex", "")
                if (st.has("includeRegex")) s.includeRegex = st.optString("includeRegex", "")
                if (st.has("onlySelected")) s.onlySelectedFolders = st.optBoolean("onlySelected", false)
                if (st.has("autoEnrich")) s.autoEnrich = st.optBoolean("autoEnrich", false)
                if (st.has("sortMode")) s.sortMode = st.optInt("sortMode", 0)
                if (st.has("excludedFolders")) s.excludedFolders = strSet(st.optJSONArray("excludedFolders"))
                if (st.has("includedFolders")) s.includedFolders = strSet(st.optJSONArray("includedFolders"))
                if (st.has("hiddenPaths")) s.hiddenPaths = strSet(st.optJSONArray("hiddenPaths"))
                if (st.has("desktopLyrics")) s.desktopLyrics = st.optBoolean("desktopLyrics", false)
                if (st.has("playbackSpeed")) s.playbackSpeed = st.optDouble("playbackSpeed", 1.0).toFloat().coerceIn(0.5f, 2f)
                if (st.has("crossfadeSec")) s.crossfadeSec = st.optInt("crossfadeSec", 0)
                if (st.has("eqEnabled")) s.eqEnabled = st.optBoolean("eqEnabled", false)
                if (st.has("eqBands")) s.eqBands = intList(st.optJSONArray("eqBands"))
                if (st.has("bassBoost")) s.bassBoost = st.optInt("bassBoost", 0)
                if (st.has("overlayFont")) s.overlayFontSize = st.optInt("overlayFont", 16)
                if (st.has("lyricScale")) s.lyricScale = st.optInt("lyricScale", 1).coerceIn(0, 3)
                if (st.has("overlayAccent")) s.overlayAccent = st.optBoolean("overlayAccent", false)
                if (st.has("notifyLyric")) s.notifyLyric = st.optBoolean("notifyLyric", false)
                if (st.has("replayGain")) s.replayGain = st.optBoolean("replayGain", false)
                if (st.has("themeAccent")) {
                    val c = st.optInt("themeAccent", cc.fornow.music.util.Themer.DEFAULT)
                    // 只认不透明的颜色，坏备份里的怪值别把整个界面刷成透明
                    if (android.graphics.Color.alpha(c) == 255) cc.fornow.music.util.Themer.set(ctx, c)
                }
                if (st.has("waveStyle")) {
                    val w = st.optInt("waveStyle", cc.fornow.music.ui.WaveView.STYLE_SILK)
                    if (w in cc.fornow.music.ui.WaveView.STYLE_SILK..cc.fornow.music.ui.WaveView.STYLE_DOTS) {
                        ctx.getSharedPreferences("xy_music", Context.MODE_PRIVATE)
                            .edit().putInt("wave_style", w).apply()
                    }
                }
            }
        }

        val favs = strList(root.optJSONArray("favorites"))
        val pls = LinkedHashMap<String, List<String>>()
        root.optJSONObject("playlists")?.let { obj ->
            obj.keys().forEach { name -> pls[name] = strList(obj.optJSONArray(name)) }
        }
        Collect.restoreFrom(favs, pls)
        // 收藏/歌单是 400ms 合并写，恢复完这一下就把它们落盘：
        // 否则下面 meta 已经进盘了，用户这时按 Home 再被系统回收，
        // 会出现"补全记录在、收藏和歌单没了"的半恢复状态
        Collect.flushNow()

        val meta = LinkedHashMap<String, MetaOverride>()
        root.optJSONObject("meta")?.let { obj ->
            obj.keys().forEach { path ->
                val o = obj.optJSONObject(path) ?: return@forEach
                runCatching { meta[path] = MetaOverride.fromJson(o) }
            }
        }
        // 老版本备份里没有统计项：只有真的带了才恢复，别把用户现有的统计抹成空
        val nRecent = if (root.has("recent")) Recent.restoreFrom(strList(root.optJSONArray("recent"))) else 0
        val plays = LinkedHashMap<String, Int>()
        root.optJSONObject("plays")?.let { obj ->
            obj.keys().forEach { p -> plays[p] = obj.optInt(p, 0) }
        }
        val nPlays = if (root.has("plays")) PlayCount.restoreFrom(plays) else 0

        if (meta.isNotEmpty() || root.has("meta")) MetaStore.replaceAll(meta)
        MetaStore.flush()
        // 换了一整套记录，回放增益的缓存也可能对应旧文件，清掉重算
        ReplayGain.clear()
        // 把新记录绑回曲库里的每个 Track 实例，再按新设置一次性重算过滤/排序/文件夹。
        // 以前 refreshMeta() 与 rebuild() 连着调：两次全表 pass、两次 buildFolders，
        // 几千首时恢复要多花几百毫秒，而它们的产物是同一个
        val bound = MetaStore.all()
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
            Library.allTracks.forEach { it.meta = bound[it.path] }
            Library.rebuild(s)
            // 这几项是"播放器实例状态"，只把设置写进去不会动到正在跑的播放器：
            // 以前恢复完备份，播放速度还是旧值、均衡器还是旧曲线、回放增益开关也要重启才生效，
            // 用户会以为"从备份恢复没恢复全"
            cc.fornow.music.play.PlayerHub.exoOrNull?.let { p ->
                runCatching { p.setPlaybackSpeed(s.playbackSpeed) }
            }
            cc.fornow.music.play.Eq.applyAll()
            // 备份里的回放增益开关可能和当前不同，要当场按新值重设音量，不然得等切歌
            cc.fornow.music.play.PlayerHub.refreshGain(applyNow = true)
        }
        return Result(
            true,
            "已恢复：设置、收藏 ${favs.size} 首、歌单 ${pls.size} 个、补全 ${meta.size} 首" +
                (if (nPlays > 0 || nRecent > 0) "、播放记录 ${maxOf(nPlays, nRecent)} 首" else "")
        )
    }

    private fun strList(arr: JSONArray?): List<String> {
        if (arr == null) return emptyList()
        val out = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            arr.optString(i).takeIf { it.isNotBlank() }?.let { out.add(it) }
        }
        return out
    }

    private fun intList(arr: JSONArray?): List<Int> {
        if (arr == null) return emptyList()
        val out = ArrayList<Int>(arr.length())
        for (i in 0 until arr.length()) out.add(arr.optInt(i, 50))
        return out
    }

    private fun strSet(arr: JSONArray?): MutableSet<String> = strList(arr).toMutableSet()

    private fun stamp(): String {
        val c = java.util.Calendar.getInstance()
        fun p(v: Int) = if (v < 10) "0$v" else "$v"
        return "${c.get(java.util.Calendar.YEAR)}${p(c.get(java.util.Calendar.MONTH) + 1)}" +
            "${p(c.get(java.util.Calendar.DAY_OF_MONTH))}-" +
            "${p(c.get(java.util.Calendar.HOUR_OF_DAY))}${p(c.get(java.util.Calendar.MINUTE))}"
    }
}
