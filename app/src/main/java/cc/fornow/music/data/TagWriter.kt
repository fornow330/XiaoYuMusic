package cc.fornow.music.data

import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.coroutines.resume

/**
 * 把补全结果写回音频文件自身（ID3v2.3）。
 *
 * 只做 MP3：FLAC 用 Vorbis Comment、M4A 用 MP4 box、OGG 用 Vorbis，写入格式各不相同，
 * 为了不把文件写坏，宁可明确不支持，也不做"半对"的写入。
 * 原文件先整体读入内存 → 剥掉旧 ID3v2 → 拼新标签 → 一次性覆盖写回。
 */
object TagWriter {

    /** 结果提示语，直接给 toast 用 */
    const val MSG_NOT_MP3 = "写回文件标签目前只支持 MP3（其它格式标签结构不同，怕写坏就不碰）"

    fun isSupported(track: Track): Boolean = track.ext == "mp3"

    suspend fun write(ctx: Context, track: Track): String = withContext(Dispatchers.IO) {
        if (!isSupported(track)) return@withContext MSG_NOT_MP3
        val uri = Uri.parse(track.uri)
        val resolver = ctx.contentResolver
        // 原文件内容读进来后留着：截断式覆写一旦中途失败，只有它能把文件救回来
        var originalForRollback: ByteArray? = null
        try {
            // 整首读进内存再拼新标签，超大文件（长音频/未压缩的高码率）会把内存打爆直接闪退，
            // 先看一眼大小，超过 80MB 直接说明不支持，别让用户点了之后应用没了
            val sizeHint = runCatching {
                resolver.openAssetFileDescriptor(uri, "r")?.use { it.length }
            }.getOrNull() ?: -1L
            if (sizeHint > 80L * 1024 * 1024) {
                return@withContext "文件超过 80MB，为免写坏内存不足，这个文件不支持写回标签"
            }
            val original = resolver.openInputStream(uri)?.use { it.readBytes() }
                ?: return@withContext "读不到文件，可能已被移动或删除"
            if (original.isEmpty()) return@withContext "文件是空的，已跳过"
            originalForRollback = original
            val cover = track.meta?.coverPath?.let { File(it) }?.takeIf { it.isFile }?.readBytes()
            // 旧标签要拆成「音频正文」+「原来的其它帧」：只留正文的话，
            // 作曲/编曲/专辑艺术家/BPM/内嵌歌词这些用户文件里本来就有的信息会被一并抹掉
            val old = splitOldTag(original)
                // 标签头声明的长度比文件还长：这文件本身已经被截断或标签写坏过。
                // 以前会把整个文件（连坏标签）当音频正文接在新标签后面，老播放器读到的
                // 还是旧歌名，看起来像"写入没生效"，而且文件越写越大。这种文件宁可不碰
                ?: return@withContext "这个文件的 ID3 标签长度越界（文件可能被截断过），为免写坏已跳过"
            val tag = buildTag(track, cover, old.frames)
            val payload = old.payload
            val out = ByteArrayOutputStream(tag.size + payload.size)
            out.write(tag)
            out.write(payload)
            val bytes = out.toByteArray()
            // "wt" = 截断后写；不截断会留下旧文件尾巴，播放会错乱
            resolver.openOutputStream(uri, "wt")?.use { os ->
                os.write(bytes)
                os.flush()
            } ?: return@withContext "没有写入权限，请重试并在系统弹窗里点「允许」"
            // 通知 MediaStore 重读这个文件：写的是文件标签，MediaStore 里缓存的
            // title/artist 还是扫描时的旧值，不通知的话写完标签列表里一点变化都没有，
            // 用户会以为"写入没生效"。等扫描回调（最多 3 秒）再返回，好让调用方
            // 紧接着的 refreshOne 能读到新值
            withTimeoutOrNull(3_000) { rescan(ctx, track.path) }
            "已写入文件标签：${track.displayTitle}"
        } catch (e: SecurityException) {
            "没有写入权限：Android 11 以上需要在弹窗里允许修改这个文件"
        } catch (e: Exception) {
            // 覆盖写是"截断后写"：中途失败会把原文件写坏甚至变空。
            // 刚才那首的原始字节还在内存里，先尝试原样写回去，救得回来就别让用户丢歌
            val rolledBack = originalForRollback?.let { orig ->
                runCatching {
                    resolver.openOutputStream(uri, "wt")?.use { os ->
                        os.write(orig)
                        os.flush()
                    } != null
                }.getOrDefault(false)
            } ?: false
            val why = e.message ?: e.javaClass.simpleName
            if (rolledBack) {
                "写入失败：$why（已把原文件写回，这首歌没有损坏）"
            } else {
                // 回写也失败，只能说清楚可能没写完，让用户重新扫描确认
                "写入失败：$why（写入可能未完成，建议重新扫描曲库确认这首）"
            }
        }
    }

