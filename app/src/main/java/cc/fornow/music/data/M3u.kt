package cc.fornow.music.data

import android.content.Context
import android.content.Intent
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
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
            sb.append("# 播放列表：").append(name).append("（").append(tracks.size).append(" 首）\n")
            tracks.forEach { t ->
                val sec = (t.duration / 1000).toInt().coerceAtLeast(-1)
                sb.append("#EXTINF:").append(sec).append(',')
                    .append(t.displayArtist).append(" - ").append(t.displayTitle).append('\n')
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
        val file = build(activity)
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
    }
}
