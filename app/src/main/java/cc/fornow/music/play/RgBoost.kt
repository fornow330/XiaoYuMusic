package cc.fornow.music.play

import android.media.audiofx.LoudnessEnhancer
import kotlin.math.log10

/**
 * 回放增益的「正增益」补偿。
 *
 * ExoPlayer 的 volume 上限就是 1.0，而 `PlayerHub.applyVolume` 里写着
 * `coerceIn(0f, 1f)`：`ReplayGain.factorOf` 算出来的 +6dB 会被这一行直接吃掉。
 * 结果"回放增益"从一开始就只降不升 —— 响的那一半专辑（恰恰是随机播放里最炸耳、
 * 最该压下来的）完全没被处理，`factorOf` 里那个 3.0 上限也一直是死代码。
 *
 * 超出 1.0 的部分改由系统 LoudnessEnhancer 施加：它按音频会话挂，
 * 与 volume 是相乘叠加的关系，两者可以同时用。
 * 上限压到 +6dB：ReplayGain 里 ±12dB 以上多见于整轨增益或者干脆是写错了，
 * 真按原值放开会实实在在炸喇叭（`factorOf` 的注释里也写了这层顾虑）。
 *
 * 设备不支持/被别的应用占满效果槽时构造会抛，这里全部 runCatching 兜住：
 * 失败就退回"只有衰减"的老行为，不会影响播放。
 */
object RgBoost {

    /** +6dB，单位是 mB（LoudnessEnhancer 用 1/100 dB） */
    private const val MAX_MB = 600

    private var session = 0
    private var enh: LoudnessEnhancer? = null
    /** 想要的增益（mB）。会话还没到时先记下，挂上那一刻再应用 */
    private var wantMb = 0

    /** 音频会话变了就重挂。与均衡器互不影响，可以同时挂在同一个会话上 */
    fun attach(sid: Int) {
        if (sid <= 0) return
        if (sid == session && enh != null) return
        release()
        session = sid
        enh = runCatching { LoudnessEnhancer(sid) }.getOrNull()
        apply()
    }

    /**
     * @param f 期望的总放大倍数（已经乘过淡入淡出/渐弱），<=1 表示不需要补偿。
     *          和 volume 一样是每 120ms 会被调一次的路径，所以只在数值真的变了才下发。
     */
    fun setGain(f: Float) {
        val mb = if (f <= 1f) 0 else {
            val db = 20.0 * log10(f.toDouble())
            (db * 100.0).toInt().coerceIn(0, MAX_MB)
        }
        if (mb == wantMb) return
        wantMb = mb
        apply()
    }

    private fun apply() {
        val e = enh ?: return
        runCatching {
            e.setTargetGain(wantMb)
            e.setEnabled(wantMb > 0)
        }
    }

    fun release() {
        runCatching { enh?.release() }
        enh = null
        session = 0
    }
}