    /**
     * 让系统重新索引这个文件。MediaScannerConnection.scanFile 的回调不保证一定来，
     * 所以外面套了超时；没回调也照样往下走，不能让一次写标签卡住整个界面。
     */
    private suspend fun rescan(ctx: Context, path: String) = suspendCancellableCoroutine<Unit> { cont ->
        runCatching {
            MediaScannerConnection.scanFile(ctx, arrayOf(path), null) { _, _ ->
                if (cont.isActive) cont.resume(Unit)
            }
        }.onFailure {
            if (cont.isActive) cont.resume(Unit)
        }
    }

    // ---------------- ID3v2.3 拼装 ----------------

    /** 按文件头判断真实图片类型：写死 image/jpeg 会让 PNG 封面在播放器里显示不出来 */
    private fun mimeOf(b: ByteArray): String = when {
        b.size > 8 && b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() &&
            b[2] == 'N'.code.toByte() && b[3] == 'G'.code.toByte() -> "image/png"
        b.size > 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() -> "image/jpeg"
        b.size > 12 && b[0] == 'R'.code.toByte() && b[1] == 'I'.code.toByte() &&
            b[8] == 'W'.code.toByte() && b[9] == 'E'.code.toByte() -> "image/webp"
        // 补全时的封面校验是放行 GIF/BMP 的，这两类以前在这里落进 else 被写成 image/jpeg，
        // 标签里的 MIME 和实际字节不符，很多播放器会当成坏封面不显示
        b.size > 6 && b[0] == 'G'.code.toByte() && b[1] == 'I'.code.toByte() &&
            b[2] == 'F'.code.toByte() -> "image/gif"
        b.size > 2 && b[0] == 'B'.code.toByte() && b[1] == 'M'.code.toByte() -> "image/bmp"
        else -> "image/jpeg"
    }

    private fun buildTag(
        track: Track,
        cover: ByteArray?,
        oldFrames: List<Pair<String, ByteArray>>
    ): ByteArray {
        val frames = ByteArrayOutputStream()
        // 只在真的有值时才算"我改过这一帧"：没值就不写，旧帧原样保留
        val written = HashSet<String>()
        fun text(id: String, value: String?) {
            if (value.isNullOrBlank()) return
            frames.write(frame(id, encodeText(value)))
            written.add(id)
        }
        // 歌名不能用 displayTitle 兜底：那是"meta 没有就退到文件名"，
        // 一旦写进文件，文件名（常常是「02 - 某某 (320k)」）就成了永久的歌名。
        // 这里没有真歌名就不写 TIT2，旧标签里原来的歌名因此得以保留。
        // 只写补全/手动填过的歌名：track.title 来自 MediaStore，没打标签的文件里它
        // 就是文件名去掉扩展名（"02 - 某某 (320k)"），兜底进去等于把文件名永久刻成歌名
        text(
            "TIT2",
            track.meta?.title?.takeIf { !cc.fornow.music.util.isUnknown(it) }
        )
        text("TPE1", track.meta?.artist?.takeIf { !cc.fornow.music.util.isUnknown(it) } ?: track.artist.takeIf { !cc.fornow.music.util.isUnknown(it) })
        text("TALB", track.meta?.album?.takeIf { !cc.fornow.music.util.isUnknown(it) } ?: track.album.takeIf { !cc.fornow.music.util.isUnknown(it) })
        val year = track.displayYear
        if (year > 0) text("TYER", year.toString())
        text("TCON", track.meta?.genre)
        if (cover != null && cover.isNotEmpty()) {
            val apic = ByteArrayOutputStream()
            apic.write(0x00)                       // 文本编码：ISO-8859-1
            apic.write(mimeOf(cover).toByteArray(Charsets.ISO_8859_1))
            apic.write(0x00)                       // mime 结束
            apic.write(0x03)                       // 图片类型：封面（正面）
            apic.write(0x00)                       // 描述为空
            apic.write(cover)
            frames.write(frame("APIC", apic.toByteArray()))
            written.add("APIC")
        }
        // 把我们没改的旧帧接在后面（旧封面在新封面缺失时也留着）
        for ((id, data) in oldFrames) {
            if (id in written) continue
            frames.write(frame(id, data))
        }
        val body = frames.toByteArray()
        val header = ByteArrayOutputStream()
        header.write("ID3".toByteArray(Charsets.ISO_8859_1))
        header.write(0x03)                         // 版本 2.3
        header.write(0x00)                         // 修订号
        header.write(0x00)                         // 无 flag
        // v2.3 的头长度是普通 32 位大端整数；syncsafe 是 v2.4 才有的写法，
        // 写成 syncsafe 会让声明长度远大于实际（200 字节变成 328），播放器顺着错位读到音频数据，整首就废了
        header.write(intToBytes(body.size))
        return header.toByteArray() + body
    }

