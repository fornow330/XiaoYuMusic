package cc.fornow.music.play

import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer
import android.util.Log
import cc.fornow.music.App

/**
 * 系统 AudioEffect 包装：均衡器 + 低音增强。
 *
 * 段数由系统/设备决定（多数机器 5 段：60/230/910/3600/14000Hz），所以界面按实际段数生成，
 * 不写死「10 段」——写死的话在只有 5 段的机器上后面几段是无效控件。
 * 效果挂在 ExoPlayer 的 audioSessionId 上，切歌不重建，换 session 时重新挂。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
object Eq {

    private const val TAG = "Eq"

    private var eq: Equalizer? = null
    private var bass: BassBoost? = null
    private var session = 0

    private var bandCount = 0
    private var loMb = -1500
    private var hiMb = 1500
    private val freqs = ArrayList<Int>()

    val ready: Boolean get() = eq != null
    val bandTotal: Int get() = bandCount
    fun freqHz(index: Int): Int = freqs.getOrElse(index) { 0 }

    /** 挂到某个音频会话；session 变了（系统重建播放器）要重挂 */
    fun attach(sid: Int) {
        if (sid <= 0) return
        if (sid == session && eq != null) return
        release()
        session = sid
        try {
            val e = Equalizer(0, sid)
            bandCount = e.numberOfBands.toInt()
            val range = e.bandLevelRange
            loMb = range[0].toInt()
            hiMb = range[1].toInt()
            freqs.clear()
            for (i in 0 until bandCount) {
                // 系统返回的是毫赫兹，换成 Hz 给界面显示
                freqs.add((e.getCenterFreq(i.toShort()) / 1000).coerceAtLeast(0))
            }
            eq = e
        } catch (t: Throwable) {
            Log.w(TAG, "Equalizer 不可用", t)
            eq = null
        }
        try {
            bass = BassBoost(0, sid)
        } catch (t: Throwable) {
            Log.w(TAG, "BassBoost 不可用", t)
            bass = null
        }
        applyAll()
    }

    /**
     * 界面 0–100 → 系统毫贝。
     * 以前是 lo + span*(v/100)，量程对称时 50 刚好是 0dB，但个别机型量程不对称
     * （比如 −1500…0），50 档会变成 −750 毫贝，界面写的"中间是 0dB"就是错的。
     */
    private fun mbOf(ui: Int): Short {
        val v = ui.coerceIn(0, 100)
        val mb = when {
            v == 50 -> 0
            v < 50 -> (loMb * (50 - v) / 50.0).toInt()
            else -> (hiMb * (v - 50) / 50.0).toInt()
        }
        return mb.coerceIn(loMb, hiMb).toShort()
    }

    /** 把设置里的电平和开关推到效果器上 */
    fun applyAll() {
        val s = App.settings
        val e = eq
        if (e != null && bandCount > 0) {
            runCatching { e.enabled = s.eqEnabled }
            val levels = s.eqBands
            for (i in 0 until bandCount) {
                val ui = levels.getOrNull(i) ?: 50
                runCatching { e.setBandLevel(i.toShort(), mbOf(ui)) }
            }
        }
        bass?.let {
            runCatching {
                it.enabled = s.bassBoost > 0
                it.setStrength(s.bassBoost.coerceIn(0, 1000).toShort())
            }
        }
    }

    /** 单段改值：写回设置并立即生效 */
    fun setBand(index: Int, ui: Int) {
        val levels = App.settings.eqBands.toMutableList()
        while (levels.size < bandCount) levels.add(50)
        if (index !in levels.indices) return
        val v = ui.coerceIn(0, 100)
        if (levels[index] == v) return
        levels[index] = v
        App.settings.eqBands = levels
        val e = eq ?: return
        runCatching { e.setBandLevel(index.toShort(), mbOf(ui)) }
    }

    /**
     * 拖动中的实时预览：只推效果器，不写设置。
     * 滑块每动一下都回调一次（一次拖动几十次），以前每次都 `App.settings.eqBands = …`
     * 是一次 SharedPreferences edit + apply，拖一个滑块就在主线程上写几十遍盘，还会顺带
     * 让"读电平"的路径反复 split 解析。松手时再由 setBand/setBass 落盘。
     */
    fun previewBand(index: Int, ui: Int) {
        val e = eq ?: return
        if (index < 0 || index >= bandCount) return
        runCatching { e.setBandLevel(index.toShort(), mbOf(ui)) }
    }

    /** 低音增强的拖动预览，同上：只推效果器不写盘 */
    fun previewBass(strength: Int) {
        val b = bass ?: return
        val v = strength.coerceIn(0, 1000)
        runCatching {
            b.enabled = v > 0
            b.setStrength(v.toShort())
        }
    }

    /**
     * @return 是否真的作用到了效果器。
     * 以前 eq 还是 null（播放器还没建立音频会话）时也照样写设置，
     * 界面显示"已开启"但一点效果都没有，用户只会觉得这个开关是坏的。
     */
    fun setEnabled(on: Boolean): Boolean {
        if (!on) {
            App.settings.eqEnabled = false
            runCatching { eq?.enabled = false }
            return true
        }
        if (eq == null) {
            // 还没挂会话就先挂一次（播放器已存在但还没播过时 audioSessionId 是 -1，attach 会自己返回）
            PlayerHub.exoOrNull?.audioSessionId?.takeIf { it > 0 }?.let { attach(it) }
        }
        val e = eq
        if (e == null) {
            App.settings.eqEnabled = false
            return false
        }
        // 先让效果器真的开起来，成功了才写设置。以前是先写设置再尝试，
        // 赋值抛异常时设置已经是 true，界面/设置页都显示"已开启"，实际一点效果没有
        val ok = runCatching { e.enabled = true }.isSuccess
        App.settings.eqEnabled = ok
        return ok
    }

    /**
     * @return 是否真的作用到了效果器。没挂上音频会话却把设置写成"增强 30%"，
     * 界面和设置页都会显示已增强，实际一点变化都没有。
     */
    fun setBass(strength: Int): Boolean {
        val v = strength.coerceIn(0, 1000)
        if (v > 0 && bass == null) {
            PlayerHub.exoOrNull?.audioSessionId?.takeIf { it > 0 }?.let { attach(it) }
        }
        if (v > 0 && bass == null) {
            // 挂不上就回滚设置，别留一个假的"已增强"
            App.settings.bassBoost = 0
            return false
        }
        // 同上：v == 0 时是"关闭"，关不掉也无所谓，所以只有开启才要求真的成功
        val ok = runCatching {
            bass?.enabled = v > 0
            bass?.setStrength(v.toShort())
        }.isSuccess
        if (v > 0 && !ok) {
            App.settings.bassBoost = 0
            return false
        }
        App.settings.bassBoost = v
        return ok
    }

    /** 预设按「段序号占比」生成曲线，这样 5 段、10 段机器上形状一致 */
    fun applyPreset(preset: Int) {
        if (bandCount <= 0) return
        val vals = IntArray(bandCount) { i ->
            val x = if (bandCount == 1) 0.5f else i.toFloat() / (bandCount - 1)
            when (preset) {
                0 -> 50                                   // 平直
                1 -> (50 + 22 * kotlin.math.sin(x * Math.PI)).toInt()          // 流行：中间抬
                2 -> {                                    // 摇滚：两头翘
                    val v = 50 + 26 * (kotlin.math.abs(x - 0.5f) * 2) - 8
                    v.toInt()
                }
                3 -> (50 + 40 * (1 - x)).toInt()           // 低音：越靠低频越高
                // 人声：中频抬起来、高频略收（以前这条是把低频抬高，和「人声」完全相反）
                4 -> (50 + 22 * kotlin.math.sin(Math.PI * x) - 10 * x).toInt()
                else -> 50
            }.coerceIn(0, 100)
        }
        App.settings.eqBands = vals.toList()
        // 直接用手上的 vals 推给效果器。以前走 applyAll()，它刚写完盘又立刻把同一份
        // 设置从 SharedPreferences 读回来（split 解析一遍）——点一次预设多一次无谓读写
        val e = eq
        if (e != null) {
            for (i in 0 until minOf(bandCount, vals.size)) {
                runCatching { e.setBandLevel(i.toShort(), mbOf(vals[i])) }
            }
            runCatching { e.enabled = App.settings.eqEnabled }
        }
    }

    fun release() {
        runCatching { eq?.release() }
        runCatching { bass?.release() }
        eq = null
        bass = null
        session = 0
        bandCount = 0
        freqs.clear()
    }
}
