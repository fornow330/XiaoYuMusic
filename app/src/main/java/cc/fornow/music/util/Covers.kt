package cc.fornow.music.util

import android.net.Uri
import android.widget.ImageView
import cc.fornow.music.R
import cc.fornow.music.data.Track
import coil.load
import java.io.File

object Covers {

    private fun albumArtUri(albumId: Long): Uri? {
        if (albumId <= 0) return null
        return Uri.parse("content://media/external/audio/albumart/$albumId")
    }

    fun source(track: Track): Any? {
        val p = track.meta?.coverPath
        if (!p.isNullOrBlank()) {
            val f = File(p)
            if (f.exists() && f.length() > 0) return f
        }
        return albumArtUri(track.albumId)
    }
}

fun ImageView.loadCover(track: Track?) {
    val src = track?.let { Covers.source(it) }
    if (src == null) {
        setImageDrawable(null)
        this.load(R.drawable.bg_cover)
        return
    }
    this.load(src) {
        crossfade(180)
        placeholder(R.drawable.bg_cover)
        error(R.drawable.bg_cover)
        fallback(R.drawable.bg_cover)
    }
}
