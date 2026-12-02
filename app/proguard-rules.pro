# Keep readable stack traces (class names, method names & line numbers) while preserving R8 shrinking
-dontobfuscate
-keepattributes SourceFile,LineNumberTable

# Media3 (ExoPlayer / Transformer / Effect) R8 keep rules
-dontwarn androidx.media3.**
-keep class androidx.media3.effect.** { *; }
-keep class androidx.media3.transformer.** { *; }
-keep class androidx.media3.exoplayer.video.** { *; }
-keep class androidx.media3.exoplayer.audio.** { *; }

# Keep AndroidX DocumentFile & app entry components
-keep class com.lossless.videocutter.MainActivity { *; }
-keep class com.lossless.videocutter.service.ExportForegroundService { *; }
