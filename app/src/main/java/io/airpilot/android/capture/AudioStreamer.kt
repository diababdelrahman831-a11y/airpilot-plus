// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package io.airpilot.android.capture

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.log10

/** AudioTrack and the write counter both count mono frames modulo 2^32 since flush. */
internal class SpeakerGate {
    private companion object {
        const val TAIL_MS = 400L
    }

    private var written = 0
    private var pending = false
    var drainedAt: Long? = null
        private set
    var writing = false
    var gated = false
        private set

    fun wrote(bytes: Int) {
        if (bytes > 0) {
            written += bytes / 2
            pending = true
            drainedAt = null
        }
    }

    fun flush(now: Long) {
        written = 0
        if (pending && gated) drainedAt = now
        pending = false
    }

    fun update(output: Int?, head: Int, now: Long): Boolean {
        val speaker = output == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        if (!speaker) drainedAt = null
        if (pending && written - head <= 0) {
            pending = false
            if (speaker) drainedAt = now
        }
        gated = speaker && (writing || pending || drainedAt?.let { now - it < TAIL_MS } == true)
        return gated
    }
}

/** Accumulate only chunks accepted by the Live socket. Never store speech. */
internal class PcmPower {
    var samples = 0L
        private set
    private var squares = 0L

    fun add(pcm: ByteArray, size: Int = pcm.size) {
        for (i in 1 until size step 2) {
            val sample = (pcm[i].toInt() shl 8) or (pcm[i - 1].toInt() and 255)
            squares += sample * sample
        }
        samples += size / 2
    }

    fun dbfs() = if (samples == 0L) null else 10.0 * log10(squares.toDouble() / samples / (32768.0 * 32768.0))
}

/**
 * PCM16LE audio streamer for Gemini Live, half-duplex on the loudspeaker only.
 * - Captures 16 kHz mono microphone PCM chunks
 * - Plays back 24 kHz mono assistant PCM audio with instant barge-in flush
 */
