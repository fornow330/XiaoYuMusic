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

fun md5(s: String): String {
    return try {
        val digest = MessageDigest.getInstance("MD5")
        val bytes = digest.digest(s.toByteArray())
        // 必须 and 0xff：Byte 直接 %02x 会按符号扩展成 ffffff80 这种
        bytes.joinToString("") { String.format(Locale.US, "%02x", it.toInt() and 0xff) }
    } catch (e: Exception) {
        s.hashCode().toString()
    }
}

fun isUnknown(s: String?): Boolean {
    if (s.isNullOrBlank()) return true
    val v = s.trim().lowercase(Locale.ROOT)
    return v == "<unknown>" || v == "unknown" || v == "未知" || v == "未知艺术家" || v == "未知专辑"
}

/** 去掉 LRC 时间标签，只留纯文本 */
fun stripLrc(s: String?): String {
    if (s.isNullOrBlank()) return ""
    val noTime = s.replace(Regex("\\[\\d{1,2}:\\d{1,2}([.:]\\d{1,3})?]"), "")
    // 去掉 [ar:xxx] 这类元信息行
    return noTime.lines()
        .filter { !it.trim().matches(Regex("^\\[[a-zA-Z]+:.*]$")) }
        .joinToString("\n")
        .replace(Regex("\n{3,}"), "\n\n")
        .trim()
}
