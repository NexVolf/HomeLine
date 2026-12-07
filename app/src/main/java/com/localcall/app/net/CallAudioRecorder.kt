package com.localcall.app.net

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import com.localcall.app.data.AppLogger
import com.localcall.app.model.SavedRecordingItem
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * Mixes local capture PCM16 and remote decoded PCM16 (16 kHz mono) into M4A (AAC-LC)
 * inside app private storage (filesDir/recordings), falling back cleanly to WAV if needed.
 */
class CallAudioRecorder(context: Context) {
    private val appContext = context.applicationContext

    private val running = AtomicBoolean(false)
    private val elapsedSec = AtomicLong(0L)
    private var startedAtMs = 0L
    private var outputFile: File? = null
    private var currentPeerLabel = "Call"
    private var writerThread: Thread? = null

    private val localLock = Any()
    private val remoteLock = Any()
    private val localQueue = ShortRing(CAPACITY_SAMPLES)
    private val remoteQueue = ShortRing(CAPACITY_SAMPLES)

    @Volatile
    private var samplesWritten = 0L

    fun isRecording(): Boolean = running.get()

    fun elapsedSeconds(): Long = if (running.get()) elapsedSec.get() else 0L

    fun start(peerName: String): Boolean {
        if (running.getAndSet(true)) return true
        val dir = recordingsDir(appContext)
        if (!dir.exists()) dir.mkdirs()

        if (dir.usableSpace < MIN_FREE_BYTES) {
            AppLogger.w(TAG, "Low storage; cannot start call recording")
            running.set(false)
            return false
        }

        val safeName = peerName.trim()
            .replace(Regex("[^A-Za-z0-9._-]+"), "_")
            .trim('_')
            .take(28)
            .ifEmpty { "Call" }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val baseFile = File(dir, "HomeLine_${safeName}_$stamp.m4a")

        synchronized(localLock) { localQueue.clear() }
        synchronized(remoteLock) { remoteQueue.clear() }
        samplesWritten = 0L
        startedAtMs = System.currentTimeMillis()
        elapsedSec.set(0L)
        currentPeerLabel = safeName
        outputFile = baseFile

        writerThread = thread(start = true, name = "LocalCallRecorder") {
            runWriterLoop(baseFile)
        }
        AppLogger.i(TAG, "Started call recording -> ${baseFile.name}")
        return true
    }

    fun pushLocalPcm(bytes: ByteArray, offset: Int, byteLength: Int) {
        if (!running.get() || byteLength < 2) return
        val count = (byteLength / 2).coerceAtMost((bytes.size - offset) / 2)
        if (count <= 0) return
        synchronized(localLock) {
            localQueue.pushLeBytes(bytes, offset, count)
        }
    }

    fun pushRemotePcm(bytes: ByteArray, offset: Int, byteLength: Int) {
        if (!running.get() || byteLength < 2) return
        val count = (byteLength / 2).coerceAtMost((bytes.size - offset) / 2)
        if (count <= 0) return
        synchronized(remoteLock) {
            remoteQueue.pushLeBytes(bytes, offset, count)
        }
    }

    fun pushRemoteSamples(samples: ShortArray, count: Int) {
        if (!running.get() || count <= 0) return
        val safe = count.coerceAtMost(samples.size)
        synchronized(remoteLock) {
            remoteQueue.pushShorts(samples, safe)
        }
    }

    fun pushLocalSamples(samples: ShortArray, count: Int) {
        if (!running.get() || count <= 0) return
        val safe = count.coerceAtMost(samples.size)
        synchronized(localLock) {
            localQueue.pushShorts(samples, safe)
        }
    }

    fun stop(): SavedRecordingItem? {
        if (!running.getAndSet(false)) return null
        val t = writerThread
        writerThread = null
        runCatching { t?.join(2_500L) }

        val target = outputFile
        outputFile = null
        val durSec = (samplesWritten / SAMPLE_RATE).coerceAtLeast(
            ((System.currentTimeMillis() - startedAtMs) / 1000L).coerceAtLeast(0L)
        )
        elapsedSec.set(0L)

        if (target == null || !target.exists() || target.length() <= 64L) {
            runCatching { target?.delete() }
            return null
        }

        AppLogger.i(TAG, "Saved call recording ${target.name} (${durSec}s, ${target.length()} B)")
        return toItem(target, durationOverride = durSec)
    }

