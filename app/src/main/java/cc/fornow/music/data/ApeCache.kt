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
    /** 转码失败过的文件：path|大小@时间 → 原因。文件没变就不再白解一遍 */
    private val failed = Collections.synchronizedMap(HashMap<String, String>())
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

    /** 转码先写这个临时文件，编完了再改名。半截文件一旦被当成成品，放出来的就是断在中间的歌 */
    private fun tempFile(ctx: Context, path: String): File =
        File(File(ctx.filesDir, "ape"), md5(path) + ".part")

    fun has(ctx: Context, path: String): Boolean {
        if (done.contains(path)) return true
        val f = cacheFile(ctx, path)
        // 4KB 以下几乎只可能是 m4a 头，没有音频帧
        val ok = f.isFile && f.length() > 4096
        if (ok) done.add(path) else done.remove(path)
        return ok
    }

    fun needs(ctx: Context, track: Track): Boolean =
        ApeCodec.isApe(track.path) && !has(ctx, track.path)

    /** 有缓存就返回缓存文件的 uri，没有返回 null（调用方回落到原 uri） */
    fun uriFor(ctx: Context, track: Track): String? =
        if (ApeCodec.isApe(track.path) && has(ctx, track.path)) {
            Uri.fromFile(cacheFile(ctx, track.path)).toString()
        } else null

    /** 缓存占了多少空间（成品 + 没转完的临时文件都算） */
    fun totalBytes(ctx: Context): Long {
        val files = File(ctx.filesDir, "ape").listFiles() ?: return 0L
        var n = 0L
        for (f in files) if (f.isFile) n += f.length()
        return n
    }

    /**
     * 清空缓存：空间不够时可以把转码结果全删，下次播到再重新转。
     * 正在转码时不允许清：临时文件被删掉后这次转码会以"写不进去"失败，白等几十秒
     */
    fun clear(ctx: Context): Boolean {
        if (progressPath != null) return false
        File(ctx.filesDir, "ape").listFiles()?.forEach { runCatching { it.delete() } }
        synchronized(done) { done.clear() }
        synchronized(failed) { failed.clear() }
        return true
    }

    /**
     * 确保这首有 m4a 缓存。[onDone] 在主线程回调：
     * 成功给 true，失败给 false + 一句能直接显示的原因。
     * [force] = true 时忽略"上次失败"的记忆重新试一次（用户自己点了重试）。
     */
    fun ensure(ctx: Context, track: Track, force: Boolean = false, onDone: (Boolean, String?) -> Unit) {
        val path = track.path
        val app = ctx.applicationContext
        if (has(app, path)) {
            main.post { onDone(true, null) }
            return
        }
        // 同一个坏文件反复点，每次都白解十几秒 CPU。文件没变就直接用上次的结论
        val key = "$path|" + fileStamp(File(path))
        if (!force) {
            // 命中记忆只挡这一次：连续误点不会反复白解，但用户再点第二下就是明确要重试，
            // 这时候把结论丢掉重新来（否则文件复制坏了、空间腾出来了也永远试不了）
            val why = synchronized(failed) { failed.remove(key) }
            if (why != null) {
                main.post { onDone(false, "$why（再点一次会重试）") }
                return
            }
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
            val tmp = tempFile(app, path)
            val real = cacheFile(app, path)
            tmp.parentFile?.mkdirs()
            val err: String? = if (!src.isFile) {
                "找不到文件：${src.name}"
            } else {
                progress = 0
                progressPath = path
                try {
                    runCatching { tmp.delete() }
                    val r = ApeCodec.transcode(src, tmp, 192_000) { p -> progress = p }
                    if (r != null) {
                        r
                    } else if (runCatching {
                            if (real.exists()) real.delete()
                            tmp.renameTo(real)
                        }.getOrDefault(false)) {
                        // 编码成功才改名：has() 看到的要么是完整文件，要么什么都没有
                        null
                    } else {
                        "缓存文件写不进去（空间不足？）"
                    }
                } finally {
                    progress = -1
                    progressPath = null
                }
            }
            if (err == null) {
                done.add(path)
                synchronized(failed) { failed.keys.filter { it.startsWith("$path|") }.forEach { failed.remove(it) } }
            } else {
                runCatching { tmp.delete() }
                synchronized(failed) { failed[key] = err }
            }
            deliver(path, err == null, err)
        }
    }

    private fun fileStamp(f: File): String =
        runCatching { "${f.length()}@${f.lastModified()}" }.getOrDefault("0@0")

    private fun deliver(path: String, ok: Boolean, msg: String?) {
        val list = synchronized(running) { running.remove(path) } ?: return
        main.post { list.forEach { it(ok, msg) } }
    }
}
