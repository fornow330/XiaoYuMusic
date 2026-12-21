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
        private const val KEY_DESKTOP_LYRICS = "desktop_lyrics"

        const val DEFAULT_KEYWORDS =
            "ringtones,notifications,alarms,notification_sound,alarm_sound,whatsapp,telegram," +
                "micromsg,wechat,weixin,voice_recorder,voicerecorder,recordings,tts,audio_cache," +
                "kugou/cache,cloudmusic/cache,微信,语音,录音,铃声,提示音"
    }
}