    private fun runWriterLoop(m4aTarget: File) {
        val localSamples = ShortArray(FRAME_SAMPLES)
        val remoteSamples = ShortArray(FRAME_SAMPLES)
        val mixedBytes = ByteArray(FRAME_SAMPLES * 2)

        val codecState = runCatching { initAacMuxer(m4aTarget) }.getOrNull()
        if (codecState != null) {
            writeM4aLoop(codecState, localSamples, remoteSamples, mixedBytes)
        } else {
            runCatching { m4aTarget.delete() }
            val wavTarget = File(m4aTarget.parentFile, m4aTarget.nameWithoutExtension + ".wav")
            outputFile = wavTarget
            writeWavLoop(wavTarget, localSamples, remoteSamples, mixedBytes)
        }
    }

    private class AacMuxState(
        val codec: MediaCodec,
        val muxer: MediaMuxer
    ) {
        var trackIndex = -1
        var muxStarted = false
    }

    private fun initAacMuxer(target: File): AacMuxState {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 32_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, FRAME_SAMPLES * 4)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        val muxer = MediaMuxer(target.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        return AacMuxState(codec, muxer)
    }

    private fun writeM4aLoop(
        state: AacMuxState,
        localSamples: ShortArray,
        remoteSamples: ShortArray,
        mixedBytes: ByteArray
    ) {
        val info = MediaCodec.BufferInfo()
        var ptsUs = 0L
        var nextTickMs = System.currentTimeMillis() + FRAME_MS
        try {
            while (running.get() || hasQueuedFrames()) {
                val n = mixNextFrame(localSamples, remoteSamples, mixedBytes)
                if (n > 0) {
                    queueAacInput(state.codec, mixedBytes, n * 2, ptsUs, endOfStream = false)
                    ptsUs += FRAME_MS * 1000L
                    samplesWritten += n
                    elapsedSec.set(samplesWritten / SAMPLE_RATE)
                    drainAacEncoder(state, info)
                } else {
                    if (!running.get()) break
                }

                if (running.get()) {
                    val waitMs = nextTickMs - System.currentTimeMillis()
                    if (waitMs > 1L) Thread.sleep(waitMs.coerceAtMost(FRAME_MS.toLong()))
                    nextTickMs += FRAME_MS
                    val now = System.currentTimeMillis()
                    if (nextTickMs < now - 200L) nextTickMs = now + FRAME_MS
                }
            }

            queueAacInput(state.codec, mixedBytes, 0, ptsUs, endOfStream = true)
            drainAacEncoder(state, info, waitEos = true)
        } catch (t: Throwable) {
            AppLogger.w(TAG, "M4A writer error", t)
        } finally {
            runCatching { state.codec.stop() }
            runCatching { state.codec.release() }
            runCatching { if (state.muxStarted) state.muxer.stop() }
            runCatching { state.muxer.release() }
        }
    }

    private fun queueAacInput(
        codec: MediaCodec,
        pcmBytes: ByteArray,
        length: Int,
        ptsUs: Long,
        endOfStream: Boolean
    ) {
        val inIdx = codec.dequeueInputBuffer(10_000L)
        if (inIdx < 0) return
        val inBuf = codec.getInputBuffer(inIdx) ?: return
        inBuf.clear()
        if (length > 0) {
            inBuf.put(pcmBytes, 0, length.coerceAtMost(inBuf.capacity()))
        }
        val flags = if (endOfStream) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
        codec.queueInputBuffer(inIdx, 0, if (endOfStream) 0 else length, ptsUs, flags)
    }

