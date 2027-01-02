package cc.fornow.music.ui

import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import cc.fornow.music.play.Eq
import cc.fornow.music.play.PlayerHub

/**
 * 均衡器面板：段数按设备实际的来（多数机器 5 段），再加一条低音增强。
 * 没有系统均衡器的机器直接告知不可用，不摆一堆无效滑块。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
object EqPanel {

    /** 低音增强挂不上只提示一次，不然拖一下弹一次 */
    private var bassWarned = false

    fun show(activity: AppCompatActivity) {
        // 只用已存在的播放器：以前这里调 PlayerHub.player()，没播过歌时为了"看一眼能不能用"
        // 就顺手 new 了一条完整解码链（还占着音频资源），和项目里"别为了读状态创建播放器"相违
        val existing = PlayerHub.exoOrNull
        if (!Eq.ready && existing != null && existing.audioSessionId > 0) {
            Eq.attach(existing.audioSessionId)
        }
        if (!Eq.ready) {
            Dialogs.toast(
                activity,
                if (existing == null || existing.audioSessionId <= 0)
                    "先随便放一首歌，音频会话建立后才能开均衡器"
                else
                    "这台设备的系统没有提供可用的均衡器（部分机型会禁用 AudioEffect）"
            )
            return
        }

        val ctx = activity
        val dp = { v: Int -> (v * ctx.resources.displayMetrics.density).toInt() }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(8), dp(18), dp(6))
        }

        val enable = MaterialSwitch(ctx).apply {
            text = "启用均衡器"
            textSize = 14f
            isChecked = cc.fornow.music.App.settings.eqEnabled
            setPadding(0, dp(4), 0, dp(6))
            setOnCheckedChangeListener { btn, checked ->
                if (checked && !Eq.setEnabled(true)) {
                    // 挂不上效果器就把开关退回去，别显示"已开启"却没声音变化
                    Dialogs.toast(
                        ctx,
                        "没能启用均衡器：先播放一首歌，等音频会话建立后再试"
                    )
                    btn.isChecked = false
                } else if (!checked) {
                    Eq.setEnabled(false)
                }
            }
        }
        box.addView(enable)

        val presetRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.START
        }
        val presets = listOf("平直", "流行", "摇滚", "低音", "人声")
        val bandBars = ArrayList<SeekBar>()
        presets.forEachIndexed { index, label ->
            val btn = TextView(ctx).apply {
                text = label
                textSize = 12.5f
                setPadding(dp(10), dp(6), dp(10), dp(6))
                setTextColor(0xFFE8E8EE.toInt())
                setOnClickListener {
                    Eq.applyPreset(index)
                    // 开关本来就是开的时候赋值不会再触发监听，这里才需要自己启一次；
                    // 以前是无条件再调一遍 setEnabled，等于每次都多挂一次效果器
                    if (!enable.isChecked) enable.isChecked = true
                    else if (!Eq.setEnabled(true)) {
                        Dialogs.toast(ctx, "预设已保存，但均衡器还没生效：先播放一首歌再试")
                    }
                    syncBars(bandBars)
                }
            }
            presetRow.addView(btn)
        }
        box.addView(presetRow)

        val levels = cc.fornow.music.App.settings.eqBands
        for (i in 0 until Eq.bandTotal) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(6), 0, 0)
            }
            val hz = Eq.freqHz(i)
            val label = TextView(ctx).apply {
                text = if (hz >= 1000) String.format(java.util.Locale.US, "%.0f kHz", hz / 1000f)
                else "$hz Hz"
                textSize = 11.5f
                setTextColor(0xFF83838E.toInt())
            }
            val bar = SeekBar(ctx).apply {
                max = 100
                progress = levels.getOrNull(i) ?: 50
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, value: Int, fromUser: Boolean) {
                        if (!fromUser) return
                        // 拖动中只预览，不写设置（以前每动一格就落一次 SharedPreferences）
                        Eq.previewBand(i, value)
                        if (!enable.isChecked) {
                            enable.isChecked = true
                            Eq.setEnabled(true)
                        }
                    }

                    override fun onStartTrackingTouch(sb: SeekBar?) {}

                    override fun onStopTrackingTouch(sb: SeekBar?) {
                        // 松手时把最终值落进设置：中途被系统打断也不会丢
                        sb?.let { Eq.setBand(i, it.progress) }
                    }
                })
            }
            bandBars.add(bar)
            row.addView(label)
            row.addView(
                bar, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
            box.addView(row)
        }

        val bassLabel = TextView(ctx).apply {
            text = "低音增强"
            textSize = 11.5f
            setTextColor(0xFF83838E.toInt())
            setPadding(0, dp(10), 0, 0)
        }
        val bassBar = SeekBar(ctx).apply {
            max = 1000
            progress = cc.fornow.music.App.settings.bassBoost
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, value: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    // 拖动中只预览；以前每动一格调一次 setBass，拖动一次写几十遍设置
                    Eq.previewBass(value)
                }

                override fun onStartTrackingTouch(sb: SeekBar?) {}

                override fun onStopTrackingTouch(sb: SeekBar?) {
                    val v = sb?.progress ?: return
                    if (!Eq.setBass(v) && v > 0) {
                        // 这台机器挂不上 BassBoost：滑块退回去，并说清原因（只提示一次）
                        sb.progress = 0
                        if (!bassWarned) {
                            bassWarned = true
                            Dialogs.toast(ctx, "这台机型没能挂上低音增强效果器，先开始播一首歌再试")
                        }
                    }
                }
            })
        }
        box.addView(bassLabel)
        box.addView(bassBar)

        val tip = TextView(ctx).apply {
            text = "滑块中间是 0dB，往右加强、往左削弱；低音增强为系统效果，部分机型调整幅度不明显。"
            textSize = 11f
            setTextColor(0xFF83838E.toInt())
            setPadding(0, dp(6), 0, 0)
        }
        box.addView(tip)

        val scroll = ScrollView(ctx).apply {
            addView(box)
            isFillViewport = false
        }
        val dlg = MaterialAlertDialogBuilder(ctx)
            .setTitle("均衡器（${Eq.bandTotal} 段）")
            .setView(scroll)
            .setPositiveButton("完成", null)
            .setNegativeButton("恢复默认") { _, _ ->
                Eq.applyPreset(0)
                Eq.setBass(0)
                bassBar.progress = 0
                syncBars(bandBars)
            }
            .create()
        // 滑块只在松手（onStopTrackingTouch）时落设置。手指还按着就直接点「完成」、或按返回键
        // 关掉面板时，松手事件不一定来，那段拖动就只剩预览，下次打开又回到旧位置。
        // 关面板时统一补一次，把当前所有位置落进设置
        dlg.setOnDismissListener {
            bandBars.forEachIndexed { i, bar -> Eq.setBand(i, bar.progress) }
            Eq.setBass(bassBar.progress)
        }
        dlg.show()
    }

    private fun syncBars(bars: List<SeekBar>) {
        val levels = cc.fornow.music.App.settings.eqBands
        bars.forEachIndexed { i, bar -> bar.progress = levels.getOrNull(i) ?: 50 }
    }
}