    /** UTF-16 带 BOM：中文、日文、韩文都不会乱码 */
    private fun encodeText(s: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(0x01)
        out.write(0xFF)
        out.write(0xFE)
        out.write(s.toByteArray(Charsets.UTF_16LE))
        return out.toByteArray()
    }

    private fun frame(id: String, data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(id.toByteArray(Charsets.ISO_8859_1))
        out.write(intToBytes(data.size))
        out.write(0x00)                            // flag 高字节
        out.write(0x00)                            // flag 低字节
        out.write(data)
        return out.toByteArray()
    }

    private fun intToBytes(v: Int): ByteArray = byteArrayOf(
        ((v ushr 24) and 0xFF).toByte(),
        ((v ushr 16) and 0xFF).toByte(),
        ((v ushr 8) and 0xFF).toByte(),
        (v and 0xFF).toByte()
    )

    private class OldTag(
        val payload: ByteArray,
        /** 原标签里的帧：id -> 帧体（不含 10 字节帧头），我们没改写的帧要带回去 */
        val frames: List<Pair<String, ByteArray>>
    )

    /** 剥掉开头已有的 ID3v2（含 2.4 的 footer）并解出原有帧，否则会叠成两层标签 */
    /** @return null 表示标签结构不可信（长度越界），调用方应放弃写入 */
    private fun splitOldTag(b: ByteArray): OldTag? {
        if (b.size < 10) return OldTag(b, emptyList())
        if (b[0] != 'I'.code.toByte() || b[1] != 'D'.code.toByte() || b[2] != '3'.code.toByte()) {
            return OldTag(stripId3v1(b), emptyList())
        }
        val major = b[3].toInt() and 0xFF
        val flags = b[5].toInt() and 0xFF
        // 按标签版本解长度：2/3 是普通大端整数，4 是 syncsafe。
        // 一律按 syncsafe 解会把 v2.3 的长度算小，旧标签尾巴留在音频前面，播放就会花
        val plain = ((b[6].toInt() and 0xFF) shl 24) or ((b[7].toInt() and 0xFF) shl 16) or
            ((b[8].toInt() and 0xFF) shl 8) or (b[9].toInt() and 0xFF)
        val sync = ((b[6].toInt() and 0x7F) shl 21) or
            ((b[7].toInt() and 0x7F) shl 14) or
            ((b[8].toInt() and 0x7F) shl 7) or
            (b[9].toInt() and 0x7F)
        // v2.2 和 v2.3 都写过"长度 4 字节"，但 v2.2 是 28 位 syncsafe（每字节最高位为 0），
        // 只有 v2.3 是普通 32 位。按 v2.3 解 v2.2 会把长度算成大几十倍，旧标签尾巴留在
        // 音频数据前面，播放或识别就乱了
        val size = if (major == 2 || major >= 4) sync else plain
        // 带扩展头的标签，帧区起点不是 10：按 10 去解会把扩展头字节当成帧 ID，
        // 第一个"帧"就判非法直接 break，旧标签里的封面/歌词/作曲全部丢掉，
        // 写回后看起来就像"写标签把歌搞坏了"
        val bodyFrom = extHeaderEnd(b, major, flags, 10 + size)
        var end = 10 + size
        if (flags and 0x10 != 0) end += 10          // footer present
        // 只有标签、没有音频数据（end 正好到文件尾）时，把整个文件当 payload 会让新标签
        // 后面再接一份旧标签，老播放器读到的是旧歌名，看起来像"写入没生效"
        if (end == b.size) return OldTag(ByteArray(0), parseFrames(b, bodyFrom, end, major))
        if (end <= 0) return OldTag(b, emptyList())
        // 声明长度超过文件长度 = 文件被截断/标签损坏，交给调用方放弃写入
        if (end > b.size) return null
        val frames = runCatching { parseFrames(b, bodyFrom, end, major) }.getOrDefault(emptyList())
        return OldTag(stripId3v1(b.copyOfRange(end, b.size)), frames)
    }

