package cc.fornow.music.data

import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import cc.fornow.music.App
import cc.fornow.music.play.PlayerHub
import java.text.Collator
import java.util.Locale
import kotlinx.coroutines.launch

/**
 * 扫描本地音频 -> 过滤 -> 排序 -> 文件夹视图。
 */
object Library {
    private const val TAG = "Library"

    @Volatile
    var tracks: List<Track> = emptyList()
        private set

    @Volatile
    var allTracks: List<Track> = emptyList()
        private set

    @Volatile
    var folders: List<FolderEntry> = emptyList()
        private set

    @Volatile
    var scannedOnce = false
        private set

    @Volatile
    var permissionDenied = false
        private set

    private val AUDIO_EXT = setOf(
        "mp3", "flac", "m4a", "aac", "ogg", "oga", "opus", "wav", "wma", "ape", "alac",
        "m4b", "mid", "midi", "amr", "dsf", "dff", "aiff", "aif", "mp2", "mka", "3gp", "mp4"
    )

    @Synchronized
    fun scan(ctx: Context, settings: Settings): Boolean {
        val all = queryAll(ctx)
        if (all == null) {
            // 没权限/查询抛异常时直接返回：以前这里会把 allTracks、tracks、folders
            // 全刷成空列表，用户临时关一次权限再回来，歌曲页、收藏页、文件夹页就全空了
            // （收藏和歌单本身还在，但列表显示成"没有歌曲"，看着像数据丢了）
            permissionDenied = true
            scannedOnce = true
            Log.w(TAG, "scan: query failed, keep previous ${allTracks.size} tracks")
            return false
        }
        permissionDenied = false
        val list = all
        val metas = MetaStore.all()
        list.forEach { it.meta = metas[it.path] }
        allTracks = list
        val filter = Filter(settings)
        val passed = list.filter { filter.pass(it) }
        tracks = sortTracks(passed, settings.sortMode)
        folders = buildFolders(list, filter, pathsOf(passed))
        scannedOnce = true
        // 队列里是重扫前的旧 Track，换成新实例，正在播放的标题/封面才会跟着补全结果更新
        PlayerHub.refreshQueueMeta()
        // 扫描失败别刷新"上次扫描"时间，否则设置页会显示一个其实没成功的扫描时刻
        if (!permissionDenied) settings.lastScanAt = System.currentTimeMillis()
        // 落一份快照给下次冷启动用。序列化几千首 + 写盘要几十到几百毫秒，
        // 挡在 scan 返回前面会推迟首屏刷新（调用方拿到 true 才开始刷列表），改成后台写
        if (!permissionDenied) {
            val app = ctx.applicationContext
            App.scope.launch(kotlinx.coroutines.Dispatchers.IO) {
                runCatching { LibraryCache.save(app, list) }
            }
        }
        // 存储卷这会儿肯定是通的：上次因为临时失败而放弃的封面，重扫后允许再抽一次
        if (!permissionDenied) runCatching { cc.fornow.music.util.Covers.retryFailed() }
        Log.i(TAG, "scan: all=${list.size} kept=${passed.size} folders=${folders.size}")
        return !permissionDenied
    }

    /**
     * 冷启动先拿上次扫描的快照顶上，返回是否成功。
     * 拿到就把 scannedOnce 置 true：此时列表里有内容，各页的可显示性判断都该按"有库"处理，
     * 调用方紧接着会再跑一次真实 [scan] 覆盖上来。
     */
    @Synchronized
    fun seedFromCache(ctx: Context): Boolean {
        if (allTracks.isNotEmpty()) return false
        val cached = LibraryCache.load(ctx) ?: return false
        if (cached.isEmpty()) return false
        val metas = MetaStore.all()
        cached.forEach { it.meta = metas[it.path] }
        val f = Filter(App.settings)
        allTracks = cached
        val kept = cached.filter { f.pass(it) }
        tracks = sortTracks(kept, App.settings.sortMode)
        folders = buildFolders(cached, f, pathsOf(kept))
        permissionDenied = false
        scannedOnce = true
        Log.i(TAG, "seedFromCache: cached=${cached.size} kept=${tracks.size}")
        return true
    }

