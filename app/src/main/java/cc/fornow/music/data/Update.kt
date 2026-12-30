package cc.fornow.music.data

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 检查更新：版本号清单放 GitHub（公开仓库），下载地址指向云盘。
 *
 * raw.githubusercontent 在国内时通时不通，所以把「8 个镜像 + 官方原始地址」共 9 条线一起发，
 * 谁先成功返回就用谁，随即取消其余请求；3 秒内一条都没回来就当没有新版本。
 */
object Update {
    private const val TAG = "Update"

    const val REPO = "fornow330/XiaoYuMusic"
    const val REPO_URL = "https://github.com/$REPO"
    const val LICENSE_URL = "$REPO_URL/blob/main/LICENSE"

    /** 新版本 APK 统一放这个云盘文件夹（version.json 里的 downloadUrl 也用同一个） */
    const val DRIVE_URL = "https://my.feishu.cn/drive/folder/CXHWfkrnBlLPmmd7mmKc0motnYl"

    private const val RAW = "https://raw.githubusercontent.com/$REPO/main/version.json"

    /**
     * 镜像线路。踩过的坑：jsDelivr 那几条会缓存 @main 的旧清单（实测版本已经推到 151 了，
     * 它还回 149），而它们是国内唯一稳定可达的线路。所以除了 raw，还加了 github.com 的
     * /raw/ 路径——它走另一套缓存策略，实测能立刻拿到新版本；竞速里只要有一条拿到比本机
     * 新的版本就收工，不会因为 jsDelivr 先回旧值就误报「已是最新」。
     */
    private val SOURCES = listOf(
        "https://github.com/$REPO/raw/main/version.json",
        "https://ghproxy.net/$RAW",
        "https://gh-proxy.com/$RAW",
        "https://ghfast.top/$RAW",
        "https://jsdelivr.b-cdn.net/gh/$REPO@main/version.json",
        "https://cdn.jsdelivr.net/gh/$REPO@main/version.json",
        "https://fastly.jsdelivr.net/gh/$REPO@main/version.json",
        "https://gcore.jsdelivr.net/gh/$REPO@main/version.json",
        "https://testingcf.jsdelivr.net/gh/$REPO@main/version.json",
        RAW
    )

    /** 竞速总预算：3 秒 */
    const val TIMEOUT_MS = 3_000L

    data class Info(
        val versionCode: Int,
        val versionName: String,
        val notes: String,
        val downloadUrl: String
    )

    /** 9 条线竞速，先拿到清单的那条胜出并立刻停掉其余请求；3 秒都没结果返回 null */
    suspend fun check(): Info? = withContext(Dispatchers.IO) {
        coroutineScope {
            val ch = Channel<Info?>(Channel.UNLIMITED)
            // runInterruptible：fetch 里是阻塞的 HttpURLConnection。以前「3 秒预算」只在
            // 等 Channel 上生效，超时 cancelChildren 只能让协程标记取消，卡在 socket 读上的
            // 那条要等 connect+read 各自超时（最坏 6 秒）才松手，coroutineScope 又必须等所有
            // 子协程真正结束才返回 —— 于是「检查更新」最坏要转 6 秒。包一层让取消能打断 IO。
            SOURCES.forEach { url ->
                launch { ch.send(runInterruptible { fetch(url) }) }
            }
            // 已经拿到的清单必须留在外面：3 秒只是"等到更好的答案"的预算，
            // 不能因为超时把已确认的版本一起丢掉，否则明明拿到了还会报"没取到版本信息"
            var got: Info? = null
            val result = withTimeoutOrNull(TIMEOUT_MS) {
                var received = 0
                while (received < SOURCES.size) {
                    val v = ch.receive()
                    received++
                    if (v == null) continue
                    if (got == null || v.versionCode > got!!.versionCode) got = v
                    // 拿到比本机新的版本就立刻收工；如果只是 jsDelivr 之类的旧缓存，
                    // 继续等剩下的线路，避免把"有新版本"误报成"已是最新"
                    if (got!!.versionCode > cc.fornow.music.BuildConfig.VERSION_CODE) break
                }
                got
            }
            coroutineContext.cancelChildren()
            result ?: got
        }
    }

    private fun fetch(url: String): Info? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 3000
                readTimeout = 3000
                instanceFollowRedirects = true
                requestMethod = "GET"
                setRequestProperty("User-Agent", "XiaoYuMusic-Update")
                setRequestProperty("Cache-Control", "no-cache")
            }
            if (conn.responseCode !in 200..299) {
                Log.w(TAG, "http ${conn.responseCode} $url")
                return null
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val o = JSONObject(body)
            val code = o.optInt("versionCode", 0)
            if (code <= 0) return null
            // notes 在清单里是数组；optString 对数组会返回 ["a","b"] 这种原文，
            // 检查更新对话框里就会顶着一坨 JSON。这里把数组拼成多行，字符串照原样用。
            val notes = when (val n = o.opt("notes")) {
                is org.json.JSONArray -> (0 until n.length())
                    .mapNotNull { i -> n.optString(i).takeIf { it.isNotBlank() } }
                    .joinToString("\n") { "· $it" }
                else -> o.optString("notes")
            }
            Info(
                versionCode = code,
                versionName = o.optString("versionName").ifBlank { code.toString() },
                notes = notes,
                downloadUrl = o.optString("downloadUrl")
            )
        } catch (e: Exception) {
            Log.w(TAG, "fetch fail $url", e)
            null
        } finally {
            conn?.disconnect()
        }
    }
}
