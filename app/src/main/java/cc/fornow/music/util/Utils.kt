package cc.fornow.music.util

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import java.security.MessageDigest
import java.util.Locale

fun hasAudioPermission(ctx: Context): Boolean {
    val perm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
    else Manifest.permission.READ_EXTERNAL_STORAGE
    return ContextCompat.checkSelfPermission(ctx, perm) == PackageManager.PERMISSION_GRANTED
}

fun audioPermission(): String =
    if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO
    else Manifest.permission.READ_EXTERNAL_STORAGE

fun fmtTime(ms: Long): String {
    if (ms <= 0) return "00:00"
    val total = ms / 1000
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
    else String.format(Locale.US, "%02d:%02d", m, s)
}

fun fmtSize(bytes: Long): String = when {
    bytes >= 1024L * 1024 * 1024 -> String.format(Locale.US, "%.1f GB", bytes / 1024.0 / 1024 / 1024)
    bytes >= 1024L * 1024 -> String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024)
    else -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
}

private val HEX = "0123456789abcdef".toCharArray()

fun md5(s: String): String {
    return try {
        val digest = MessageDigest.getInstance("MD5")
        val bytes = digest.digest(s.toByteArray())
        // 必须 and 0xff：Byte 直接 %02x 会按符号扩展成 ffffff80 这种。
        // 用查表拼字符而不是 String.format：format 每次都要解析格式串、建 formatter，
        // 32 次调用在列表滚动时（封面路径按行算 md5）是实打实的开销
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xff
            out[i * 2] = HEX[v ushr 4]
            out[i * 2 + 1] = HEX[v and 0x0f]
        }
        String(out)
    } catch (e: Exception) {
        s.hashCode().toString()
    }
}

/**
 * 标签里的"占位值"：各家打标工具写的占位串不统一，以前只认 <unknown>/unknown/未知/未知艺术家，
 * 中文工具常见的「未知歌手」「未知作者」没被拦住，会当成真歌手显示、还会拿去联网搜。
 */
private val UNKNOWN_VALUES = setOf(
    "<unknown>", "unknown", "no artist", "unknown artist", "unknown album",
    "<unknown artist>", "<unknown album>", "未知", "未知歌手", "未知作者",
    "未知艺术家", "未知专辑", "未知演唱者"
)

fun isUnknown(s: String?): Boolean {
    if (s.isNullOrBlank()) return true
    return UNKNOWN_VALUES.contains(s.trim().lowercase(Locale.ROOT))
}

/**
 * 歌词偏移：逐曲校准（meta.lyrOffsetMs，非 0 才算校准过）优先，
 * 这首歌没校准过就用设置里的全局默认值。播放页、通知栏、桌面歌词三处
 * 以前各写一遍 `meta?.lyrOffsetMs ?: 0`，全局默认值加了也没人认。
 */
fun lyricOffsetOf(track: cc.fornow.music.data.Track?): Int {
    val per = track?.meta?.lyrOffsetMs ?: 0
    if (per != 0) return per
    return runCatching { cc.fornow.music.App.settings.lyricOffsetMs }.getOrDefault(0)
}

/** 每次调用都 new 一个 Regex 等于重新编译一遍模式串：提到顶层只编译一次 */
// 小数位要和 Lyrics.TAG_RE 一样放到 1–6 位：`[00:01.2345]` 这种四位小数以前在这里
// 匹配不上，时间标签会原样留在"纯文本歌词"里（Lyrics.parse 那边早改成 6 位了，
// 这份正则漏掉了，同一个 LRC 在有时间轴和纯文本两处表现不一致）
private val LRC_TAG = Regex("\\[\\d{1,2}:\\d{1,2}([.:]\\d{1,6})?]")
private val LRC_META_LINE = Regex("^\\[[a-zA-Z]+:.*]$")
private val BLANK_LINES = Regex("\\n{3,}")

/** 去掉 LRC 时间标签，只留纯文本 */
fun stripLrc(s: String?): String {
    if (s.isNullOrBlank()) return ""
    val noTime = s.replace(LRC_TAG, "")
    // 去掉 [ar:xxx] 这类元信息行
    return noTime.lines()
        .filter { !it.trim().matches(LRC_META_LINE) }
        .joinToString("\n")
        .replace(BLANK_LINES, "\n\n")
        .trim()
}
