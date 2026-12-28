package cc.fornow.music.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import cc.fornow.music.data.Track
import java.io.File
import kotlinx.coroutines.launch

/**
 * 从封面取主色做皮肤色。
 * 不引 Palette 依赖：封面缩到 32×32 后按 RGB 高 4 位分桶统计，取最多的那桶再平均，
 * 顺带把太黑/太白的颜色往中间拉一档，保证在纯黑背景上仍然看得清。
 */
object Skin {

    /** 默认强调色，和主题里的 accent 一致 */
    const val DEFAULT = 0xFFB6A2FF.toInt()

    /** LRU，最多留 256 个。以前是"超过 2000 就整表 clear"，大库补全后会反复清空，
     *  刚算过的歌又要重新解码一遍，通知/播放页来回闪 */
    private val cache = object : LinkedHashMap<String, Int>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?): Boolean =
            size > 256
    }
    /** 已经在后台算过的键，避免每次重建通知都重复排队 */
    private val pending = java.util.Collections.synchronizedSet(HashSet<String>())

    fun accentFor(ctx: Context, track: Track?): Int {
        if (track == null) return DEFAULT
        val key = keyOf(track)
        synchronized(cache) { cache[key] }?.let { return it }
        // 提取内嵌封面已在 compute 里排好了（accentFor / prefetch 都走 compute）
        val color = compute(ctx, track)
        // 只有真的算出来的颜色才进缓存：compute 返回 null 是「封面还没抽出来」，
        // 而 keyOf 只含 path|coverPath|albumId —— 本地歌抽出内嵌封面后这几项都不变，
        // 一旦把「暂时没有封面」的默认色缓存进去，这首歌以后永远是默认紫，直到进程重启
        if (color != null) synchronized(cache) { cache[key] = color }
        return color ?: DEFAULT
    }

    /** 这首歌的封面刚被抽出来：把按旧 key 记下的结果作废，下次重新算 */
    fun invalidate(track: Track?) {
        if (track == null) return
        val key = keyOf(track)
        synchronized(cache) { cache.remove(key) }
    }

    /** 只查缓存，绝不做解码：通知栏重建时在主线程调它，不能读文件 */
    fun peek(track: Track?): Int? {
        if (track == null) return null
        return synchronized(cache) { cache[keyOf(track)] }
    }

    /** 后台算一次主色并放进缓存（算完不回调，界面下次刷新自然拿到） */
    fun prefetch(ctx: Context, track: Track?) {
        if (track == null) return
        val key = keyOf(track)
        synchronized(cache) { if (cache.containsKey(key)) return }
        if (!pending.add(key)) return
        cc.fornow.music.App.scope.launch {
            try {
                // 同上：null 表示封面还没抽出来，别把默认色缓存成这首歌的主色
                val c = compute(ctx, track)
                if (c != null) synchronized(cache) { cache[key] = c }
            } finally {
                pending.remove(key)
            }
        }
    }

    private fun keyOf(t: Track): String = t.path + "|" + t.meta?.coverPath.orEmpty() + "|" + t.albumId

    /** 算出主色；返回 null 表示「这张封面暂时还拿不到」，调用方不要缓存这个结果 */
    private fun compute(ctx: Context, track: Track): Int? {
        val bmp = loadBitmap(ctx, track) ?: run {
            // 走到这里是"真的没有封面可算"（Android 10+ 的本地歌还没抽出内嵌封面）：
            // 排一次提取，抽出来以后把这首歌的旧结论作废，下次重建通知/换歌就算出主色
            if (track.meta?.coverPath.isNullOrBlank()) {
                Covers.ensureAsync(ctx, track) { invalidate(track) }
            }
            return null
        }
        return try {
            // 图有了但算不出主色（纯黑/纯白封面）是真结论，给默认色并由调用方缓存
            dominant(bmp) ?: DEFAULT
        } catch (e: Exception) {
            DEFAULT
        } finally {
            bmp.recycle()
        }
    }

    private fun loadBitmap(ctx: Context, track: Track): Bitmap? {
        return try {
            when (val src = Covers.source(track)) {
                is File -> {
                    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(src.absolutePath, opts)
                    if (opts.outWidth <= 0) return null
                    var scale = 1
                    while (opts.outWidth / scale > 96) scale *= 2
                    BitmapFactory.decodeFile(
                        src.absolutePath,
                        BitmapFactory.Options().apply { inSampleSize = scale }
                    )
                }
                // content:// 的曲子（媒体库里的文件）封面可能三四千像素，以前固定按 4 倍降采样，
                // 4000px 的图降完还有 1000px（约 4MB 位图），只是算个主色完全没必要。
                // 这里先只读图头拿尺寸，再按目标 96px 选 2 的幂次，开两次流是 content URI 的常态代价
                is Uri -> {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    ctx.contentResolver.openInputStream(src)?.use {
                        BitmapFactory.decodeStream(it, null, bounds)
                    }
                    if (bounds.outWidth <= 0) return null
                    var uriScale = 1
                    while (bounds.outWidth / uriScale > 96) uriScale *= 2
                    ctx.contentResolver.openInputStream(src)?.use { input ->
                        BitmapFactory.decodeStream(
                            input, null,
                            BitmapFactory.Options().apply { inSampleSize = uriScale }
                        )
                    }
                }
                else -> null
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun dominant(bmp: Bitmap): Int? {
        val small = if (bmp.width > 48 || bmp.height > 48) {
            Bitmap.createScaledBitmap(bmp, 48, 48, true)
        } else bmp
        val w = small.width
        val h = small.height
        val pixels = IntArray(w * h)
        small.getPixels(pixels, 0, w, 0, 0, w, h)
        if (small !== bmp) small.recycle()

        // 桶只有 16×16×16=4096 个，用定长数组代替 HashMap：
        // 以前每个像素要做 4 次 HashMap 查找、8 次 Int/Long 装箱，
        // 48×48 一张图就是九千多次装箱；补全几百首时这些垃圾全是给 GC 添活
        val count = IntArray(4096)
        val sumR = LongArray(4096)
        val sumG = LongArray(4096)
        val sumB = LongArray(4096)
        var best = -1
        var bestCount = 0
        for (p in pixels) {
            val a = (p ushr 24) and 0xFF
            if (a < 128) continue
            val r = (p ushr 16) and 0xFF
            val g = (p ushr 8) and 0xFF
            val b = p and 0xFF
            val lum = (r * 299 + g * 587 + b * 114) / 1000
            // 太黑或太白的像素对"主色"没意义，跳过
            if (lum < 24 || lum > 236) continue
            val key = ((r shr 4) shl 8) or ((g shr 4) shl 4) or (b shr 4)
            val c = count[key] + 1
            count[key] = c
            sumR[key] += r.toLong()
            sumG[key] += g.toLong()
            sumB[key] += b.toLong()
            if (c > bestCount) {
                bestCount = c
                best = key
            }
        }
        if (best < 0) return null
        val n = bestCount.coerceAtLeast(1)
        val r = (sumR[best] / n).toInt()
        val g = (sumG[best] / n).toInt()
        val b = (sumB[best] / n).toInt()
        return readable(Color.rgb(r, g, b))
    }

    /** 保证在深色背景上有足够亮度：整体提亮到至少 ~62% 明度 */
    private fun readable(color: Int): Int {
        val hsv = FloatArray(3)
        Color.colorToHSV(color, hsv)
        if (hsv[2] < 0.62f) hsv[2] = 0.72f
        if (hsv[1] < 0.18f) hsv[1] = 0.28f      // 灰白封面也给一点色彩倾向
        if (hsv[1] > 0.92f) hsv[1] = 0.82f
        return Color.HSVToColor(hsv)
    }
}
