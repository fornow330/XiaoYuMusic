package cc.fornow.music.util

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Size
import android.widget.ImageView
import cc.fornow.music.R
import cc.fornow.music.data.Track
import coil.load
import java.io.File
import java.util.concurrent.Executors

object Covers {

    /**
     * Android 10 起 MediaProvider 把 albumart 子表删掉了，
     * `content://media/external/audio/albumart/<albumId>` 在 10+ 上必然拿不到图。
     * 也就是没联网补全过的本地歌，封面和皮肤主色一直是默认图——这正是"好多歌封面取不到"的根。
     * 现在 10+ 改用 ContentResolver.loadThumbnail 从音频文件本身抽内嵌封面，
     * 抽到的压成 jpg 放私有目录，Coil 按文件加载（还能吃到它自己的磁盘缓存）。
     */
    private const val BUSY = 1
    private const val FAIL = 2

    private var dir: File? = null
    private val lock = Any()

    /** 1=提取中，2=已试过没抽到（别反复读文件） */
    private val state = HashMap<String, Int>()
    /**
     * 每首歌「抽失败」的累计次数。
     * retryFailed() 以前每轮扫描都把所有 FAIL 清掉，于是几百首本来就没有内嵌封面的歌，
     * 每次「重新扫描」后列表一滚就全部重抽一遍 loadThumbnail（跨进程 + 解码 512px），
     * 单线程队列直接堵死，真正有封面的歌要排在几百次注定失败的任务后面。
     * 现在连试 [MAX_FAIL_RETRY] 次都没结果就认命，直到进程重启或文件被替换。
     */
    private val failCount = HashMap<String, Int>()
    private const val MAX_FAIL_RETRY = 2

    /**
     * 抽失败那一刻的源文件 mtime。
     * 「试满两次就认命」的前提是那个文件本来就没有内嵌封面；用户把同一路径的歌
     * 换成带封面的版本（重新下载/转码）后，state 里那条 FAIL 一直挂着，
     * 列表里这首歌永远没有本地封面，非得重启 App。记下 mtime，换了就再抽一次。
     */
    private val failStamp = HashMap<String, Long>()
    private val waiters = HashMap<String, MutableList<(File?) -> Unit>>()
    /** 同一首歌最多挂几个等封面的回调（见 addWaiter） */
    private const val MAX_WAITERS = 4
    /**
     * "上次什么时候真 stat 过源文件 mtime"。
     * ensureAsync 在 FAIL 分支每次都要 lastModified() 判断文件有没有被换过，
     * 而列表 onBind 每行都会走到这里；几百首本来就没有内嵌封面的歌在滑动时
     * 每帧几十次 stat。同一条目 [STAMP_TTL_MS] 内只真查一次。
     */
    private val stampChecked = HashMap<String, Long>()
    private const val STAMP_TTL_MS = 10_000L
    /**
     * 封面文件长度校验的短窗缓存。
     * cached()/source() 在列表每一行 onBind 里都会走一次 length()，而它是一次 stat 系统调用：
     * 快速滑动时一帧几十行就是几十次 stat。文件刚校验过 >512 字节的，
     * [LEN_TTL_MS] 内直接放行不再 stat；sweep 删文件后最多一个窗口内会拿到失效路径，
     * Coil 解码失败会走 error 占位图，下一次校验即自愈。
     */
    private val lenOk = HashMap<String, Long>()
    private const val LEN_TTL_MS = 10_000L

    private fun alive(f: File): Boolean {
        val now = System.currentTimeMillis()
        synchronized(lenOk) {
            val t = lenOk[f.path]
            if (t != null && now - t < LEN_TTL_MS) return true
        }
        val ok = f.length() > 512
        synchronized(lenOk) {
            if (ok) lenOk[f.path] = now else lenOk.remove(f.path)
            if (lenOk.size > 1024) lenOk.clear()
        }
        return ok
    }

