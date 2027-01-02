package cc.fornow.music.data

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import cc.fornow.music.util.md5
import java.io.File
import java.util.Collections
import java.util.concurrent.Executors

/**
 * .ape 曲目的播放缓存。
 *
 * 播放器本身解不了 ape，所以第一次点开时把它转成 m4a 存在应用私有目录，
 * 之后每次播放直接用这份缓存（uri 换成缓存文件，mediaId 仍是原路径，
 * 收藏/播放次数/歌词/进度全都照旧对应原来那一首）。
 */
object ApeCache {
    /** 已经确认缓存存在的曲目路径：避免每次建时间线都对几十个文件做 stat */
    private val done: MutableSet<String> = Collections.synchronizedSet(HashSet())
    /** 同一首正在转码时，后来的调用排在同一份任务后面，不重复解码 */
    private val running = HashMap<String, MutableList<(Boolean, String?) -> Unit>>()
    private val main = Handler(Looper.getMainLooper())
    /** 转码是 CPU 满负荷的活，串行跑：并行只会让所有歌一起变慢，还抢不到编码器 */
    private val pool = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ape-transcode").apply { isDaemon = true }
    }

    /** 当前转码进度 0~100；-1 表示没在转 */
    @Volatile
    var progress: Int = -1
        private set
    /** 正在转的是哪一首（缺失时为空） */
    @Volatile
    var progressPath: String? = null
        private set

    fun cacheFile(ctx: Context, path: String): File =
        File(File(ctx.filesDir, "ape"), md5(path) + ".m4a")

    fun has(ctx: Context, path: String): Boolean {
        val key = path
        if (done.contains(key)) return true
        val f = cacheFile(ctx, key)
        val ok = f.isFile && f.length() > 4096
        if (ok) done.add(key)
        return ok
    }

    fun needs(ctx: Context, track: Track): Boolean =
        ApeCodec.isApe(track.path) && !has(ctx, track.path)

    /** 有缓存就返回缓存文件的 uri，没有返回 null（调用方回落到原 uri） */
    fun uriFor(ctx: Context, track: Track): String? =
        if (ApeCodec.isApe(track.path) && has(ctx, track.path)) {
            Uri.fromFile(cacheFile(ctx, track.path)).toString()
        } else null

    /**
     * 确保这首有 m4a 缓存。[onDone] 在主线程回调：
     * 成功给 true，失败给 false + 一句能直接显示的原因。
     */
    fun ensure(ctx: Context, track: Track, onDone: (Boolean, String?) -> Unit) {
        val path = track.path
        val app = ctx.applicationContext
        if (has(app, path)) {
            main.post { onDone(true, null) }
            return
        }
        var owner = false
        synchronized(running) {
            val list = running[path]
            if (list != null) {
                list.add(onDone)
            } else {
                running[path] = mutableListOf(onDone)
                owner = true
            }
        }
        if (!owner) return
        pool.execute {
            val src = File(path)
            val dst = cacheFile(app, path)
            dst.parentFile?.mkdirs()
            val err: String? = if (!src.isFile) {
                "找不到文件：${src.name}"
            } else {
                progress = 0
                progressPath = path
                try {
                    ApeCodec.transcode(src, dst, 192_000) { p -> progress = p }
                } finally {
                    progress = -1
                    progressPath = null
                }
            }
            if (err == null) done.add(path) else runCatching { dst.delete() }
            deliver(path, err == null, err)
        }
    }

    private fun deliver(path: String, ok: Boolean, msg: String?) {
        val list = synchronized(running) { running.remove(path) } ?: return
        main.post { list.forEach { it(ok, msg) } }
    }
}
