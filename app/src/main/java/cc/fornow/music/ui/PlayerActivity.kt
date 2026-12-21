package cc.fornow.music.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.PopupMenu
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import cc.fornow.music.R
import cc.fornow.music.data.Library
import cc.fornow.music.data.Track
import cc.fornow.music.play.PlayerHub
import cc.fornow.music.util.fmtTime
import cc.fornow.music.util.isUnknown
import cc.fornow.music.util.loadCover

class PlayerActivity : AppCompatActivity() {

    private lateinit var cover: ImageView
    private lateinit var title: TextView
    private lateinit var artist: TextView
    private lateinit var seek: SeekBar
    private lateinit var curTime: TextView
    private lateinit var totalTime: TextView
    private lateinit var btnPlay: ImageButton
    private lateinit var btnPrev: ImageButton
    private lateinit var btnNext: ImageButton
    private lateinit var btnShuffle: ImageButton
    private lateinit var btnRepeat: ImageButton
    private lateinit var btnMore: ImageButton
    private lateinit var btnLyrics: TextView
    private lateinit var btnInfo: TextView
    private lateinit var btnEnrich: TextView

    private val handler = Handler(Looper.getMainLooper())
    private var dragging = false
    private var coverKey: String? = null
    /** 队列为空会直接 finish()，此时视图还没建，onStart 里不能再碰控件 */
    private var inited = false

    private val listener = object : Player.Listener {
        override fun onEvents(player: Player, events: Player.Events) {
            syncUi()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            restartTicker()
        }

        override fun onPlayerError(error: PlaybackException) {
            Dialogs.toast(this@PlayerActivity, "这首歌无法播放（${error.errorCodeName}），可能格式不受支持")
            syncUi()
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            syncProgress()
            // 暂停时不必每 500ms 空转一次；恢复播放会重新起表
            if (inited && PlayerHub.player(this@PlayerActivity).isPlaying) handler.postDelayed(this, 500)
        }
    }