    private val memCache = object : LinkedHashMap<String, File>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, File>?): Boolean =
            size > 200
    }
    private val exec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "cover-embed").apply { isDaemon = true }
    }

    fun init(ctx: Context) {
        dir = File(ctx.filesDir, "covers").apply { runCatching { mkdirs() } }
        // 抽出来的内嵌封面是按歌累积的，删歌后没人回收就会一直涨。
        // 启动时在后台按数量封顶（留最新的 1000 张），不必反查每首歌还在不在。
        // 单独开线程：以前挂在封面抽取的单线程队列上，几千个文件列目录+按时间排序
        // 会把首屏几百行的封面抽取全部排在它后面
        runCatching {
            Thread({ runCatching { sweep() } }, "cover-sweep").apply { isDaemon = true }.start()
        }
    }

    /**
     * 删掉某首歌联网下载的那张封面文件并清掉相关缓存。
     *
     * 「清除这首歌的补充信息」只把 meta 置空，封面 jpg 留在私有目录里没人再引用；
     * sweep() 只认 auto_ 前缀（本地内嵌抽出来的那批），md5_时间戳.jpg 这批永远回收不到，
     * 每清一次就永久多留一张。这里只删 covers 目录下确实存在的文件，路径不对直接忽略。
     */
    fun discard(path: String?) {
        val d = dir ?: return
        val p = path?.takeIf { it.isNotBlank() } ?: return
        val f = File(p)
        val base = runCatching { d.canonicalPath }.getOrNull()
        val real = runCatching { f.canonicalPath }.getOrNull()
        if (base == null || real == null || !real.startsWith(base + File.separator)) return
        val abs = f.absolutePath
        // iterator 必须在锁内创建：extract() 在抽取线程上会往 memCache put，
        // 锁外先建好 iterator 再进锁，遇到并发修改会直接抛 ConcurrentModificationException
        synchronized(memCache) {
            val it = memCache.values.iterator()
            while (it.hasNext()) if (it.next().absolutePath == abs) it.remove()
        }
        synchronized(lenOk) { lenOk.remove(abs) }
        runCatching { f.delete() }
    }

    private fun sweep() {
        val d = dir ?: return
        val files = d.listFiles { f -> f.name.startsWith("auto_") && f.name.endsWith(".jpg") } ?: return
        if (files.size <= 1200) return
        val waste = files.sortedBy { it.lastModified() }.take(files.size - 1000)
        val gone = waste.mapTo(HashSet()) { it.absolutePath }
        synchronized(memCache) {
            val it = memCache.entries.iterator()
            while (it.hasNext()) if (it.next().value.absolutePath in gone) it.remove()
        }
        gone.forEach { p -> runCatching { File(p).delete() } }
    }

    /**
     * path -> 文件名 的缓存。
     * cached() 在列表 onBind 里对每一行都会调一次（loadCover → source），
     * 以前每次都重算一遍 md5：一次 MD5 要 new MessageDigest + 32 次 String.format，
     * 快速滑动时每帧几十上百次，是"列表滑起来发涩"的一个真实来源。
     */
    private val nameCache = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean =
            size > 512
    }

    private fun autoPath(track: Track): File? {
        val d = dir ?: return null
        val name = synchronized(nameCache) {
            nameCache[track.path] ?: ("auto_" + md5(track.path) + ".jpg").also {
                nameCache[track.path] = it
            }
        }
        return File(d, name)
    }

    /** 只查内存和文件是否存在，绝不读标签：列表 onBind 会高频调它 */
    fun cached(track: Track): File? {
        synchronized(memCache) { memCache[track.path] }?.let { hit ->
            // 只判 exists() 是不够的：compress 失败或写盘被打断会留下 0 字节/半张图，
            // 这种文件一旦进了 memCache 就永远是"命中"，Coil 每次都解码失败，
            // 封面永久停在默认图上，除非清数据。这里按长度验一次并踢掉坏的。
            // 只判长度、不另外 exists()：文件不存在时 length() 就是 0，一个条件够了，
            // 列表 onBind 每一行都要走这里，少一次系统调用
            if (alive(hit)) return hit
            synchronized(memCache) { memCache.remove(track.path) }
        }
        val f = autoPath(track) ?: return null
        if (alive(f)) {
            synchronized(memCache) { memCache[track.path] = f }
            return f
        }
        return null
    }

    /**
     * 清掉"抽取失败"的标记，下次 onBind 会再试一次。
     *
     * 失败常常是临时的（音量未挂载、MediaStore 正忙、权限刚给），
     * 以前一次失败就永久停在默认封面上，只能清应用数据才恢复。
     */
    fun retryFailed() {
        synchronized(lock) {
            val it = state.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (e.value != FAIL || waiters.containsKey(e.key)) continue
                // 已经连着试够次数还是抽不到，就别再排进队列了（见 failCount 的注释）
                if ((failCount[e.key] ?: 0) >= MAX_FAIL_RETRY) continue
                it.remove()
                failStamp.remove(e.key)
                stampChecked.remove(e.key)
            }
        }
    }

    /**
     * 登记一个等封面的回调。
     * 列表 onBind 每行都会调 ensureAsync，同一首正在抽的歌会被反复登记
     * （滚出去再滚回来、搜一下再搜回来），旧闭包全堆在 list 里，抽完一次要挨个 invoke。
     * 只留最近 [MAX_WAITERS] 个：更早的那些 ImageView 早已被复用，回调里按 tag 判也只会丢弃。
     */
    private fun addWaiter(key: String, onReady: ((File?) -> Unit)?) {
        if (onReady == null) return
        synchronized(lock) {
            val l = waiters.getOrPut(key) { mutableListOf() }
            if (l.size >= MAX_WAITERS) l.removeAt(0)
            l.add(onReady)
        }
    }

    /** 后台抽一次内嵌封面，抽到就回调（回调在后台线程，调用方自己 post 回主线程） */
    fun ensureAsync(ctx: Context, track: Track, onReady: ((File?) -> Unit)? = null) {
        // 先看有没有已经抽好的封面文件，再判系统版本：
        // 这条以前排在 SDK 判断后面，API 28 及更低版本上永远走不进这句，
        // 明明封面早就抽好了、回调也只拿到 null
        cached(track)?.let { onReady?.invoke(it); return }
        if (Build.VERSION.SDK_INT < 29 || track.id <= 0) {
            onReady?.invoke(null)
            return
        }
        val key = track.path
        var checkStamp = false
        val act = synchronized(lock) {
            when (state[key]) {
                FAIL -> {
                    checkStamp = true
                    -1
                }
                BUSY -> {
                    addWaiter(key, onReady)
                    0
                }
                else -> {
                    state[key] = BUSY
                    addWaiter(key, onReady)
                    1
                }
            }
        }
        if (act == 0) return
        if (act == -1) {
            // 上次抽失败留下的 FAIL 标记，只有"源文件确实还是原来那个"才认命
            if (checkStamp) {
                // 这次 stat 不能每行都做：见 stampChecked 的注释
                val now = System.currentTimeMillis()
                val due = synchronized(lock) {
                    val last = stampChecked[key] ?: 0L
                    if (now - last >= STAMP_TTL_MS) {
                        stampChecked[key] = now
                        true
                    } else {
                        false
                    }
                }
                if (due) {
                    val stamp = runCatching { File(key).lastModified() }.getOrDefault(0L)
                    val retry = synchronized(lock) {
                        val old = failStamp[key] ?: 0L
                        if (stamp > 0 && old > 0 && stamp != old) {
                            state[key] = BUSY
                            failCount.remove(key)
                            failStamp[key] = stamp
                            stampChecked.remove(key)
                            addWaiter(key, onReady)
                            true
                        } else {
                            false
                        }
                    }
                    if (retry) {
                        enqueueExtract(ctx.applicationContext, track, key)
                        return
                    }
                }
            }
            onReady?.invoke(null)
            return
        }
        enqueueExtract(ctx.applicationContext, track, key)
    }

    /** 真正排队抽封面（ensureAsync 的两个入口共用） */
    private fun enqueueExtract(app: Context, track: Track, key: String) {
        exec.execute {
            val f = runCatching { extract(app, track) }.getOrNull()
            val cbs = synchronized(lock) {
                state[key] = if (f != null) 0 else FAIL
                if (f != null) {
                    failCount.remove(key)
                    failStamp.remove(key)
                } else {
                    failCount[key] = (failCount[key] ?: 0) + 1
                    // 记下这次失败时文件的 mtime：之后同一路径换了新文件要能再抽
                    failStamp[key] = runCatching { File(key).lastModified() }.getOrDefault(0L)
                }
                waiters.remove(key)
            } ?: emptyList()
            cbs.forEach { cb -> runCatching { cb(f) } }
        }
    }

    private fun extract(ctx: Context, track: Track): File? {
        val uri = ContentUris.withAppendedId(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, track.id
        )
        // loadThumbnail 是 API 29 才有的方法；minSdk 是 24，低版本上调用会抛
        // NoSuchMethodError —— 它是 Error 不是 Exception，下面那个 catch 根本抓不住，直接崩。
        // 低版本没有这条路就认「抽不到封面」，封面另有 MediaMetadataRetriever 那条路兜着
        if (android.os.Build.VERSION.SDK_INT < 29) return null
        val bmp: Bitmap = try {
            ctx.contentResolver.loadThumbnail(uri, Size(512, 512), null)
        } catch (e: Exception) {
            return null
        }
        // 没有内嵌封面的文件，系统只会给一张小尺寸的类型图标，不能当封面存下来
        if (bmp.width < 120 || bmp.height < 120) {
            bmp.recycle()
            return null
        }
        val out = autoPath(track)
        if (out == null) {
            bmp.recycle()
            return null
        }
        val tmp = File(out.parentFile, out.name + ".tmp")
        return try {
            val wrote = tmp.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 88, it) }
            // compress 返回 false（或写出 0 字节）就说明没写成功：以前不判返回值，
            // 照样 renameTo 出一个空 jpg，之后 cached() 一直把它当封面，永远解不出来
            if (!wrote || tmp.length() <= 512) {
                runCatching { tmp.delete() }
                return null
            }
            if (out.exists()) out.delete()
            if (tmp.renameTo(out)) {
                synchronized(memCache) { memCache[track.path] = out }
                out
            } else null
        } catch (e: Exception) {
            null
        } finally {
            bmp.recycle()
            runCatching { if (tmp.exists()) tmp.delete() }
        }
    }

    private fun albumArtUri(albumId: Long): Uri? {
        if (albumId <= 0) return null
        return Uri.parse("content://media/external/audio/albumart/$albumId")
    }

    fun source(track: Track): Any? {
        val p = track.meta?.coverPath
        if (!p.isNullOrBlank()) {
            val f = File(p)
            // 小于 512 字节的必然是写了一半的残图：以前只判 length>0，
            // 这种文件会让 Coil 报错后显示默认图，反而盖住了本来可用的专辑内嵌封面。
            // 同上：不存在时 length() 为 0，不必再 exists() 一次
            if (alive(f)) return f
        }
        if (Build.VERSION.SDK_INT >= 29) return cached(track)
        return albumArtUri(track.albumId)
    }
}

fun ImageView.loadCover(track: Track?) {
    if (track == null) {
        tag = null
        this.load(R.drawable.bg_cover)
        return
    }
    // 列表会复用 ImageView：异步封面回来时先比对 tag，别把上一首的图贴到这一行
    tag = track.path
    val src = Covers.source(track)
    if (src != null) {
        this.load(src) {
            crossfade(180)
            placeholder(R.drawable.bg_cover)
            error(R.drawable.bg_cover)
            fallback(R.drawable.bg_cover)
        }
        return
    }
    this.load(R.drawable.bg_cover)
    if (Build.VERSION.SDK_INT < 29) return
    val want = track.path
    Covers.ensureAsync(context.applicationContext, track) { f ->
        if (f != null) post {
            if (tag == want && f.exists()) {
                load(f) {
                    crossfade(180)
                    error(R.drawable.bg_cover)
                    fallback(R.drawable.bg_cover)
                }
            }
        }
    }
}
