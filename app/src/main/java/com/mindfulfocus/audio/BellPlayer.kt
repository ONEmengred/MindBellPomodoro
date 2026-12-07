package com.mindfulfocus.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.mindfulfocus.core.BellSound

/**
 * Plays the bell sounds for 定时提醒 / 冥想练习 / 番茄钟.
 *
 * If a raw resource named after the [BellSound] exists (res/raw/temple_bell.ogg …)
 * it is used. Otherwise the sound is synthesised by [ToneSynth], so the app always
 * has a warm bell instead of falling back to the phone's (often shrill) system
 * notification tone.
 */
class BellPlayer(
    private val context: Context,
    private val synth: ToneSynth
) {

    private val soundPool: SoundPool = SoundPool.Builder()
        .setMaxStreams(4)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
        )
        .build()

    private val playbackLock = Any()
    private val loaded = HashMap<BellSound, Int>()
    private val rawDurationsMs = HashMap<BellSound, Long>()
    private val streams = mutableMapOf<Int, Long>()
    private var released = false

    /** SoundPool has no completion callback; expire known clips using monotonic time. */
    val hasActivePlayback: Boolean
        get() = synchronized(playbackLock) {
            val now = SystemClock.elapsedRealtime()
            streams.entries.removeAll { it.value <= now }
            streams.isNotEmpty() || synth.hasActivePlayback
        }

    init {
        BellSound.entries.forEach { bell ->
            val resId = context.resources.getIdentifier(
                bell.rawName(), "raw", context.packageName
            )
            if (resId != 0) {
                loaded[bell] = soundPool.load(context, resId, 1)
                rawDurationMs(resId)?.let { rawDurationsMs[bell] = it }
            }
        }
    }

    /** Play [sound] at [volumePercent] (0..100) on the media stream. */
    fun play(sound: BellSound, volumePercent: Int) = synchronized(playbackLock) {
        if (released) return@synchronized
        val id = loaded[sound]
        if (id != null) {
            val vol = (volumePercent.coerceIn(0, 100) / 100f)
            val stream = soundPool.play(id, vol, vol, 1, 0, 1f)
            if (stream != 0) {
                // Unknown metadata must not let the service retire over a playing clip.
                streams[stream] = rawDurationsMs[sound]?.let {
                    SystemClock.elapsedRealtime() + it + 250L
                } ?: Long.MAX_VALUE
            }
        } else {
            synth.playBell(sound, volumePercent)
        }
        Unit
    }

    /** Silence current playback while keeping this application-scoped player reusable. */
    fun stopAll() = synchronized(playbackLock) {
        if (!released) streams.keys.forEach { stream -> runCatching { soundPool.stop(stream) } }
        streams.clear()
        synth.stopAll()
    }

    private fun rawDurationMs(resId: Int): Long? = runCatching {
        val retriever = MediaMetadataRetriever()
        try {
            context.resources.openRawResourceFd(resId)?.use { descriptor ->
                retriever.setDataSource(descriptor.fileDescriptor, descriptor.startOffset, descriptor.length)
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()?.takeIf { it > 0L }
            }
        } finally {
            runCatching { retriever.release() }
        }
    }.getOrNull()

    fun release() = synchronized(playbackLock) {
        if (!released) {
            released = true
            streams.clear()
            soundPool.release()
        }
        synth.stopAll()
    }
}

private fun BellSound.rawName(): String = when (this) {
    BellSound.TEMPLE_BELL -> "temple_bell"
    BellSound.SINGING_BOWL -> "singing_bowl"
    BellSound.GENTLE_CHIME -> "gentle_chime"
    BellSound.WOOD_BLOCK -> "wood_block"
}

/** Handles the short haptic pattern used for every alert. */
class VibrationManager(private val context: Context) {

    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
        vm?.defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }

    private val vibrationLock = Any()

    fun cancel() = synchronized(vibrationLock) {
        vibrator?.cancel()
        Unit
    }

    fun vibrate() = synchronized(vibrationLock) {
        val v = vibrator ?: return@synchronized
        if (!v.hasVibrator()) return@synchronized
        // A single soft pulse: meditation bells shouldn't buzz like an alarm clock.
        val pattern = longArrayOf(0, 180, 120, 180)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            v.vibrate(VibrationEffect.createWaveform(pattern, -1))
        } else {
            @Suppress("DEPRECATION")
            v.vibrate(pattern, -1)
        }
    }
}
