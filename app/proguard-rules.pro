-dontwarn org.jetbrains.annotations.**
-keep class androidx.media3.** { *; }

# 数据类只被本应用按名使用，留着字段名方便以后排查日志
-keepclassmembers class cc.fornow.music.data.** { *; }

# Coil 走 OkHttp，R8 下需要保留其可选的 okhttp 关联（缺 okhttp 时 Coil 会退回自带实现）
-dontwarn okhttp3.**
-dontwarn okio.**

# 播放服务由系统按类名实例化，不能被改名
-keep class cc.fornow.music.play.PlaybackService { *; }

# jmac（纯 Java 的 ape 解码器）按压缩等级/文件版本分派到几十个 AntiPredictor / NNFilter 子类，
# R8 裁掉任何一个都会在解 ape 时冒 ClassNotFoundException
-keep class davaguine.jmac.** { *; }
-dontwarn davaguine.jmac.**