    /**
     * 算帧区起点。flags 的 0x40 位表示带扩展头：
     * v2.3 的扩展头长度 = 4 字节 size 里声明的值 + 那 4 字节本身；
     * v2.4 的扩展头长度 = 4 字节 syncsafe size（含自身）。
     * 任何一步越界或数值不合理都退回 10，宁可少跳过也不要读错位。
     */
    private fun extHeaderEnd(b: ByteArray, major: Int, flags: Int, tagEnd: Int): Int {
        if (flags and 0x40 == 0) return 10
        if (b.size < 14) return 10
        val plain = ((b[10].toInt() and 0xFF) shl 24) or ((b[11].toInt() and 0xFF) shl 16) or
            ((b[12].toInt() and 0xFF) shl 8) or (b[13].toInt() and 0xFF)
        val sync4 = ((b[10].toInt() and 0x7F) shl 21) or ((b[11].toInt() and 0x7F) shl 14) or
            ((b[12].toInt() and 0x7F) shl 7) or (b[13].toInt() and 0x7F)
        val from = if (major >= 4) 10 + sync4 else 10 + 4 + plain
        if (from <= 10 || from >= tagEnd || from > b.size) return 10
        return from
    }

    /**
     * 把旧标签里的帧读出来。v2.3 用普通 32 位帧长，v2.4 用 syncsafe；
     * v2.2 的帧 ID 只有 3 个字符、格式也对不上，整体不保留（太老的标签，留了反而写坏）。
     * 解析失败的帧直接丢弃，绝不让半个帧进新标签。
     */
    private fun parseFrames(b: ByteArray, from: Int, to: Int, major: Int): List<Pair<String, ByteArray>> {
        if (major < 3) return emptyList()
        val out = ArrayList<Pair<String, ByteArray>>()
        var p = from
        val limit = minOf(to, b.size)
        while (p + 10 <= limit) {
            // 帧 ID 必须是 4 个「大写字母或数字」，否则说明已经走到填充区。
            // 以前只认 A-Z，遇到 TSO2/TSOC/TSOP/WFED 这类带数字的合法帧就直接 break，
            // 排在它们后面的帧（APIC 封面、USLT 歌词、TCOM 作曲）全部被丢掉——
            // 写回标签后封面/歌词/作曲凭空消失，看着就像"写标签把歌搞坏了"
            var ok = true
            for (i in 0 until 4) {
                val c = b[p + i].toInt() and 0xFF
                if (c == 0 || c < 0x30 || (c > 0x39 && c < 0x41) || c > 0x5A) { ok = false; break }
            }
            if (!ok) break
            val id = String(b, p, 4, Charsets.ISO_8859_1)
            val plain = ((b[p + 4].toInt() and 0xFF) shl 24) or ((b[p + 5].toInt() and 0xFF) shl 16) or
                ((b[p + 6].toInt() and 0xFF) shl 8) or (b[p + 7].toInt() and 0xFF)
            val sync = ((b[p + 4].toInt() and 0x7F) shl 21) or
                ((b[p + 5].toInt() and 0x7F) shl 14) or
                ((b[p + 6].toInt() and 0x7F) shl 7) or (b[p + 7].toInt() and 0x7F)
            val fsize = if (major >= 4) sync else plain
            if (fsize <= 0 || p + 10 + fsize > limit) break
            // 带压缩/加密/分组/数据长度指示的帧，内容不是裸数据，原样搬进新标签会写坏，跳过
            val fflags = ((b[p + 8].toInt() and 0xFF) shl 8) or (b[p + 9].toInt() and 0xFF)
            if (fflags != 0) { p += 10 + fsize; continue }
            out.add(id to b.copyOfRange(p + 10, p + 10 + fsize))
            p += 10 + fsize
        }
        return out
    }

    /**
     * 剥掉文件尾的 ID3v1（128 字节、以 "TAG" 开头）。
     * 留着的话，车载机/老播放器可能优先读 v1 的旧歌名，看起来像"写入没生效"。
     */
    private fun stripId3v1(b: ByteArray): ByteArray {
        if (b.size <= 128 + 10) return b
        val off = b.size - 128
        if (b[off] != 'T'.code.toByte() || b[off + 1] != 'A'.code.toByte() ||
            b[off + 2] != 'G'.code.toByte()
        ) return b
        return b.copyOfRange(0, off)
    }
}
