package cc.fornow.music.data

import android.content.Context

class Settings(context: Context) {

    private val sp = context.applicationContext.getSharedPreferences("xy_music", Context.MODE_PRIVATE)

    var minDurationSec: Int
        get() = sp.getInt(KEY_MIN_DURATION, 40)
        set(v) = sp.edit().putInt(KEY_MIN_DURATION, v).apply()

    var excludeKeywords: String
        get() = sp.getString(KEY_EXCLUDE_KEYWORDS, DEFAULT_KEYWORDS) ?: DEFAULT_KEYWORDS
        set(v) = sp.edit().putString(KEY_EXCLUDE_KEYWORDS, v).apply()

    var excludeRegex: String
        get() = sp.getString(KEY_EXCLUDE_REGEX, "") ?: ""
        set(v) = sp.edit().putString(KEY_EXCLUDE_REGEX, v).apply()

    var includeRegex: String
        get() = sp.getString(KEY_INCLUDE_REGEX, "") ?: ""
        set(v) = sp.edit().putString(KEY_INCLUDE_REGEX, v).apply()

    /** true = 白名单模式（只保留选中文件夹），false = 黑名单模式 */
    var onlySelectedFolders: Boolean
        get() = sp.getBoolean(KEY_ONLY_SELECTED, false)
        set(v) = sp.edit().putBoolean(KEY_ONLY_SELECTED, v).apply()

    var autoEnrich: Boolean
        get() = sp.getBoolean(KEY_AUTO_ENRICH, false)
        set(v) = sp.edit().putBoolean(KEY_AUTO_ENRICH, v).apply()

    /** 0=标题 1=艺术家 2=最近添加 3=时长 */
    var sortMode: Int
        get() = sp.getInt(KEY_SORT, 0)
        set(v) = sp.edit().putInt(KEY_SORT, v).apply()

    var excludedFolders: MutableSet<String>
        get() = (sp.getStringSet(KEY_EXCLUDED_FOLDERS, emptySet()) ?: emptySet()).toMutableSet()
        set(v) = sp.edit().putStringSet(KEY_EXCLUDED_FOLDERS, v).apply()

    var includedFolders: MutableSet<String>
        get() = (sp.getStringSet(KEY_INCLUDED_FOLDERS, emptySet()) ?: emptySet()).toMutableSet()
        set(v) = sp.edit().putStringSet(KEY_INCLUDED_FOLDERS, v).apply()

    var hiddenPaths: MutableSet<String>
        get() = (sp.getStringSet(KEY_HIDDEN_PATHS, emptySet()) ?: emptySet()).toMutableSet()
        set(v) = sp.edit().putStringSet(KEY_HIDDEN_PATHS, v).apply()

    /** 桌面歌词（悬浮在其他应用之上） */
    var desktopLyrics: Boolean
        get() = sp.getBoolean(KEY_DESKTOP_LYRICS, false)
        set(v) = sp.edit().putBoolean(KEY_DESKTOP_LYRICS, v).apply()

    /** 播放速度（0.5 - 2.0），1.0 = 原速 */
    var playbackSpeed: Float
        get() = sp.getFloat(KEY_SPEED, 1f)
        set(v) = sp.edit().putFloat(KEY_SPEED, v).apply()

    /** 交叉淡入淡出秒数，0 = 关闭（无缝播放始终开启） */
    var crossfadeSec: Int
        get() = sp.getInt(KEY_CROSSFADE, 0)
        set(v) = sp.edit().putInt(KEY_CROSSFADE, v).apply()

    var eqEnabled: Boolean
        get() = sp.getBoolean(KEY_EQ_ON, false)
        set(v) = sp.edit().putBoolean(KEY_EQ_ON, v).apply()

    /** 各频段电平，界面 0-100（50 = 0dB），逗号分隔 */
    var eqBands: List<Int>
        get() = (sp.getString(KEY_EQ_BANDS, "") ?: "").split(',')
            .mapNotNull { it.trim().toIntOrNull() }
        set(v) = sp.edit().putString(KEY_EQ_BANDS, v.joinToString(",")).apply()

    /** 低音增强强度 0-1000（系统 BassBoost 的量程） */
    var bassBoost: Int
        get() = sp.getInt(KEY_BASS, 0)
        set(v) = sp.edit().putInt(KEY_BASS, v).apply()

    /** 桌面歌词字号（sp） */
    var overlayFontSize: Int
        get() = sp.getInt(KEY_OVERLAY_FONT, 16)
        set(v) = sp.edit().putInt(KEY_OVERLAY_FONT, v).apply()

    /**
     * 播放页歌词字号档位：0=小 1=标准 2=大 3=特大。
     * 存档位而不是 sp 值：档位可以直接换算法，也不用担心老版本存进来的怪值。
     */
    var lyricScale: Int
        get() = sp.getInt(KEY_LYRIC_SCALE, 1)
        set(v) = sp.edit().putInt(KEY_LYRIC_SCALE, v).apply()

