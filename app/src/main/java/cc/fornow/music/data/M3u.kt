package cc.fornow.music.data

import android.content.Context
import android.content.Intent
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import java.io.File

/**
 * 播放列表导出为 m3u/m3u8。
 *
 * 只写路径不搬文件（标准 m3u 的语义）：换播放器、换手机时把这份 m3u 拷过去，
 * 只要歌曲目录结构一致就还能用；这也是 Musicolet / Poweramp 的导出做法。
 */
object M3u {

    /** 生成一个包含"收藏 + 全部歌单"的 m3u8 文件（UTF-8，中文不会乱码） */
    fun build(ctx: Context): File {
        val dir = File(ctx.cacheDir, "export").apply { mkdirs() }
        // 文件名带上导出时间：以前固定叫一个名字，导两次分不清是哪次，也没法同时留两份
        val f = File(dir, "小羽音乐-播放列表-${stamp()}.m3u8")
        val sb = StringBuilder()
        sb.append("#EXTM3U\n")

        fun appendSection(name: String, tracks: List<Track>) {
            if (tracks.isEmpty()) return
            // 歌单名/歌名里混进换行会把 m3u 一行拆成两行，整份文件解析就乱了
            fun oneLine(v: String) = v.replace(Regex("[\\r\\n]+"), " ").trim()
            sb.append("# 播放列表：").append(oneLine(name)).append("（").append(tracks.size).append(" 首）\n")
            tracks.forEach { t ->
                val sec = (t.duration / 1000).toInt().coerceAtLeast(-1)
                sb.append("#EXTINF:").append(sec).append(',')
                    .append(oneLine(t.displayArtist)).append(" - ").append(oneLine(t.displayTitle)).append('\n')
                // 路径同样要单行化：带换行的怪文件名会把一行拆成两行，整份文件就解析歪了
                sb.append(oneLine(t.path)).append('\n')
            }
        }

        appendSection("收藏", Collect.favoriteTracks())
        Collect.playlistNames().forEach { name ->
            appendSection(name, Collect.tracksOf(name))
        }
        f.writeText(sb.toString())
        return f
    }

