package cc.fornow.music.data

/**
 * LRC 解析：支持一行多个时间标签、毫秒/两位小数、[offset:] 偏移。
 * 只保留带时间轴的正文行，纯文本歌词由上层另行展示。
 */
object Lyrics {

    data class Line(val timeMs: Long, val text: String)

    /**
     * 小数位放到 1–6 位。
     * 以前这里只允许 1–3 位，于是 `[00:01.2345]`（有些转换工具会写四~六位小数）
     * 整行匹配不上，被当成"没有时间标签的正文"直接丢掉——v0.5.65 里专门为这种写法
     * 加的 `fracRaw.take(3)` 分支其实永远走不到，因为正则先把它挡在外面。
     */
    private val TAG_RE = Regex("\\[(\\d{1,2}):(\\d{1,2})(?:[.:](\\d{1,6}))?]")

    /** 以前写在 parse() 里就地 new，每解析一首没缓存过的歌词都要重新编译一次正则 */
    private val OFFSET_RE = Regex("\\[offset\\s*:\\s*([+-]?\\d+)]", RegexOption.IGNORE_CASE)

    /**
     * 解析结果缓存。
     * 桌面歌词、通知栏歌词、播放页三处各自解析同一份 LRC，一首 5KB 的歌词
     * 每 500ms 解一遍纯属浪费；这里缓存最近若干首。
     * 键用歌词原文本身：以前用 hashCode 当键，两份不同歌词撞哈希就会
     * "整首显示成另一首歌的词"，缓存只有 12 条，直接存字符串更稳也更省心。
     */
    private val cache = object : LinkedHashMap<String, List<Line>>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Line>>?): Boolean =
            size > 12
    }

    fun parseCached(raw: String?): List<Line> {
        if (raw.isNullOrBlank()) return emptyList()
        synchronized(cache) { cache[raw]?.let { return it } }
        val lines = parse(raw)
        synchronized(cache) { cache[raw] = lines }
        return lines
    }

    fun parse(raw: String?): List<Line> {
        if (raw.isNullOrBlank()) return emptyList()
        // [offset:] 有的文件放在开头，有的放在最后一行；必须先全文找一次再解析，
        // 否则放在末尾的偏移对整首歌词都不生效
        var offsetMs = 0L
        run {
            val m = OFFSET_RE.find(raw)
            if (m != null) m.groupValues[1].toLongOrNull()?.let { offsetMs = it }
        }
        val out = ArrayList<Line>()
        for (lineRaw in raw.lines()) {
            val line = lineRaw.trim()
            if (line.isEmpty()) continue
            // [offset:] 行本身不产出歌词
            if (line.startsWith("[offset:", true)) continue
            val times = TAG_RE.findAll(line).mapNotNull { m ->
                val min = m.groupValues[1].toLongOrNull() ?: return@mapNotNull null
                val sec = m.groupValues[2].toLongOrNull() ?: return@mapNotNull null
                val fracRaw = m.groupValues[3]
                val ms = when (fracRaw.length) {
                    0 -> 0L
                    1 -> fracRaw.toLong() * 100
                    2 -> fracRaw.toLong() * 10
                    // 三位就是毫秒；有的文件写 [00:01.2345] 这种四位小数，
                    // 直接 toLong() 会当成 1234ms，整首歌词往后错近一秒
                    else -> fracRaw.take(3).toLong()
                }
                (min * 60 + sec) * 1000 + ms
            }.toList()
            if (times.isEmpty()) continue
            val text = TAG_RE.replace(line, "").trim()
            if (text.isEmpty()) continue
            // 规范里 [offset:+500] 表示歌词提前 500ms，所以时间轴要减去它（之前写反了）
            for (t in times) out.add(Line((t - offsetMs).coerceAtLeast(0L), text))
        }
        out.sortBy { it.timeMs }
        return out
    }

    /** 当前播放位置落在第几行（-1 = 还没到第一行） */
    fun indexAt(lines: List<Line>, posMs: Long): Int {
        if (lines.isEmpty()) return -1
        var lo = 0
        var hi = lines.size - 1
        var ans = -1
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            if (lines[mid].timeMs <= posMs) {
                ans = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return ans
    }
}