    /**
     * 只重查一首歌的媒体库字段，替换进现有列表后重算过滤/排序/文件夹。
     *
     * 写完 ID3 标签以前是直接调整个 [scan]：几千首的 MediaStore 全查一遍（几秒），
     * 只为了让一首歌的标题/歌手变新。这里按 _ID 单条查，几毫秒就够。
     * 返回 false 表示这首歌已经不在库里（被删/被移走），调用方再退回全量扫描。
     */
    @Synchronized
    fun refreshOne(ctx: Context, id: Long, settings: Settings): Boolean {
        if (id <= 0) return false
        val fresh = queryAll(ctx, idFilter = id)?.firstOrNull() ?: return false
        val metas = MetaStore.all()
        fresh.meta = metas[fresh.path]
        val i = allTracks.indexOfFirst { it.path == fresh.path }
        if (i < 0) return false
        val list = ArrayList(allTracks)
        list[i] = fresh
        allTracks = list
        val f = Filter(settings)
        val kept = list.filter { f.pass(it) }
        tracks = sortTracks(kept, settings.sortMode)
        folders = buildFolders(list, f, pathsOf(kept))
        // 正在播放的那首也得换成新实例，标题/封面才会跟着变
        PlayerHub.refreshQueueMeta()
        return true
    }

    /** 只改排序，不重新扫库 */
    @Synchronized
    fun resort(mode: Int) {
        tracks = sortTracks(tracks, mode)
    }

    /** 只重算过滤（改文件夹规则、改过滤条件时用），不重新查 MediaStore */
    @Synchronized
    fun rebuild(settings: Settings) {
        val list = allTracks
        val filter = Filter(settings)
        val passed = list.filter { filter.pass(it) }
        tracks = sortTracks(passed, settings.sortMode)
        folders = buildFolders(list, filter, pathsOf(passed))
    }

    @Synchronized
    fun refreshMeta() {
        val metas = MetaStore.all()
        // tracks 里的对象本来就是 allTracks 的子集（同一批实例），只刷一遍就够
        allTracks.forEach { it.meta = metas[it.path] }
        // 文件夹页的「x/y 首可用」是按当前过滤算的，隐藏/恢复/改规则后也走这里，
        // 不重算的话文件夹页会一直停在旧数字
        runCatching { folders = buildFolders(allTracks, Filter(App.settings)) }
        // 补全/写标签会改标题、歌手、时长，按当前排序方式重排一遍，
        // 否则「按歌名排序」下列表顺序还停在补全之前，看起来像排序失效
        tracks = sortTracks(tracks, App.settings.sortMode)
    }

