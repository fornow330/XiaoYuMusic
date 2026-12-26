package cc.fornow.music.util

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView

/**
 * 全 App 主题色：跟着当前播放封面主色走，没封面/没歌就是默认紫。
 *
 * 为什么不是改资源：`@color/accent` 是编译期引用，运行时改不了 Resources；
 * 引 Material You 的动态取色又要 API 31+。这里的做法是给需要跟着变色的控件
 * 在布局里打一个 tag（accent_text / accent_tint / accent_bg / accent_progress），
 * 页面每次 onResume 递归扫一遍按当前主色重染。一次遍历几十个 View，成本可忽略，
 * 好处是换色逻辑只在一个地方，XML 里怎么写都不用管运行时颜色。
 */
object Themer {

    const val TAG_TEXT = "accent_text"
    const val TAG_TINT = "accent_tint"
    const val TAG_BG = "accent_bg"
    const val TAG_PROGRESS = "accent_progress"

    private const val SP = "xy_music"
    private const val KEY = "theme_accent"

    /** 默认紫，和 Skin.DEFAULT 一致 */
    const val DEFAULT = 0xFFB6A2FF.toInt()

    @Volatile
    private var cur: Int = DEFAULT
    private var loaded = false

    val accent: Int get() = cur

    /** 冷启动先读上次的主色，界面不会先紫一下再跳 */
    fun load(ctx: Context) {
        if (loaded) return
        loaded = true
        cur = ctx.getSharedPreferences(SP, Context.MODE_PRIVATE).getInt(KEY, DEFAULT)
    }

    fun set(ctx: Context, color: Int) {
        loaded = true
        if (color == cur) return
        cur = color
        ctx.getSharedPreferences(SP, Context.MODE_PRIVATE).edit().putInt(KEY, color).apply()
    }

    /** 半透明版本，用于 ripple / 光晕这类需要淡一点的场合 */
    fun withAlpha(a: Int): Int =
        Color.argb(a, Color.red(cur), Color.green(cur), Color.blue(cur))

    fun tintTree(root: View?) {
        if (root == null) return
        apply(root)
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) tintTree(root.getChildAt(i))
        }
    }

    private fun apply(v: View) {
        when (v.tag) {
            TAG_TEXT -> (v as? TextView)?.setTextColor(cur)
            TAG_TINT -> (v as? ImageView)?.imageTintList = ColorStateList.valueOf(cur)
            TAG_BG -> v.backgroundTintList = ColorStateList.valueOf(cur)
            TAG_PROGRESS -> {
                val tint = ColorStateList.valueOf(cur)
                when (v) {
                    is SeekBar -> {
                        v.progressTintList = tint
                        v.thumbTintList = tint
                    }
                    is ProgressBar -> {
                        v.progressTintList = tint
                        v.indeterminateTintList = tint
                    }
                }
            }
        }
    }
}
