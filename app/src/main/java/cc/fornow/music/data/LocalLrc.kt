package cc.fornow.music.data

import java.io.File
import java.nio.charset.Charset

/**
 * 本地 .lrc 歌词。
 *
 * 很多人往手机里拷歌时，歌词就是同目录下同名的 .lrc；联网抓不到的那些歌
 * （小众、翻唱、现场版）本地往往本来就有词。查找顺序：
 * 同目录 `歌名.lrc` → 同目录 `歌名.LRC` → 子目录 lyrics/ lrc/ 下的同名文件。
 * 读出来的内容不写进补全记录，只在播放时按需取（带 mtime 缓存）。
 */
object LocalLrc {

    /** 键 = lrc 路径；值 = 解码后的全文（null = 读过但是空的/读不了） */
    private val cache = object : LinkedHashMap<String, String?>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String?>?): Boolean =
            size > 24
    }
    private val stamp = HashMap<String, Long>()
    /** 最近一次做 mtime 校验的时间：歌词每 800ms 被问一次，不必每次都 stat */
    private val checkedAt = HashMap<String, Long>()

    /** 给一首歌找它的 .lrc（找不到返回 null）。只做几次 stat，不列目录 */
    fun find(audioPath: String): String? {
        val f = File(audioPath)
        val dir = f.parentFile ?: return null
        val base = f.nameWithoutExtension
        for (name in arrayOf("$base.lrc", "$base.LRC")) {
            val c = File(dir, name)
            if (c.isFile) return c.absolutePath
        }
        for (sub in arrayOf("lyrics", "Lyrics", "lrc", "Lrc")) {
            val d = File(dir, sub)
            if (!d.isDirectory) continue
            for (name in arrayOf("$base.lrc", "$base.LRC")) {
                val c = File(d, name)
                if (c.isFile) return c.absolutePath
            }
        }
        return null
    }

    /**
     * 批量挂 .lrc。逐首 find() 是每首 2~10 次 stat：同级两个大小写 + 四个候选子目录各两个，
     * 几千首就是上万次 stat，扫描慢的一大半在这里。改成按目录分组、每个目录 list 一次，
     * 拿目录里的文件名建索引再 O(1) 命中，IO 次数从上万降到"目录数"级别。
     * 匹配优先级与原 find() 一致：同级 .lrc / .LRC 优先，其次 lyrics/Lyrics/lrc/Lrc 子目录。
     */
    fun attachAll(tracks: List<Track>) {
        if (tracks.isEmpty()) return
        val groups = HashMap<String, MutableList<Track>>()
        for (t in tracks) {
            val i = t.path.lastIndexOf('/')
            if (i <= 0 || i >= t.path.length - 1) continue
            groups.getOrPut(t.path.substring(0, i)) { ArrayList<Track>() }.add(t)
        }
        for ((dir, items) in groups) {
            val files = File(dir).list() ?: continue
            if (files.isEmpty()) continue
            val own = indexLrc(files, dir)
            var sub: Map<String, String>? = null
            for (t in items) {
                if (!t.lrcPath.isNullOrBlank()) continue
                val base = t.fileName.substringBeforeLast('.').lowercase(java.util.Locale.ROOT)
                if (base.isEmpty()) continue
                val ownHit = own[base]
                if (ownHit != null) {
                    t.lrcPath = ownHit
                    continue
                }
                if (sub == null) {
                    // 四个候选子目录都列一遍再合并：以前是"歌词在 lrc 里、lyrics 目录也在但没这首"
                    // 的组合，只认第一个存在的目录会漏掉。putIfAbsent 保住 lyrics 优先的语义
                    val m = HashMap<String, String>()
                    for (sd in arrayOf("lyrics", "Lyrics", "lrc", "Lrc")) {
                        val sf = File(dir, sd).list() ?: continue
                        for ((k, v) in indexLrc(sf, "$dir/$sd")) m.putIfAbsent(k, v)
                    }
                    sub = m
                }
                sub[base]?.let { t.lrcPath = it }
            }
        }
    }

    /** 文件名数组 -> 小写文件名对应的绝对路径（只收 .lrc，大小写不论） */
    private fun indexLrc(names: Array<String>, dir: String): HashMap<String, String> {
        val out = HashMap<String, String>(names.size * 2 + 2)
        for (n in names) {
            if (n.length <= 4) continue
            if (!n.regionMatches(n.length - 4, ".lrc", 0, 4, ignoreCase = true)) continue
            out.putIfAbsent(n.lowercase(java.util.Locale.ROOT), "$dir/$n")
        }
        return out
    }

    fun rawFor(path: String?): String? {
        if (path.isNullOrBlank()) return null
        val now = System.currentTimeMillis()
        // 5 秒窗口内直接吃缓存，一次 stat 都不做。
        // 这句注释以前是这么写的，实现却把 isFile（一次 stat）放在窗口判断之前：
        // 播放页、通知栏歌词、桌面歌词每秒要问好几次，窗口的"不必每次 stat"等于没生效
        synchronized(cache) {
            val fresh = checkedAt[path] ?: 0L
            if (cache.containsKey(path) && now - fresh < 5000L) return cache[path]
        }
        val file = File(path)
        if (!file.isFile) return null
        val mtime = file.lastModified()
        synchronized(cache) {
            if (cache.containsKey(path) && stamp[path] == mtime) {
                checkedAt[path] = now
                return cache[path]
            }
        }
        val text = runCatching { decode(file.readBytes()) }
            .getOrNull()
            ?.replace("\r\n", "\n")
            ?.takeIf { it.isNotBlank() }
        synchronized(cache) {
            cache[path] = text
            stamp[path] = mtime
            checkedAt[path] = now
            // cache 只有 24 条上限（LRU），stamp/checkedAt 却是只增不减的：
            // 一边听歌一边换歌，播过几百首之后这两张表就攒着几百个再也不会用到的路径。
            // 趁插入时顺手清掉已经被 LRU 淘汰的键
            if (checkedAt.size > 64) {
                val alive = cache.keys
                stamp.keys.retainAll(alive)
                checkedAt.keys.retainAll(alive)
            }
        }
        return text
    }

    private fun decode(bytes: ByteArray): String {
        // UTF-8 BOM
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()
        ) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        // UTF-16 BOM：部分 Windows 歌词工具导出的 .lrc 是 UTF-16，
        // 以前直接按 UTF-8 解全是替换字符，再回退 GB18030 也是乱码
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        }
        val utf8 = String(bytes, Charsets.UTF_8)
        // 严格 UTF-8 解不开才会出现替换字符；国内 .lrc 大半是 GBK/GB18030
        if (utf8.indexOf('\uFFFD') < 0) return utf8
        return runCatching { String(bytes, Charset.forName("GB18030")) }.getOrDefault(utf8)
    }
}