    /**
     * UI 专供：重读补全记录 + 整表重排 + 重算文件夹，全部放后台，完成回主线程执行 onDone。
     * 几千首时这几个步骤在主线程同步跑会明显卡一下（点收藏、改一句歌词都会触发），
     * 所以界面一律走这个入口，不要直接在主线程调 refreshMeta()。
     */
    fun refreshMetaAsync(
        scope: kotlinx.coroutines.CoroutineScope,
        onDone: () -> Unit = {}
    ) {
        scope.launch {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                refreshMeta()
                // 手动修改信息 / 歌词校准 / 识别歌名都走这条路。MetaStore 的合并写有 400ms
                // 窗口，用户改完立刻退后台或被划掉进程，改动就没了——这里补一次落盘
                MetaStore.flush()
            }
            onDone()
        }
    }

    /**
     * Collator 造一次要加载排序规则，几千首排序时这一下不算白花；
     * 但它内部有状态、不能多线程同时用（扫描和改排序都在 IO 上跑），所以按线程缓存。
     */
    // ThreadLocal.withInitial 是 API 26 才加的，minSdk 24 上会抛 NoSuchMethodError（Error，
    // 不会被 runCatching 抓到）——只要一排序就崩。用一直就有的 initialValue() 写法等价
    private val collators = object : ThreadLocal<Collator>() {
        override fun initialValue(): Collator = Collator.getInstance(Locale.CHINA)
    }

    fun sortTracks(list: List<Track>, mode: Int): List<Track> {
        if (list.size < 2) return list
        if (mode == 2) return list.sortedByDescending { it.dateAdded }
        if (mode == 3) return list.sortedBy { it.duration }
        val collator = collators.get() ?: Collator.getInstance(Locale.CHINA)
        val n = list.size
        // 排序键只算一次：Collator.compare 每次比较都要重跑一遍中文排序规则，
        // 几千首做 n·log n 次比较能吃掉上百毫秒（这个函数在主线程里被 rebuild 调用）
        val empty = collator.getCollationKey("")
        val titleKey = Array(n) { collator.getCollationKey(list[it].displayTitle) ?: empty }
        val artistKey = if (mode == 1) Array(n) {
            collator.getCollationKey(list[it].displayArtist) ?: empty
        } else null
        val pathKey = if (mode == 1) null else Array(n) {
            collator.getCollationKey(list[it].path) ?: empty
        }
        val order = ArrayList<Int>(n)
        for (i in 0 until n) order.add(i)
        order.sortWith { i, j ->
            val r = if (artistKey != null) artistKey[i].compareTo(artistKey[j])
            else titleKey[i].compareTo(titleKey[j])
            if (r != 0) r
            else if (artistKey != null) titleKey[i].compareTo(titleKey[j])
            else pathKey!![i].compareTo(pathKey[j])
        }
        return order.map { list[it] }
    }

    /**
     * 是不是某个存储卷的根目录本身（/storage/emulated/0、/storage/1234-ABCD）。
     * 只有"根"该从文件夹页里隐掉，它下面的一级目录都要正常显示。
     */
    private fun isVolumeRoot(folder: String): Boolean {
        val parts = folder.trim('/').split('/')
        if (parts.size < 2 || parts[0] != "storage") return false
        return if (parts.size >= 2 && parts[1] == "emulated") parts.size == 3 else parts.size == 2
    }

    fun folderUnder(path: String, folder: String): Boolean {
        if (folder.isBlank()) return false
        val f = folder.trimEnd('/')
        return path == f || path.startsWith("$f/")
    }

    /**
     * 一次扫描/重算用的过滤快照：设置项、关键词、正则都只读/编译一次。
     * 以前每个文件都去读一遍 SharedPreferences、split 一遍关键词，几千首会明显发卡。
     */
    private class Filter(s: Settings) {
        val minDurationMs: Long = s.minDurationSec * 1000L
        val hidden: Set<String> = s.hiddenPaths
        val keywords: List<String> = s.excludeKeywords
            .split(',', '，', '\n')
            .map { it.trim().lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }
        val excludeRe: Regex? = compile(s.excludeRegex)
        val includeRe: Regex? = compile(s.includeRegex)
        val onlySelected: Boolean = s.onlySelectedFolders
        val included: Set<String> = s.includedFolders
        val excluded: Set<String> = s.excludedFolders
        // 预先算好"规范化目录 + 目录/ 前缀"：pass() 每首歌对每条规则都要 trimEnd 一次、
        // 再拼一次 "$f/"，3000 首 × 几条规则就是上万次临时字符串分配
        private val includedPre: List<Pair<String, String>> = norm(included)
        private val excludedPre: List<Pair<String, String>> = norm(excluded)

        private fun norm(dirs: Collection<String>): List<Pair<String, String>> =
            dirs.filter { it.isNotBlank() }.map { d ->
                val f = d.trimEnd('/')
                // f 为空（规则写成 "/"）时前缀仍是 "/"：与 folderUnder 的语义保持一致
                f to if (f.isEmpty()) "/" else "$f/"
            }

        private fun under(path: String, f: String, pre: String): Boolean =
            path == f || path.startsWith(pre)

        private fun compile(src: String): Regex? =
            if (src.isBlank()) null
            else runCatching { Regex(src, RegexOption.IGNORE_CASE) }.getOrNull()

        /** 时长、格式、隐藏、关键词、正则 —— 不含文件夹规则 */
        fun isCandidate(t: Track): Boolean {
            // 时长读不出来（0）不代表它太短，别按"太短"丢掉；只有明确短于门槛才过滤
            if (t.duration in 1 until minDurationMs) return false
            if (t.ext.isNotEmpty() && t.ext !in Library.AUDIO_EXT) return false
            if (hidden.contains(t.path)) return false
            if (keywords.isNotEmpty()) {
                val lower = t.path.lowercase(Locale.ROOT)
                if (keywords.any { lower.contains(it) }) return false
            }
            excludeRe?.let { if (it.containsMatchIn(t.path)) return false }
            includeRe?.let { if (!it.containsMatchIn(t.path)) return false }
            return true
        }

        /** 候选 + 文件夹规则，才是最终进列表的歌曲 */
        fun pass(t: Track): Boolean {
            if (!isCandidate(t)) return false
            return if (onlySelected) includedPre.any { (f, pre) -> under(t.path, f, pre) }
            else excludedPre.none { (f, pre) -> under(t.path, f, pre) }
        }

        fun folderSelected(folder: String): Boolean =
            if (onlySelected) includedPre.any { (f, pre) -> under(folder, f, pre) }
            else excludedPre.none { (f, pre) -> under(folder, f, pre) }
    }

    /**
     * @param passedPaths 调用方刚算过的"通过过滤"的路径集合。
     *                    文件夹页那行「x/y 首可用」要按 pass() 统计，而 scan/rebuild 在调它之前
     *                    刚刚把整个库 pass 过一遍；不传的话这几行数字又要全表重算第二遍。
     *                    传了就只做一次 hash 查，pass() 里那几次字符串匹配全省掉。
     *                    为 null 时退回自己算（refreshMeta 那条路没有现成的结果）。
     */
    /** 把"通过过滤"的结果折成路径集，交给 buildFolders 复用（一次 put 换掉一次 pass） */
    private fun pathsOf(list: List<Track>): HashSet<String> {
        val out = HashSet<String>(list.size * 2)
        for (t in list) out.add(t.path)
        return out
    }

    private fun buildFolders(
        all: List<Track>,
        f: Filter,
        passedPaths: Set<String>? = null
    ): List<FolderEntry> {
        val map = LinkedHashMap<String, MutableList<Track>>()
        for (t in all) {
            // 只统计"像首歌"的文件，避免铃声/微信语音目录把文件夹页刷爆
            if (!f.isCandidate(t)) continue
            map.getOrPut(t.folder) { ArrayList() }.add(t)
        }
        val list = ArrayList<FolderEntry>(map.size)
        for ((folder, items) in map) {
            // 存储根目录（/storage/emulated/0、/storage/1234-ABCD）本身不是"文件夹"：
            // 直接放在根上的几首歌会冒出一个名字叫「0」或「1234-ABCD」的条目。
            // 以前这里用"斜杠数 ≤ 3 就跳过"，对内置存储刚好对（卷根 3 个斜杠、子目录 4 个），
            // 但外置 SD 卡的根是 /storage/1234-ABCD 只有 2 个斜杠，它下面的一级目录
            // /storage/1234-ABCD/Music 也才 3 个 —— 整张卡上的一级音乐目录被一起当成"根"丢掉了，
            // 文件夹页根本看不到 SD 卡里的歌。现在按"是不是卷根"判断，不再数斜杠
            if (folder.isBlank() || isVolumeRoot(folder)) continue
            list.add(
                FolderEntry(
                    path = folder,
                    name = folder.substringAfterLast('/').ifBlank { folder },
                    total = items.size,
                    // 与 pass() 同一套前缀规则，避免父目录屏蔽、子目录还显示"已选"
                    included = if (passedPaths != null) items.count { it.path in passedPaths }
                    else items.count { f.pass(it) },
                    selected = f.folderSelected(folder)
                )
            )
        }
        // 复用按线程缓存的 Collator：Collator.getInstance 每次都要加载一遍排序规则，
        // 而 buildFolders 在每次扫描、每次改过滤/隐藏时都会跑
        val collator = collators.get() ?: Collator.getInstance(Locale.CHINA)
        list.sortWith(Comparator<FolderEntry> { a, b -> collator.compare(a.path, b.path) })
        return list
    }

    /**
     * DATA 列取不到时的兜底路径。
     * 以前一律拼 /storage/emulated/0/：外置 SD 卡（volume 形如 1234-ABCD）上拼出来的路径
     * 根本不存在，而收藏、歌单、隐藏全按路径记，路径错了这些记录就全部对不上文件。
     */
    private fun pathForVolume(volume: String?, relPath: String, name: String): String {
        // 以前这里拿 id 再调一次 MediaStore.getVolumeName(uri)：DATA 读不到的机器上，
        // 几千首歌就是几千次跨进程查询，扫描直接慢一大截。现在卷名跟着 cursor 一起读出来。
        val root = when {
            volume == null || volume == "external" || volume == "external_primary" ->
                "/storage/emulated/0/"
            else -> "/storage/$volume/"
        }
        return root + relPath + name
    }

    /**
     * @param idFilter 非空时只查这一首（按 _ID 等值），写完标签后单条刷新用；
     *                 为 null 就是原来的全库查询
     */
    private fun queryAll(ctx: Context, idFilter: Long? = null): List<Track>? {
        val result = ArrayList<Track>()
        val col = ArrayList<String>()
        col.add(MediaStore.Audio.Media._ID)
        col.add(MediaStore.Audio.Media.TITLE)
        col.add(MediaStore.Audio.Media.ARTIST)
        col.add(MediaStore.Audio.Media.ALBUM)
        col.add(MediaStore.Audio.Media.ALBUM_ID)
        col.add(MediaStore.Audio.Media.YEAR)
        col.add(MediaStore.Audio.Media.TRACK)
        col.add(MediaStore.Audio.Media.DURATION)
        col.add(MediaStore.Audio.Media.SIZE)
        col.add(MediaStore.Audio.Media.DATE_ADDED)
        col.add(MediaStore.Audio.Media.MIME_TYPE)
        col.add(MediaStore.Audio.Media.DATA)
        col.add(MediaStore.Audio.Media.DISPLAY_NAME)
        if (Build.VERSION.SDK_INT >= 29) {
            col.add(MediaStore.Audio.Media.RELATIVE_PATH)
            col.add(MediaStore.Audio.Media.VOLUME_NAME)
        }

        var cursor: Cursor? = null
        try {
            // API 29+ 跳过还在写入中的文件（拷贝到一半的音频时长/大小都是 0，点开会直接报错）
            // 单条刷新时还要再叠一个 _ID 条件；_ID 是 long，直接拼进 selection 没有注入问题
            val pending = if (Build.VERSION.SDK_INT >= 29) "${MediaStore.Audio.Media.IS_PENDING}=0" else null
            val selection = when {
                idFilter == null -> pending
                pending == null -> "${MediaStore.Audio.Media._ID}=$idFilter"
                else -> "${MediaStore.Audio.Media._ID}=$idFilter AND $pending"
            }
            cursor = ctx.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                col.toTypedArray(),
                selection,
                null,
                null
            ) ?: return null   // 查不到游标 = 读不到媒体库，别当成"库里没有歌"
            val iId = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
            val iTitle = cursor.getColumnIndex(MediaStore.Audio.Media.TITLE)
            val iArtist = cursor.getColumnIndex(MediaStore.Audio.Media.ARTIST)
            val iAlbum = cursor.getColumnIndex(MediaStore.Audio.Media.ALBUM)
            val iAlbumId = cursor.getColumnIndex(MediaStore.Audio.Media.ALBUM_ID)
            val iYear = cursor.getColumnIndex(MediaStore.Audio.Media.YEAR)
            val iTrack = cursor.getColumnIndex(MediaStore.Audio.Media.TRACK)
            val iDur = cursor.getColumnIndex(MediaStore.Audio.Media.DURATION)
            val iSize = cursor.getColumnIndex(MediaStore.Audio.Media.SIZE)
            val iDate = cursor.getColumnIndex(MediaStore.Audio.Media.DATE_ADDED)
            val iMime = cursor.getColumnIndex(MediaStore.Audio.Media.MIME_TYPE)
            val iData = cursor.getColumnIndex(MediaStore.Audio.Media.DATA)
            val iName = cursor.getColumnIndex(MediaStore.Audio.Media.DISPLAY_NAME)
            val iRel = if (Build.VERSION.SDK_INT >= 29) cursor.getColumnIndex(MediaStore.Audio.Media.RELATIVE_PATH) else -1
            val iVol = if (Build.VERSION.SDK_INT >= 29) cursor.getColumnIndex(MediaStore.Audio.Media.VOLUME_NAME) else -1

            while (cursor.moveToNext()) {
                val id = cursor.getLong(iId)
                val name = if (iName >= 0) cursor.getString(iName) ?: "" else ""
                var path = if (iData >= 0) cursor.getString(iData) ?: "" else ""
                if (path.isBlank() && iRel >= 0) {
                    val rel = cursor.getString(iRel) ?: ""
                    val vol = if (iVol >= 0) cursor.getString(iVol) else null
                    path = pathForVolume(vol, rel, name)
                }
                if (path.isBlank()) continue
                val tr = Track(
                        id = id,
                        uri = Uri.withAppendedPath(
                            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id.toString()
                        ).toString(),
                        path = path,
                        title = if (iTitle >= 0) cursor.getString(iTitle) ?: "" else "",
                        artist = if (iArtist >= 0) cursor.getString(iArtist) ?: "" else "",
                        album = if (iAlbum >= 0) cursor.getString(iAlbum) ?: "" else "",
                        albumId = if (iAlbumId >= 0) cursor.getLong(iAlbumId) else 0L,
                        year = if (iYear >= 0) cursor.getInt(iYear) else 0,
                        trackNo = if (iTrack >= 0) cursor.getInt(iTrack) else 0,
                        duration = if (iDur >= 0) cursor.getLong(iDur) else 0L,
                        size = if (iSize >= 0) cursor.getLong(iSize) else 0L,
                        dateAdded = if (iDate >= 0) cursor.getLong(iDate) else 0L,
                        mime = if (iMime >= 0) cursor.getString(iMime) ?: "" else ""
                )
                result.add(tr)
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "no permission", e)
            return null
        } catch (e: Exception) {
            // 系统媒体库异常时 query 会抛（个别 ROM 的 SecurityException 之外还有 Cursor 问题）。
            // 以前这里当成"读到 0 首"继续走，界面显示成"过滤后没有歌"，误导用户去改过滤规则。
            Log.w(TAG, "query fail", e)
            return null
        } finally {
            cursor?.close()
        }
        // 同名 .lrc 一次性批量挂上：以前每首在游标循环里各 stat 2~10 次，
        // 几千首就是上万次 IO，扫描时间的一大半花在这上面
        LocalLrc.attachAll(result)
        return result
    }
}