    /**
     * 全局歌词偏移（毫秒）：正数 = 歌词提前，负数 = 歌词延后。
     * 逐曲校准（meta.lyrOffsetMs）优先，没校准过这首歌时才用这个默认值——
     * 耳机/音箱有固定延迟的人，以前每首都要单独校准一遍。
     */
    var lyricOffsetMs: Int
        // 夹一下：从别的设备导回备份时可能带来 999999 这种值，读出去整首歌的歌词
        // 会一直停在同一句（所有行都比位置"早"）。读取端也夹，防止旧档里的脏值继续生效
        get() = sp.getInt(KEY_LYRIC_OFFSET, 0).coerceIn(-5000, 5000)
        set(v) = sp.edit().putInt(KEY_LYRIC_OFFSET, v.coerceIn(-5000, 5000)).apply()

    /** 桌面歌词文字跟随封面主色 */
    var overlayAccent: Boolean
        get() = sp.getBoolean(KEY_OVERLAY_ACCENT, false)
        set(v) = sp.edit().putBoolean(KEY_OVERLAY_ACCENT, v).apply()

    /** 通知栏歌词（把当前歌词行放进媒体通知） */
    var notifyLyric: Boolean
        // 默认开：Android 13 起通知栏/锁屏的媒体卡由系统按 metadata 画，
        // 不开这一项那里就只剩歌名，用户会以为"通知栏歌词坏了"
        get() = sp.getBoolean(KEY_NOTIFY_LYRIC, true)
        set(v) = sp.edit().putBoolean(KEY_NOTIFY_LYRIC, v).apply()

    /** ReplayGain 回放增益：读文件里写好的增益值把响度拉平（默认关闭，交给用户决定） */
    var replayGain: Boolean
        get() = sp.getBoolean(KEY_REPLAY_GAIN, false)
        set(v) = sp.edit().putBoolean(KEY_REPLAY_GAIN, v).apply()

    /**
     * 波形延迟对齐（毫秒）。
     * PCM 取自播放链路，比扬声器真正出声早一段（AudioTrack 缓冲），五档可调：
     * 觉得波形"抢在鼓点前面"就加大，觉得"慢半拍"就减小。
     */
    var waveDelayMs: Int
        get() = sp.getInt(KEY_WAVE_DELAY, 150)
        set(v) = sp.edit().putInt(KEY_WAVE_DELAY, v).apply()

    /** 波形灵敏度（百分比）：100 = 原始电平，越大起伏越夸张 */
    var waveGainPct: Int
        get() = sp.getInt(KEY_WAVE_GAIN, 100)
        set(v) = sp.edit().putInt(KEY_WAVE_GAIN, v).apply()

    var lastScanAt: Long
        get() = sp.getLong(KEY_LAST_SCAN, 0L)
        set(v) = sp.edit().putLong(KEY_LAST_SCAN, v).apply()

    companion object {
        private const val KEY_MIN_DURATION = "min_duration"
        private const val KEY_EXCLUDE_KEYWORDS = "exclude_keywords"
        private const val KEY_EXCLUDE_REGEX = "exclude_regex"
        private const val KEY_INCLUDE_REGEX = "include_regex"
        private const val KEY_ONLY_SELECTED = "only_selected"
        private const val KEY_AUTO_ENRICH = "auto_enrich"
        private const val KEY_SORT = "sort_mode"
        private const val KEY_EXCLUDED_FOLDERS = "excluded_folders"
        private const val KEY_INCLUDED_FOLDERS = "included_folders"
        private const val KEY_HIDDEN_PATHS = "hidden_paths"
        private const val KEY_LAST_SCAN = "last_scan"
        private const val KEY_REPLAY_GAIN = "replay_gain"
        private const val KEY_DESKTOP_LYRICS = "desktop_lyrics"
        private const val KEY_SPEED = "playback_speed"
        private const val KEY_CROSSFADE = "crossfade_sec"
        private const val KEY_EQ_ON = "eq_enabled"
        private const val KEY_EQ_BANDS = "eq_bands"
        private const val KEY_BASS = "bass_boost"
        private const val KEY_OVERLAY_FONT = "overlay_font"
        private const val KEY_LYRIC_SCALE = "lyric_scale"
        private const val KEY_LYRIC_OFFSET = "lyric_offset"
        private const val KEY_OVERLAY_ACCENT = "overlay_accent"
        private const val KEY_NOTIFY_LYRIC = "notify_lyric"
        private const val KEY_WAVE_DELAY = "wave_delay_ms"
        private const val KEY_WAVE_GAIN = "wave_gain_pct"

        const val DEFAULT_KEYWORDS =
            "ringtones,notifications,alarms,notification_sound,alarm_sound,whatsapp,telegram," +
                "micromsg,wechat,weixin,voice_recorder,voicerecorder,recordings,tts,audio_cache," +
                "kugou/cache,cloudmusic/cache,微信,语音,录音,铃声,提示音"
    }
}
