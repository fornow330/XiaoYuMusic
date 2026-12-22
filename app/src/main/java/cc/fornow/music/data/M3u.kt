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
        val f = File(dir, "小羽音乐-播放列表.m3u8")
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
                sb.append(t.path).append('\n')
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
}
