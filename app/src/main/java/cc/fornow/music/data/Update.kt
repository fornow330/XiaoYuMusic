package cc.fornow.music.data

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections

/**
 * 检查更新：版本号清单放 GitHub（公开仓库），下载地址指向云盘。
 *
 * 清单固定地址容易被墙/被缓存，所以按「国内镜像 → 官方 raw → jsDelivr」并发拉，
 * 拿到哪个算哪个，取 versionCode 最大的那份，避免某个节点的旧缓存把新版本盖掉。
 */
object Update {
    private const val TAG = "Update"

    const val REPO = "fornow330/XiaoYuMusic"
    const val REPO_URL = "https://github.com/$REPO"
    const val LICENSE_URL = "$REPO_URL/blob/main/LICENSE"

    private const val RAW = "https://raw.githubusercontent.com/$REPO/main/version.json"

    private val SOURCES = listOf(
        "https://ghproxy.net/$RAW",
        RAW,
        "https://cdn.jsdelivr.net/gh/$REPO@main/version.json"
    )

    data class Info(
        val versionCode: Int,
        val versionName: String,
        val notes: String,
        val downloadUrl: String
    )

    /** 并发去各个源要清单，最多等 9 秒；全都失败返回 null */
    suspend fun check(): Info? = withContext(Dispatchers.IO) {
        val got = Collections.synchronizedList(ArrayList<Info>())
        coroutineScope {
            val jobs = SOURCES.map { url ->
                async {
                    fetch(url)?.let { got.add(it) }
                }
            }
            withTimeoutOrNull(9_000L) { jobs.awaitAll() }
            jobs.forEach { it.cancel() }
        }
        got.maxByOrNull { it.versionCode }
    }

    private fun fetch(url: String): Info? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 6000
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
            Info(
                versionCode = code,
                versionName = o.optString("versionName").ifBlank { code.toString() },
                notes = o.optString("notes"),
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