internal class AudioStreamer(
    private val scope: CoroutineScope,
    private val context: Context,
    private val media: LiveMediaGuard,
    private val onFailure: () -> Unit,
    private val onMicChunk: (ByteArray, LiveMediaGuard.Permit) -> Boolean,
) : AutoCloseable {
    companion object {
        const val IN_SAMPLE_RATE = 16_000
        const val OUT_SAMPLE_RATE = 24_000
        internal const val CHUNK_BYTES = 1280 // 40 ms of 16 kHz 16-bit mono PCM
        internal fun checkRead(bytes: Int) {
            check(bytes > 0) { "Blocking AudioRecord.read returned $bytes" }
        }
    }

    private val gate = SpeakerGate()
    @Volatile private var communicationOutput: Int? = null
    private var recorder: AudioRecord? = null
    private var removeRouteListener: (() -> Unit)? = null

    @android.annotation.TargetApi(31)
    private fun followSpeaker(rec: AudioRecord) {
        val manager = context.getSystemService(AudioManager::class.java) ?: return
        var previous: Int? = null
        fun applyInput(output: AudioDeviceInfo?) {
            if (closed) return
            communicationOutput = output?.type
            val bluetooth = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO || it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
            }
            val bottom = if (!bluetooth && output?.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER &&
                manager.mode == AudioManager.MODE_NORMAL) {
                manager.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull {
                    it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC && it.address == "bottom"
                }
            } else null
            val id = bottom?.id ?: 0
            if (id == previous) return
            val accepted = rec.setPreferredDevice(bottom)
            if (accepted) previous = id
            Log.i("PlusSession", "preferredInput=${bottom?.id} accepted=$accepted bluetooth=$bluetooth")
        }
        val listener = AudioManager.OnCommunicationDeviceChangedListener { applyInput(it) }
        val devices = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(added: Array<AudioDeviceInfo>) = applyInput(manager.communicationDevice)
            override fun onAudioDevicesRemoved(removed: Array<AudioDeviceInfo>) = applyInput(manager.communicationDevice)
        }
        manager.addOnCommunicationDeviceChangedListener(context.mainExecutor, listener)
        manager.registerAudioDeviceCallback(devices, null)
        removeRouteListener = {
            manager.unregisterAudioDeviceCallback(devices)
            manager.removeOnCommunicationDeviceChangedListener(listener)
        }
        applyInput(manager.communicationDevice)
    }
    private var aec: AcousticEchoCanceler? = null
    private var player: AudioTrack? = null
    private var captureJob: Job? = null
    @Volatile private var closed = false
    @Volatile var muted = false

    @SuppressLint("MissingPermission")
    fun start() {
        if (closed) return
        val track = startPlayback()
        val minBuf = AudioRecord.getMinBufferSize(
            IN_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(CHUNK_BYTES * 4)

        val rec = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            IN_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf,
        )
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            error("AudioRecord failed to initialize")
        }
        recorder = rec
        if (android.os.Build.VERSION.SDK_INT >= 31) followSpeaker(rec)
        if (AcousticEchoCanceler.isAvailable()) {
            aec = runCatching { AcousticEchoCanceler.create(rec.audioSessionId) }.getOrNull()
            runCatching { aec?.enabled = true }
        }
        val errors = CoroutineExceptionHandler { _, cause ->
            if (!closed) {
                Log.e("PlusSession", "capture failed type=${cause.javaClass.simpleName}")
                onFailure()
            }
        }
        captureJob = scope.launch(Dispatchers.IO + errors) {
            val buf = ByteArray(CHUNK_BYTES)
            var raw = PcmPower()
            var sent = PcmPower()
            var recording: LiveMediaGuard.Permit? = null
            while (isActive && !closed) {
                // A rapid loss/gain also discards the old native recording buffer.
                val ticket = media.beforeRead()
                if (ticket !== recording) synchronized(rec) {
                    if (closed) return@launch
                    if (recording != null) {
                        rec.stop()
                        Log.i("PlusSession", "recordPaused session=${rec.audioSessionId}")
                    }
                    if (ticket != null) {
                        rec.startRecording()
                        check(rec.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                        Log.i("PlusSession", "recordSession=${rec.audioSessionId} aec=${aec?.enabled}")
                    }
                    recording = ticket
                }
                if (ticket == null) {
                    delay(100)
                    continue
                }
                val read = rec.read(buf, 0, buf.size)
                if (closed || !isActive) break
                checkRead(read)
                val output = track.routedDevice?.type ?: communicationOutput
                val previous = gate.gated
                val now = SystemClock.elapsedRealtime()
                val tailMs: Long?
                val suppress = synchronized(gate) {
                    val active = gate.update(output, track.playbackHeadPosition, now)
                    tailMs = gate.drainedAt?.let { now - it }
                    active
                }
                if (suppress != previous) {
                    if (suppress) {
                        Log.i("PlusSession", "speakerGate=closed mic=${rec.routedDevice?.id}")
                    } else {
                        Log.i(
                            "PlusSession",
                            "speakerGate=open tailMs=$tailMs samples=${sent.samples} " +
                                "rawRmsDbfs=${raw.dbfs()} sentRmsDbfs=${sent.dbfs()}",
                        )
                        raw = PcmPower()
                        sent = PcmPower()
                    }
                }
                if (muted) continue
                val pcm = if (suppress) ByteArray(read) else buf.copyOf(read)
                if (onMicChunk(pcm, ticket) && suppress) {
                    raw.add(buf, read)
                    sent.add(pcm)
                }
            }
        }
    }

    private fun startPlayback(): AudioTrack {
        val minOut = AudioTrack.getMinBufferSize(
            OUT_SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(9600)

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(OUT_SAMPLE_RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(minOut * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        player = track
        track.play()
        Log.i("PlusSession", "playSession=${track.audioSessionId}")
        return track
    }

    fun playPcm24k(pcm: ByteArray) {
        if (closed || pcm.isEmpty()) return
        runCatching {
            val track = player ?: return
            // Serialize writes with flush, but never block the capture loop on a write.
            synchronized(track) {
                if (closed || media.permit() == null) return
                synchronized(gate) { gate.writing = true }
                var n = 0
                try {
                    n = track.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
                    if (n != pcm.size) Log.w("PlusSession", "playback wrote=$n expected=${pcm.size}")
                    if (n < 0 && !closed) onFailure()
                } finally {
                    synchronized(gate) {
                        gate.wrote(n)
                        gate.writing = false
                    }
                }
            }
        }.onFailure {
            Log.w("AirPilot", "Audio playback write failed", it)
            if (!closed) onFailure()
        }
    }

    /** Immediately drops queued assistant audio when the user interrupts (barge-in). */
    fun flushPlayback() {
        runCatching {
            val track = player ?: return
            track.pause() // Unblock any outstanding write first.
            synchronized(track) {
                synchronized(gate) {
                    track.flush()
                    gate.flush(SystemClock.elapsedRealtime())
                }
                track.play()
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { removeRouteListener?.invoke() }
        removeRouteListener = null
        captureJob?.cancel()
        runCatching { aec?.release() }
        recorder?.let { rec ->
            synchronized(rec) {
                runCatching { rec.stop() }
                runCatching { rec.release() }
            }
        }
        runCatching {
            player?.pause()
            player?.flush()
            player?.stop()
        }
        runCatching { player?.release() }
        aec = null
        recorder = null
        player = null
    }
}
