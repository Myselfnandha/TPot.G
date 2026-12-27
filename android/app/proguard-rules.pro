# Keep JNI bridge class and native methods untouched by R8 shrinking/obfuscation
-keep class com.tgpowersuite.app.core.RustCoreBridge {
    *;
}
-keepclassmembers class com.tgpowersuite.app.core.RustCoreBridge {
    native <methods>;
}

# Keep WorkManager worker constructors invoked reflectively
-keep class * extends androidx.work.CoroutineWorker {
    public <init>(android.content.Context, androidx.work.WorkerParameters);
}

# Keep ForegroundService and Application entry points
-keep class com.tgpowersuite.app.TgPowerApp
-keep class com.tgpowersuite.app.service.StreamingForegroundService

# Keep Media3 audio-only FFmpeg extension loaded reflectively by DefaultRenderersFactory
-keep class androidx.media3.decoder.ffmpeg.FfmpegAudioRenderer {
    public <init>(android.os.Handler, androidx.media3.exoplayer.audio.AudioRendererEventListener, androidx.media3.exoplayer.audio.AudioSink);
}
-keep class androidx.media3.decoder.ffmpeg.FfmpegLibrary {
    *;
}
-keepclassmembers class androidx.media3.decoder.ffmpeg.FfmpegAudioDecoder {
    native <methods>;
}

# Tink / security-crypto references optional JSR-305 annotations at compile time only
-dontwarn javax.annotation.Nullable
-dontwarn javax.annotation.concurrent.GuardedBy