    private fun drainAacEncoder(
        state: AacMuxState,
        info: MediaCodec.BufferInfo,
        waitEos: Boolean = false
    ) {
        var attempts = 0
        while (attempts < 32) {
            attempts++
            val outIdx = state.codec.dequeueOutputBuffer(info, if (waitEos) 10_000L else 0L)
            when {
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!waitEos) return
                }
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (!state.muxStarted) {
                        state.trackIndex = state.muxer.addTrack(state.codec.outputFormat)
                        state.muxer.start()
                        state.muxStarted = true
                    }
                }
                outIdx >= 0 -> {
                    val outBuf = state.codec.getOutputBuffer(outIdx)
                    val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (outBuf != null && !isConfig && info.size > 0 && state.muxStarted) {
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        state.muxer.writeSampleData(state.trackIndex, outBuf, info)
                    }
                    val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    state.codec.releaseOutputBuffer(outIdx, false)
                    if (eos) return
                }
            }
        }
    }

    private fun writeWavLoop(
        wavTarget: File,
        localSamples: ShortArray,
        remoteSamples: ShortArray,
        mixedBytes: ByteArray
    ) {
        var dataBytes = 0L
        var nextTickMs = System.currentTimeMillis() + FRAME_MS
        FileOutputStream(wavTarget).use { out ->
            out.write(ByteArray(44))
            while (running.get() || hasQueuedFrames()) {
                val n = mixNextFrame(localSamples, remoteSamples, mixedBytes)
                if (n > 0) {
                    val byteLen = n * 2
                    out.write(mixedBytes, 0, byteLen)
                    dataBytes += byteLen
                    samplesWritten += n
                    elapsedSec.set(samplesWritten / SAMPLE_RATE)
                } else if (!running.get()) {
                    break
                }
                if (running.get()) {
                    val waitMs = nextTickMs - System.currentTimeMillis()
                    if (waitMs > 1L) Thread.sleep(waitMs.coerceAtMost(FRAME_MS.toLong()))
                    nextTickMs += FRAME_MS
                    val now = System.currentTimeMillis()
                    if (nextTickMs < now - 200L) nextTickMs = now + FRAME_MS
                }
            }
        }
        patchWavHeader(wavTarget, dataBytes)
    }

    private fun patchWavHeader(file: File, totalAudioLen: Long) {
        runCatching {
            val totalDataLen = totalAudioLen + 36L
            val byteRate = SAMPLE_RATE * 2L
            val header = byteArrayOf(
                'R'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(), 'F'.code.toByte(),
                (totalDataLen and 0xFF).toByte(),
                ((totalDataLen shr 8) and 0xFF).toByte(),
                ((totalDataLen shr 16) and 0xFF).toByte(),
                ((totalDataLen shr 24) and 0xFF).toByte(),
                'W'.code.toByte(), 'A'.code.toByte(), 'V'.code.toByte(), 'E'.code.toByte(),
                'f'.code.toByte(), 'm'.code.toByte(), 't'.code.toByte(), ' '.code.toByte(),
                16, 0, 0, 0,
                1, 0,
                1, 0,
                (SAMPLE_RATE and 0xFF).toByte(),
                ((SAMPLE_RATE shr 8) and 0xFF).toByte(),
                0, 0,
                (byteRate and 0xFF).toByte(),
                ((byteRate shr 8) and 0xFF).toByte(),
                ((byteRate shr 16) and 0xFF).toByte(),
                ((byteRate shr 24) and 0xFF).toByte(),
                2, 0,
                16, 0,
                'd'.code.toByte(), 'a'.code.toByte(), 't'.code.toByte(), 'a'.code.toByte(),
                (totalAudioLen and 0xFF).toByte(),
                ((totalAudioLen shr 8) and 0xFF).toByte(),
                ((totalAudioLen shr 16) and 0xFF).toByte(),
                ((totalAudioLen shr 24) and 0xFF).toByte()
            )
            RandomAccessFile(file, "rw").use { raf ->
                raf.seek(0)
                raf.write(header)
            }
        }
    }

    private fun hasQueuedFrames(): Boolean {
        val l = synchronized(localLock) { localQueue.size }
        val r = synchronized(remoteLock) { remoteQueue.size }
        return l >= FRAME_SAMPLES || r >= FRAME_SAMPLES
    }

    private fun mixNextFrame(
        localSamples: ShortArray,
        remoteSamples: ShortArray,
        outBytes: ByteArray
    ): Int {
        localSamples.fill(0)
        remoteSamples.fill(0)
        val gotL = synchronized(localLock) { localQueue.popUpTo(localSamples, FRAME_SAMPLES) }
        val gotR = synchronized(remoteLock) { remoteQueue.popUpTo(remoteSamples, FRAME_SAMPLES) }
        if (gotL == 0 && gotR == 0) {
            if (!running.get()) return 0
            outBytes.fill(0)
            return FRAME_SAMPLES
        }
        val count = maxOf(gotL, gotR).coerceAtMost(FRAME_SAMPLES)
        for (i in 0 until count) {
            val mixed = (localSamples[i].toInt() + remoteSamples[i].toInt()).coerceIn(-32768, 32767)
            outBytes[i * 2] = (mixed and 0xFF).toByte()
            outBytes[i * 2 + 1] = ((mixed ushr 8) and 0xFF).toByte()
        }
        return count
    }

    private class ShortRing(private val capacity: Int) {
        private val buf = ShortArray(capacity)
        private var head = 0
        private var tail = 0
        var size = 0
            private set

        fun clear() {
            head = 0
            tail = 0
            size = 0
        }

        fun pushLeBytes(src: ByteArray, offset: Int, count: Int) {
            for (i in 0 until count) {
                val idx = offset + i * 2
                val s = ((src[idx].toInt() and 0xFF) or (src[idx + 1].toInt() shl 8)).toShort()
                pushOne(s)
            }
        }

        fun pushShorts(src: ShortArray, count: Int) {
            for (i in 0 until count) {
                pushOne(src[i])
            }
        }

        private fun pushOne(value: Short) {
            if (size == capacity) {
                head = (head + 1) % capacity
                size--
            }
            buf[tail] = value
            tail = (tail + 1) % capacity
            size++
        }

        fun popUpTo(dst: ShortArray, maxCount: Int): Int {
            val toRead = minOf(size, maxCount)
            for (i in 0 until toRead) {
                dst[i] = buf[head]
                head = (head + 1) % capacity
            }
            size -= toRead
            return toRead
        }
    }

    companion object {
        private const val TAG = "LocalCallRec"
        private const val SAMPLE_RATE = 16_000
        private const val FRAME_MS = 20
        private const val FRAME_SAMPLES = 320
        private const val CAPACITY_SAMPLES = SAMPLE_RATE * 2
        private const val MIN_FREE_BYTES = 2_000_000L

        fun recordingsDir(context: Context): File =
            File(context.applicationContext.filesDir, "recordings")

        fun listRecordings(context: Context): List<SavedRecordingItem> {
            val dir = recordingsDir(context)
            if (!dir.exists()) return emptyList()
            return dir.listFiles().orEmpty()
                .filter { it.isFile && (it.extension.equals("m4a", true) || it.extension.equals("wav", true)) }
                .sortedByDescending { it.lastModified() }
                .map { toItem(it) }
        }

        fun renameRecording(context: Context, fileName: String, newBaseName: String): Boolean {
            val dir = recordingsDir(context)
            val src = File(dir, fileName)
            if (!src.exists() || src.parentFile?.canonicalPath != dir.canonicalPath) return false
            val clean = newBaseName.trim()
                .replace(Regex("[^A-Za-z0-9 ._()-]+"), "_")
                .trim()
                .take(48)
            if (clean.isEmpty()) return false
            val target = File(dir, "$clean.${src.extension}")
            if (target.exists() && target != src) return false
            return src.renameTo(target)
        }

        fun deleteRecording(context: Context, fileName: String): Boolean {
            val dir = recordingsDir(context)
            val target = File(dir, fileName)
            if (!target.exists() || target.parentFile?.canonicalPath != dir.canonicalPath) return false
            return target.delete()
        }

        private fun toItem(file: File, durationOverride: Long? = null): SavedRecordingItem {
            val durSec = durationOverride ?: resolveDurationSeconds(file)
            return SavedRecordingItem(
                fileName = file.name,
                filePath = file.absolutePath,
                displayName = file.nameWithoutExtension,
                createdAtMs = file.lastModified(),
                durationSeconds = durSec,
                sizeBytes = file.length()
            )
        }

        private fun resolveDurationSeconds(file: File): Long {
            if (file.extension.equals("wav", true)) {
                val payload = (file.length() - 44L).coerceAtLeast(0L)
                return payload / (SAMPLE_RATE * 2L)
            }
            val retriever = MediaMetadataRetriever()
            return try {
                retriever.setDataSource(file.absolutePath)
                val durMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull() ?: 0L
                (durMs / 1000L).coerceAtLeast(0L)
            } catch (_: Throwable) {
                0L
            } finally {
                runCatching { retriever.release() }
            }
        }
    }
}