    private fun restartTicker() {
        handler.removeCallbacks(ticker)
        if (inited) handler.post(ticker)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        volumeControlStream = android.media.AudioManager.STREAM_MUSIC

        // 进程被杀后从通知点进来，队列是空的，直接退回去，不留一个空壳页面
        if (PlayerHub.current(this) == null) {
            finish()
            return
        }

        setContentView(R.layout.activity_player)

        cover = findViewById(R.id.cover)
        title = findViewById(R.id.title)
        artist = findViewById(R.id.artist)
        seek = findViewById(R.id.seek)
        curTime = findViewById(R.id.curTime)
        totalTime = findViewById(R.id.totalTime)
        btnPlay = findViewById(R.id.btnPlay)
        btnPrev = findViewById(R.id.btnPrev)
        btnNext = findViewById(R.id.btnNext)
        btnShuffle = findViewById(R.id.btnShuffle)
        btnRepeat = findViewById(R.id.btnRepeat)
        btnMore = findViewById(R.id.btnMore)
        btnLyrics = findViewById(R.id.btnLyrics)
        btnInfo = findViewById(R.id.btnInfo)
        btnEnrich = findViewById(R.id.btnEnrich)
        inited = true
        val playerRoot = findViewById<View>(R.id.cover).parent as View
        val baseTop = playerRoot.paddingTop
        val baseBottom = playerRoot.paddingBottom

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.cover)) { v, insets ->
            val parent = v.parent as? View
            if (parent != null) {
                val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
                parent.setPadding(
                    parent.paddingLeft,
                    baseTop + bars.top,
                    parent.paddingRight,
                    baseBottom + bars.bottom
                )
            }
            insets
        }

        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }
        btnPlay.setOnClickListener { PlayerHub.toggle(this); syncUi() }
        btnPrev.setOnClickListener { PlayerHub.prev(this) }
        btnNext.setOnClickListener { PlayerHub.next(this) }

        btnShuffle.setOnClickListener {
            val p = PlayerHub.player(this)
            p.shuffleModeEnabled = !p.shuffleModeEnabled
            syncUi()
        }
        btnRepeat.setOnClickListener {
            val p = PlayerHub.player(this)
            p.repeatMode = when (p.repeatMode) {
                Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                else -> Player.REPEAT_MODE_OFF
            }
            syncUi()
        }

        btnLyrics.setOnClickListener {
            currentTrack()?.let { Dialogs.showLyrics(this, it) { afterMetaChanged() } }
        }
        btnInfo.setOnClickListener {
            currentTrack()?.let { Dialogs.showInfo(this, it) { afterMetaChanged() } }
        }
        btnEnrich.setOnClickListener {
            currentTrack()?.let { Dialogs.enrich(this, it) { afterMetaChanged() } }
        }
        btnMore.setOnClickListener { showMore() }

        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) curTime.text = fmtTime(progress.toLong() * 1000)
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {
                dragging = true
            }

            override fun onStopTrackingTouch(sb: SeekBar?) {
                dragging = false
                val p = PlayerHub.player(this@PlayerActivity)
                p.seekTo((sb?.progress ?: 0).toLong() * 1000)
            }
        })
    }

    private fun currentTrack(): Track? = PlayerHub.current(this)

    private fun afterMetaChanged() {
        Library.refreshMeta()
        syncUi()
    }

    private fun showMore() {
        val t = currentTrack() ?: return
        val popup = PopupMenu(this, btnMore)
        popup.menu.add(0, 1, 0, "补全信息")
        popup.menu.add(0, 2, 1, "歌曲信息")
        popup.menu.add(0, 3, 2, "查看歌词")
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> Dialogs.enrich(this, t) { afterMetaChanged() }
                2 -> Dialogs.showInfo(this, t) { afterMetaChanged() }
                3 -> Dialogs.showLyrics(this, t) { afterMetaChanged() }
            }
            true
        }
        runCatching { popup.show() }
    }

    private fun syncUi() {
        if (!inited) return
        val p = PlayerHub.player(this)
        val t = currentTrack()
        if (t != null) {
            title.text = t.displayTitle
            val parts = ArrayList<String>()
            parts.add(t.displayArtist)
            // displayAlbum 在没专辑时会兜底成"未知专辑"，别把它当专辑名显示出来
            if (!isUnknown(t.meta?.album ?: t.album)) parts.add(t.displayAlbum)
            if (t.displayYear > 0) parts.add(t.displayYear.toString())
            artist.text = parts.joinToString(" · ")
            val key = t.path + "|" + t.meta?.coverPath.orEmpty()
            if (key != coverKey) {
                coverKey = key
                cover.loadCover(t)
            }
        }
        btnPlay.setImageResource(if (PlayerHub.isActiveNow()) R.drawable.ic_pause else R.drawable.ic_play)
        btnShuffle.setColorFilter(
            if (p.shuffleModeEnabled) 0xFFB6A2FF.toInt() else 0xFF83838E.toInt()
        )
        btnRepeat.setColorFilter(
            when (p.repeatMode) {
                Player.REPEAT_MODE_OFF -> 0xFF83838E.toInt()
                else -> 0xFFB6A2FF.toInt()
            }
        )
        val duration = if (p.duration > 0) p.duration else (t?.duration ?: 0L)
        totalTime.text = fmtTime(duration)
        if (!dragging) seek.max = (duration / 1000).toInt().coerceAtLeast(0)
        syncProgress()
    }

    private fun syncProgress() {
        if (!inited) return
        if (dragging) return
        val p = PlayerHub.player(this)
        val pos = p.currentPosition.coerceAtLeast(0)
        curTime.text = fmtTime(pos)
        seek.progress = (pos / 1000).toInt().coerceAtLeast(0)
    }

    override fun onStart() {
        super.onStart()
        if (!inited) return
        PlayerHub.player(this).addListener(listener)
        syncUi()
        restartTicker()
    }

    override fun onStop() {
        handler.removeCallbacks(ticker)
        dragging = false   // 拖到一半被电话/切后台打断，别让进度一直冻住
        if (inited) PlayerHub.player(this).removeListener(listener)
        super.onStop()
    }
}