    /** 导出并弹系统分享（存到"下载"里也行，这里走分享省掉存储权限） */
    fun share(activity: AppCompatActivity) {
        // 几千首时拼字符串 + 写文件都在主线程会卡住界面，挪到 IO 线程，回来再弹分享
        activity.lifecycleScope.launch {
            val file = try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { build(activity) }
            } catch (e: Exception) {
                cc.fornow.music.ui.Dialogs.toast(activity, "导出失败：${e.message ?: "无法写入缓存目录"}")
                return@launch
            }
            try {
                val uri = FileProvider.getUriForFile(
                    activity, "${activity.packageName}.fileprovider", file
                )
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "audio/x-mpegurl"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_SUBJECT, "小羽音乐播放列表")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                activity.startActivity(Intent.createChooser(send, "导出播放列表（m3u8）"))
            } catch (e: Exception) {
                cc.fornow.music.ui.Dialogs.toast(
                    activity, "没有可用来接收的应用，文件已生成在缓存里：${file.name}"
                )
            }
        }
    }

    data class ImportResult(
        val playlist: String?,
        val total: Int,
        val matched: Int,
        val msg: String
    )

    /**
     * 导入 m3u/m3u8（别家播放器导出的也能吃）。
     *
     * 只按路径匹配，不搬文件：先试完整路径，再试"父目录/文件名"结尾，最后按文件名唯一命中；
     * 同名多首时用 #EXTINF 里的"歌手 - 歌名"挑一首。命中不到的只计数，不新建空壳歌单。
     */
    fun importBytes(bytes: ByteArray, srcName: String): ImportResult =
        importText(decodeText(bytes), srcName)

    /** m3u 没有编码声明：Windows 上的播放器导出的大多是 GBK/GB18030，先按严格 UTF-8 试 */
    private fun decodeText(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        val strict = StrictUtf8.decodeOrNull(bytes, Charsets.UTF_8)
        if (strict != null) return strict
        return runCatching { String(bytes, java.nio.charset.Charset.forName("GB18030")) }
            .getOrElse { String(bytes, Charsets.UTF_8) }
    }

    fun importText(text: String, srcName: String): ImportResult {
        val entries = ArrayList<Pair<String, String?>>()
        var info: String? = null
        for (raw in text.lineSequence()) {
            var line = raw.trim()
            if (line.startsWith("\uFEFF")) line = line.substring(1).trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXTINF", ignoreCase = true)) {
                info = line.substringAfter(',', "").trim().ifBlank { null }
                continue
            }
            if (line.startsWith("#")) continue
            val p = decodePath(line)
            if (p.isNotBlank()) entries.add(p to info)
            info = null
        }
        if (entries.isEmpty()) return ImportResult(null, 0, 0, "这个文件里没有歌曲路径，可能不是 m3u")

        val all = Library.allTracks
        val byPath = HashMap<String, Track>(all.size * 2)
        val byTail = HashMap<String, Track>(all.size * 2)
        val byName = HashMap<String, MutableList<Track>>()
        for (t in all) {
            val n = normalize(t.path)
            byPath[n] = t
            byTail[tail2(n)] = t
            val fn = n.substringAfterLast('/')
            if (fn.isNotBlank()) byName.getOrPut(fn) { ArrayList() }.add(t)
        }

        val hit = LinkedHashSet<String>()
        // 同一路径出现多次时不重复匹配，命中与否按"路径"记一次：
        // 以前 miss 是「去重路径数 - 命中首数」，两条不同的路径命中同一首歌时
        // （比如一条完整路径、一条只说文件名的）会误报"1 首没找到"
        val resolved = HashMap<String, Boolean>()
        for ((rawPath, extinf) in entries) {
            val n = normalize(rawPath)
            if (resolved.containsKey(n)) continue
            var t = byPath[n] ?: byTail[tail2(n)]
            if (t == null) {
                val cands = byName[n.substringAfterLast('/').ifBlank { n }]
                if (cands != null) {
                    t = if (cands.size == 1) cands[0] else pickByInfo(cands, extinf)
                }
            }
            resolved[n] = t != null
            if (t != null) hit.add(t.path)
        }
        if (hit.isEmpty()) {
            return ImportResult(null, entries.size, 0, "这 ${entries.size} 首都没在你曲库里找到，路径或文件名对不上")
        }

        val name = playlistNameFor(srcName)
        Collect.createPlaylist(name)
        hit.forEach { Collect.addTo(name, it) }
        Collect.flushNow()
        // 同一个文件里的重复行不该算成"没找到"，按去重后的路径数报
        val uniqueCount = resolved.size
        val miss = resolved.count { !it.value }
        val tail = if (miss > 0) "，$miss 首没在曲库找到" else ""
        return ImportResult(name, uniqueCount, hit.size, "已导入 ${hit.size} 首到歌单「$name」$tail")
    }

    /**
     * file:// 前缀、%20 转义、Windows 反斜杠都统一成 / 分隔的小写路径。
     * 小写必须指定 Locale.ROOT：土耳其语区域里 "I".lowercase() 是 "ı"，
     * 带大写 I 的文件名会永远匹配不上（原来的默认 locale 就踩这个）。
     */
    private fun normalize(raw: String): String = raw.lowercase(java.util.Locale.ROOT)

    private fun decodePath(raw: String): String {
        var p = raw.trim()
        if (p.startsWith("file://", ignoreCase = true)) p = p.substring(7)
        // URLDecoder 是给 form-urlencoded 用的：它会把 '+' 解成空格，普通文件路径里
        // "Track+1.mp3" 这种名字直接被改成 "Track 1.mp3"，导入时必然匹配不到。
        // 只有真的带 %XX 转义的路径才需要解码，且解码前先把 '+' 保护起来
        if (p.contains('%')) {
            p = runCatching {
                java.net.URLDecoder.decode(p.replace("+", "%2B"), "UTF-8")
            }.getOrDefault(p)
        }
        return p.replace('\\', '/').trim()
    }

    /** 末两段"父目录/文件名"，用来忽略不同的挂载前缀（/storage/emulated/0 与 D:\Music 这类） */
    private fun tail2(n: String): String {
        val parts = n.split('/')
        return when {
            parts.size >= 2 -> parts[parts.size - 2] + "/" + parts[parts.size - 1]
            else -> n
        }
    }

    /** 同名的多首里按 #EXTINF 的"歌手 - 歌名"挑 */
    private fun pickByInfo(cands: List<Track>, extinf: String?): Track? {
        if (extinf.isNullOrBlank()) return cands.firstOrNull()
        val info = extinf.lowercase()
        return cands.firstOrNull {
            (it.displayTitle.isNotBlank() && info.contains(it.displayTitle.lowercase())) ||
                (it.displayArtist.isNotBlank() && info.contains(it.displayArtist.lowercase()))
        }
    }

    /** 歌单名取源文件名，重名就加 (2)(3)…，别把已有歌单覆盖掉 */
    private fun playlistNameFor(srcName: String): String {
        var base = srcName.trim()
        base = base.substringBeforeLast('.', base).ifBlank { "导入的播放列表" }
        if (base.length > 40) base = base.take(40)
        if (Collect.playlistSize(base) == 0 && base !in Collect.playlistNames()) return base
        var i = 2
        while ("$base ($i)" in Collect.playlistNames()) i++
        return "$base ($i)"
    }

    /** 导出用的时间戳：年月日-时分，和备份文件保持一致的习惯 */
    private fun stamp(): String {
        val c = java.util.Calendar.getInstance()
        fun p(v: Int) = if (v < 10) "0$v" else "$v"
        return "${c.get(java.util.Calendar.YEAR)}${p(c.get(java.util.Calendar.MONTH) + 1)}" +
            "${p(c.get(java.util.Calendar.DAY_OF_MONTH))}-" +
            "${p(c.get(java.util.Calendar.HOUR_OF_DAY))}${p(c.get(java.util.Calendar.MINUTE))}"
    }

    /** 严格解码：碰到非法字节返回 null，用来区分"真 UTF-8"和"其实是 GBK" */
    private object StrictUtf8 {
        fun decodeOrNull(bytes: ByteArray, cs: java.nio.charset.Charset): String? = runCatching {
            cs.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bytes))
                .toString()
        }.getOrNull()
    }
}
