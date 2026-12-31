package cc.fornow.music.play

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import cc.fornow.music.data.Lyrics
import cc.fornow.music.data.Track
import kotlinx.coroutines.launch

/**
 * 桌面歌词：一个悬浮在其他应用之上的单行歌词条。
 *
 * 挂在 PlaybackService 的进程里，靠 500ms 的 ticker 跟播放位置走；
 * 没有时间轴歌词时退化成「♪ 歌名 - 歌手」，不会留一块空白。
 */
object DesktopLyrics {

    private const val PREFS = "xy_music_overlay"
    private const val KEY_X = "x"
    private const val KEY_Y = "y"

    private var wm: WindowManager? = null
    private var view: TextView? = null
    private var params: WindowManager.LayoutParams? = null
    private var appCtx: Context? = null
    private val handler = Handler(Looper.getMainLooper())

    /** 当前曲目的解析结果，换歌时重算一次，不要每 500ms 重新解析整份 LRC */
    private var linesKey: String? = null
    private var lines: List<Lyrics.Line> = emptyList()
    private var lastText: String? = null

    val isShowing: Boolean get() = view != null

    fun canDraw(ctx: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 23) Settings.canDrawOverlays(ctx) else true

    /** @return 是否真的把浮窗挂上去了（没权限/系统拒绝 addView 都是 false） */
    @SuppressLint("ClickableViewAccessibility")
    fun show(ctx: Context): Boolean {
        if (isShowing) return true
        if (!canDraw(ctx)) return false
        val c = ctx.applicationContext
        appCtx = c
        // 上一次收起时留下的解析结果/取色键必须清掉：不清的话同一首歌重新打开时
        // applyColor 会因为 key 没变直接 return，文字一直是白色，看起来像"主色不灵了"
        linesKey = null
        lines = emptyList()
        lastText = null
        colorKey = null
        lastScreenW = 0
        lastScreenH = 0
        val manager = c.getSystemService(Context.WINDOW_SERVICE) as WindowManager

        val tv = TextView(c).apply {
            setTextColor(Color.WHITE)
            textSize = cc.fornow.music.App.settings.overlayFontSize.toFloat().also { appliedFont = it }
            gravity = Gravity.CENTER
            maxLines = 2
            // 长句超过两行时以前是硬切（没有省略号），看着像歌词本身就断了；
            // 给个「…」，用户才知道后面还有
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(c, 14), dp(c, 8), dp(c, 14), dp(c, 8))
            background = GradientDrawable().apply {
                cornerRadius = dp(c, 16).toFloat()
                setColor(0xB3000000.toInt())
            }
            // 纯黑背景上看着也清楚
            setShadowLayer(6f, 0f, 2f, 0xFF000000.toInt())
            text = "桌面歌词已开启"
        }
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= 26)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else
                @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            val sp = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val dm = c.resources.displayMetrics
            // 上次可能是横屏/小屏保存的位置，这里夹进当前屏幕，避免浮窗落在屏幕外找不回来
            x = sp.getInt(KEY_X, dp(c, 24)).coerceIn(0, (dm.widthPixels - dp(c, 120)).coerceAtLeast(0))
            y = sp.getInt(KEY_Y, dp(c, 160)).coerceIn(0, (dm.heightPixels - dp(c, 60)).coerceAtLeast(0))
        }

        var downX = 0f
        var downY = 0f
        var lastTapAt = 0L
        var startX = 0
        var startY = 0
        var moved = false
        /** 按下时刻：浮窗盖住了界面，长按一下回到播放页比去通知栏点更快 */
        var downAt = 0L
        tv.setOnTouchListener { v: View, e: MotionEvent ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX
                    downY = e.rawY
                    startX = lp.x
                    startY = lp.y
                    moved = false
                    downAt = android.os.SystemClock.uptimeMillis()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - downX).toInt()
                    val dy = (e.rawY - downY).toInt()
                    if (kotlin.math.abs(dx) > dp(c, 6) || kotlin.math.abs(dy) > dp(c, 6)) moved = true
                    if (moved) {
                        val dm = c.resources.displayMetrics
                        // 夹在屏幕内：拖出边界等于把浮窗弄丢
                        lp.x = (startX + dx).coerceIn(0, (dm.widthPixels - v.width).coerceAtLeast(0))
                        lp.y = (startY + dy).coerceIn(0, (dm.heightPixels - v.height).coerceAtLeast(0))
                        runCatching { manager.updateViewLayout(v, lp) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) {
                        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                            .putInt(KEY_X, lp.x).putInt(KEY_Y, lp.y).apply()
                    } else if (android.os.SystemClock.uptimeMillis() - downAt >= 600L) {
                        // 长按回到播放页：浮窗本身吃掉了全部触摸事件，系统的长按监听不会触发，
                        // 只能自己按按下时长判断。不移动才算长按，拖完手松开不会误跳
                        lastTapAt = 0L
                        runCatching {
                            c.startActivity(
                                Intent(c, cc.fornow.music.ui.PlayerActivity::class.java)
                                    .addFlags(
                                        Intent.FLAG_ACTIVITY_NEW_TASK or
                                            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                                    )
                            )
                        }
                    } else {
                        // 因为 onTouch 里吃掉了事件，长按监听不会触发，这里自己做双击收起
                        val now = System.currentTimeMillis()
                        if (now - lastTapAt < 350) {
                            lastTapAt = 0L
                            hide(byUser = true)
                            cc.fornow.music.ui.Dialogs.toast(c, "桌面歌词已收起（播放页「更多」里可重新打开）")
                        } else {
                            lastTapAt = now
                        }
                    }
                    true
                }
                else -> false
            }
        }
        try {
            manager.addView(tv, lp)
        } catch (e: Exception) {
            return false
        }
        wm = manager
        view = tv
        params = lp
        handler.removeCallbacks(ticker)
        handler.post(ticker)
        return true
    }

    /** @param byUser 用户主动收起：同时把设置关掉，否则下次起服务又自己弹出来 */
    fun hide(byUser: Boolean = false) {
        if (byUser) cc.fornow.music.App.settings.desktopLyrics = false
        handler.removeCallbacks(ticker)
        val v = view
        val m = wm
        view = null
        wm = null
        params = null
        linesKey = null
        lines = emptyList()
        lastText = null
        colorKey = null
        lastScreenW = 0
        lastScreenH = 0
        if (v != null && m != null) runCatching { m.removeView(v) }
    }

    /** 设置变了（字号/取色）或切歌后，让浮窗立刻按新设置重画一次 */
    /**
     * 浮窗位置复位。横竖屏切换、换到小屏、或手滑拖到边角之后，浮窗常常"找不回来"：
     * 位置存在独立 SP 里，只能靠再拖一次救回来。这里清掉存的位置并拉回默认点。
     * @return 浮窗当前是否在显示（没显示时只清记录，下次打开就是默认位置）
     */
    fun resetPosition(): Boolean {
        val c = appCtx ?: return false
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove(KEY_X).remove(KEY_Y).apply()
        val lp = params
        val v = view
        val w = wm
        if (lp != null && v != null && w != null) {
            lp.x = dp(c, 24)
            lp.y = dp(c, 160)
            runCatching { w.updateViewLayout(v, lp) }
        }
        return isShowing
    }

    fun refreshNow() {
        if (!isShowing) return
        view?.textSize = cc.fornow.music.App.settings.overlayFontSize.toFloat()
        // 取色开关刚被打开时，同一首歌的 colorKey 没变，必须清掉才会重新算主色
        colorKey = null
        lastText = null
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    private val ticker = object : Runnable {
        override fun run() {
            val c = appCtx ?: return
            // 这里一旦抛异常，下面那句 postDelayed 就不会执行，ticker 链断掉，
            // 浮窗从此永远停在某一句——异常吞掉也要把下一次排上
            runCatching { update(c) }
            if (view != null) handler.postDelayed(this, 500)
        }
    }

    private var lastScreenW = 0
    private var lastScreenH = 0

    /** 已经贴到浮窗上的字号（sp）：设置页改字号只调 refreshNow()，不重新 show() */
    private var appliedFont = 0f

    private fun update(ctx: Context) {
        val tv = view ?: return
        // 字号只在 show() 里设过一次：以前在设置里改完字号，浮窗上的字一点没变，
        // 必须关掉桌面歌词再开才生效。这里按变化补上（每 500ms 无条件 setTextSize
        // 会触发重新测量，所以只在真的变了才设）
        val wantFont = cc.fornow.music.App.settings.overlayFontSize.toFloat()
        if (appliedFont != wantFont) {
            appliedFont = wantFont
            tv.textSize = wantFont
        }
        // 横竖屏切换、分屏、改分辨率后，上次保存的坐标可能已经在屏幕外——
        // 浮窗一旦被拖出可视区就再也点不到了，所以屏幕尺寸一变就夹回来
        val dm0 = ctx.resources.displayMetrics
        if (dm0.widthPixels != lastScreenW || dm0.heightPixels != lastScreenH) {
            lastScreenW = dm0.widthPixels
            lastScreenH = dm0.heightPixels
            clampInto(tv, dm0)
        }
        val track = PlayerHub.current(ctx)
        if (track == null) {
            // 队列空/服务刚起时别把浮窗清成一条空黑条，给个占位
            if (lastText != "♪ 小羽音乐") {
                lastText = "♪ 小羽音乐"
                tv.text = lastText
                tv.setTextColor(Color.WHITE)
                colorKey = null
            }
            return
        }
        // 键直接用歌词原文：以前用 hashCode 拼键，两份不同歌词撞哈希时
        // 这里会继续用上一首的解析结果，浮窗就滚着别人的词（偏移也在 pos 里单独算，
        // 放进键里只会让每次校准都白重解析一遍）
        val raw = track.lyricsRaw
        if (raw != linesKey) {
            linesKey = raw
            lines = Lyrics.parseCached(raw)
        }
        val text = if (lines.isEmpty()) {
            "♪ ${track.displayTitle} - ${track.displayArtist}"
        } else {
            // 偏移为正 = 歌词提前，于是用「位置 - 偏移」去比对时间轴
            // 只用已存在的播放器：浮窗在跑时这里必然有播放器，但不要为了读位置创建它
            val pos = (PlayerHub.exoOrNull?.currentPosition ?: 0L) - cc.fornow.music.util.lyricOffsetOf(track)
            val idx = Lyrics.indexAt(lines, pos)
            // 还没到第一句时显示「♪ 前奏」：以前这里退成第一句歌词，一开播就把第一句
            // 一直挂着，用户会以为歌词不滚（通知栏那边是「♪ 前奏」，两处也对不上）
            when {
                idx < 0 -> "♪ 前奏"
                else -> lines[idx].text.ifBlank { "♪ 间奏" }
            }
        }
        if (text != lastText) {
            lastText = text
            tv.text = text
            // 换成更长的句子后浮窗会变宽/变高，x/y 还是上一句夹过的值，
            // 右边和下边就可能被推出屏幕，只能等这一帧测量完再夹一次
            handler.post {
                val v = view ?: return@post
                clampInto(v, ctx.resources.displayMetrics)
            }
        }
        // 取色不要跟着"文字变没变"走：切到另一首歌时若当前句文字恰好一样
        // （都是「♪ 前奏」或同一句副歌），颜色就会停在上一首的
        applyColor(tv, track)
    }

    /** 取色只在换歌时算一次，别每 500ms 解一遍封面 */
    private var colorKey: String? = null

    private fun applyColor(tv: TextView, track: Track) {
        if (!cc.fornow.music.App.settings.overlayAccent) {
            tv.setTextColor(Color.WHITE)
            colorKey = null
            return
        }
        val key = track.path + "|" + track.meta?.coverPath.orEmpty() + "|" + track.albumId
        if (key == colorKey) return
        colorKey = key
        val app = appCtx ?: return
        cc.fornow.music.App.scope.launch {
            val color = cc.fornow.music.util.Skin.accentFor(app, track)
            handler.post {
                if (colorKey == key) view?.setTextColor(color)
            }
        }
    }

    /** 把浮窗夹回当前屏幕内 */
    private fun clampInto(tv: TextView, dm: android.util.DisplayMetrics) {
        val lp = params ?: return
        // 刚 addView 完的那一帧控件还没测量，width/height 都是 0：
        // 这时按屏幕尺寸夹一次会把 x/y 全算成 0，浮窗直接跳到左上角，
        // 用户攒下的位置感（拖到哪里就停在哪里）当场丢掉。等测量完下一次 tick 再夹
        if (tv.width <= 0 || tv.height <= 0) {
            lastScreenW = 0
            lastScreenH = 0
            return
        }
        val x0 = lp.x
        val y0 = lp.y
        lp.x = lp.x.coerceIn(0, (dm.widthPixels - tv.width).coerceAtLeast(0))
        lp.y = lp.y.coerceIn(0, (dm.heightPixels - tv.height).coerceAtLeast(0))
        if (lp.x != x0 || lp.y != y0) runCatching { wm?.updateViewLayout(tv, lp) }
    }

    private fun dp(ctx: Context, v: Int): Int =
        (v * ctx.resources.displayMetrics.density).toInt()
}
