package com.localcall.app.service

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import com.localcall.app.R
import com.localcall.app.data.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import kotlin.math.PI
import kotlin.math.sin

class IncomingAlertPlayer(context: Context) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var mediaPlayer: MediaPlayer? = null
    private var activeRingtone: Ringtone? = null
    private var ringbackJob: Job? = null
    private var ringbackTrack: AudioTrack? = null
    private var isSpeakerRingback: Boolean = false
    private var testPreviewJob: Job? = null

    @Suppress("DEPRECATION")
    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        (appContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
    } else {
        appContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
    }

    /**
     * Resolves a readable ringtone URI: custom URI -> system default ringtone -> bundled res/raw tone.
     */
    fun resolveRingtoneUri(customUriString: String): Uri {
        val rawFallback = bundledRawUri()
        val parsedCustom = customUriString.takeIf { it.isNotBlank() }?.let { runCatching { Uri.parse(it) }.getOrNull() }
        if (parsedCustom != null && isUriReadable(parsedCustom)) {
            return parsedCustom
        }
        val sysDefault = runCatching { RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE) }.getOrNull()
            ?: runCatching { RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION) }.getOrNull()
        if (sysDefault != null && isUriReadable(sysDefault)) {
            return sysDefault
        }
        return rawFallback
    }

    private fun bundledRawUri(): Uri =
        Uri.parse("android.resource://${appContext.packageName}/${R.raw.localcall_ringtone}")

    private fun isUriReadable(uri: Uri): Boolean {
        return when (uri.scheme) {
            "file" -> uri.path?.let { File(it).run { exists() && canRead() && length() > 0L } } ?: false
            "android.resource" -> true
            "content" -> runCatching {
                appContext.contentResolver.openAssetFileDescriptor(uri, "r")?.use { true } ?: false
            }.getOrDefault(false)
            else -> false
        }
    }

    @Synchronized
    fun startIncomingAlert(
        ringtoneEnabled: Boolean,
        customRingtoneUri: String,
        ringtoneVolume: Float,
        vibrationEnabled: Boolean,
        dndEnabled: Boolean
    ) {
        stopIncomingRingAndVibration()
        if (dndEnabled) {
            AppLogger.i(TAG, "DND enabled: suppressing ringtone & vibration")
            return
        }

        // Enforce MODE_NORMAL before ringing so OEM routing never mutes ringtone via voice path
        runCatching {
            if (audioManager.mode != AudioManager.MODE_NORMAL) {
                audioManager.mode = AudioManager.MODE_NORMAL
                AppLogger.i(TAG, "Set AudioManager mode = MODE_NORMAL for incoming ring")
            }
        }.onFailure { AppLogger.w(TAG, "Failed to set MODE_NORMAL", it) }

        if (ringtoneEnabled) {
            val vol = ringtoneVolume.coerceIn(0.05f, 1f)
            val chosenUri = resolveRingtoneUri(customRingtoneUri)
            AppLogger.i(TAG, "Starting incoming ringtone uri=$chosenUri vol=$vol ringerMode=${audioManager.ringerMode}")
            startMediaOrRingtoneLoop(chosenUri, vol)
        } else {
            AppLogger.i(TAG, "Ringtone disabled in settings; vibration only=$vibrationEnabled")
        }

        // Always vibrate in a repeating pattern even when ringer volume is 0 or silent (unless DND is on)
        if (vibrationEnabled) {
            startVibrationLoop()
        }
    }

    @Synchronized
    fun startTestRingtone(
        customRingtoneUri: String,
        ringtoneVolume: Float,
        scope: CoroutineScope
    ) {
        stopIncomingRingAndVibration()
        val chosenUri = resolveRingtoneUri(customRingtoneUri)
        val vol = ringtoneVolume.coerceIn(0.05f, 1f)
        AppLogger.i(TAG, "Playing test ringtone uri=$chosenUri vol=$vol")
        startMediaOrRingtoneLoop(chosenUri, vol)
        testPreviewJob?.cancel()
        testPreviewJob = scope.launch {
            delay(5_000L)
            stopIncomingRingAndVibration()
        }
    }

    @Synchronized
    fun startRingback(scope: CoroutineScope, speaker: Boolean = false) {
        stopRingback()
        isSpeakerRingback = speaker
        AppLogger.i(TAG, "Starting AudioTrack 440Hz ringback (2s on / 4s off), speaker=$speaker")

        runCatching {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = speaker
        }

        val sr = 16_000
        val minBuf = AudioTrack.getMinBufferSize(
            sr,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(3200)

        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sr)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrNull() ?: return

        ringbackTrack = track
        // Pre-compute 2s 440Hz + gentle 480Hz fade-in/out chunk (written in 200ms blocks so cancel is immediate)
        val totalToneSamples = sr * 2 // 2 seconds on
        val chunkSamples = sr / 5 // 200 ms
        val chunkBuf = ShortArray(chunkSamples)

        ringbackJob = scope.launch(Dispatchers.IO) {
            try {
                track.play()
                while (isActive) {
                    var offset = 0
                    while (isActive && offset < totalToneSamples) {
                        for (i in 0 until chunkSamples) {
                            val idx = offset + i
                            val t = idx.toDouble() / sr.toDouble()
                            val fadeIn = (idx.toDouble() / (sr * 0.02)).coerceAtMost(1.0)
                            val fadeOut = ((totalToneSamples - idx).toDouble() / (sr * 0.03)).coerceAtMost(1.0)
                            val env = minOf(fadeIn, fadeOut)
                            val sample = env * 0.22 * (
                                sin(2.0 * PI * 440.0 * t) + 0.65 * sin(2.0 * PI * 480.0 * t)
                                )
                            chunkBuf[i] = (sample * 32767.0).toInt().coerceIn(-32767, 32767).toShort()
                        }
                        track.write(chunkBuf, 0, chunkBuf.size, AudioTrack.WRITE_BLOCKING)
                        offset += chunkSamples
                    }
                    // 4 seconds silence (check cancellation cleanly)
                    delay(4_000L)
                }
            } catch (_: Throwable) {
                // Stopped
            } finally {
                runCatching {
                    if (track.playState == AudioTrack.PLAYSTATE_PLAYING) track.stop()
                    track.release()
                }
            }
        }
    }

    @Synchronized
    fun setRingbackSpeaker(speaker: Boolean) {
        isSpeakerRingback = speaker
        if (ringbackJob?.isActive == true) {
            @Suppress("DEPRECATION")
            runCatching { audioManager.isSpeakerphoneOn = speaker }
        }
    }

    @Synchronized
    fun playCallWaitingBeep() {
        AppLogger.i(TAG, "Playing AudioTrack call-waiting beep in earpiece")
        CoroutineScope(Dispatchers.IO).launch {
            val sr = 16_000
            val totalSamples = (sr * 0.42).toInt()
            val buf = ShortArray(totalSamples)
            for (i in 0 until totalSamples) {
                val t = i.toDouble() / sr.toDouble()
                val active = (t in 0.0..0.12) || (t in 0.22..0.36)
                buf[i] = if (active) {
                    (0.28 * sin(2.0 * PI * 440.0 * t) * 32767.0).toInt().coerceIn(-32767, 32767).toShort()
                } else {
                    0
                }
            }
            runCatching {
                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sr)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(totalSamples * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
                track.write(buf, 0, buf.size)
                track.play()
                delay(550L)
                runCatching { track.stop() }
                runCatching { track.release() }
            }
        }
    }

    @Synchronized
    fun stopRingback() {
        ringbackJob?.cancel()
        ringbackJob = null
        val t = ringbackTrack
        ringbackTrack = null
        if (t != null) {
            runCatching {
                if (t.playState == AudioTrack.PLAYSTATE_PLAYING) t.stop()
                t.release()
            }
        }
    }

    @Synchronized
    fun stopIncomingRingAndVibration() {
        testPreviewJob?.cancel()
        testPreviewJob = null

        runCatching {
            mediaPlayer?.let { player ->
                if (player.isPlaying) player.stop()
                player.reset()
                player.release()
            }
        }
        mediaPlayer = null

        runCatching { activeRingtone?.stop() }
        activeRingtone = null

        runCatching { vibrator?.cancel() }
        AppLogger.d(TAG, "Stopped incoming ringtone & vibration")
    }

    @Synchronized
    fun stop() {
        stopIncomingRingAndVibration()
        stopRingback()
    }

    private fun startMediaOrRingtoneLoop(primaryUri: Uri, volume: Float) {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        // Attempt 1: MediaPlayer on chosen / system URI
        val okPrimary = tryStartMediaPlayer(attrs, volume) { player ->
            player.setDataSource(appContext, primaryUri)
        }
        if (okPrimary) return

        // Attempt 2: MediaPlayer directly on bundled APK raw FD (works even if URIs/storage fail)
        AppLogger.w(TAG, "Primary ringtone URI failed ($primaryUri), falling back to res/raw/localcall_ringtone")
        val okRaw = tryStartMediaPlayer(attrs, volume) { player ->
            val afd = appContext.resources.openRawResourceFd(R.raw.localcall_ringtone)
                ?: throw IllegalStateException("Missing raw ringtone FD")
            afd.use {
                player.setDataSource(it.fileDescriptor, it.startOffset, it.length)
            }
        }
        if (okRaw) return

        // Attempt 3: Framework Ringtone API fallback
        AppLogger.w(TAG, "MediaPlayer fallback failed; trying RingtoneManager.getRingtone")
        runCatching {
            val r = RingtoneManager.getRingtone(appContext, primaryUri)
                ?: RingtoneManager.getRingtone(appContext, bundledRawUri())
                ?: return
            r.audioAttributes = attrs
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                r.isLooping = true
                r.volume = volume
            }
            r.play()
            activeRingtone = r
        }.onFailure { AppLogger.e(TAG, "All ringtone playback methods failed", it) }
    }

    private fun tryStartMediaPlayer(
        attrs: AudioAttributes,
        volume: Float,
        configureSource: (MediaPlayer) -> Unit
    ): Boolean {
        return runCatching {
            val player = MediaPlayer().apply {
                setAudioAttributes(attrs)
                configureSource(this)
                isLooping = true
                prepare()
                setVolume(volume, volume)
                start()
            }
            mediaPlayer = player
            true
        }.onFailure {
            AppLogger.w(TAG, "MediaPlayer start attempt failed", it)
        }.getOrDefault(false)
    }

    private fun startVibrationLoop() {
        val v = vibrator ?: return
        if (!v.hasVibrator()) return
        val effect = VibrationEffect.createWaveform(longArrayOf(0L, 750L, 950L), 0)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                v.vibrate(
                    effect,
                    VibrationAttributes.Builder()
                        .setUsage(VibrationAttributes.USAGE_RINGTONE)
                        .build()
                )
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(
                    effect,
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
            }
            AppLogger.i(TAG, "Started repeating vibration waveform")
        }.onFailure { AppLogger.w(TAG, "Vibration start failed", it) }
    }

    companion object {
        const val TAG = "LocalCallRing"
    }
}
