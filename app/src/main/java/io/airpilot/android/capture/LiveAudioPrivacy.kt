// SPDX-License-Identifier: Apache-2.0
package io.airpilot.android.capture

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.util.Log

/** One permit per uninterrupted interval, shared by all sockets of a Live session. */
internal class LiveMediaGuard(
    private val readMode: () -> Int,
    private val onBlocked: () -> Unit = {},
) {
    class Permit(val sinceMs: Long)
    private var current: Permit? = null
    private var focus = false
    private var reportedMode = AudioManager.MODE_NORMAL
    private var closed = false
    private var sent = 0L

    @Synchronized fun focusChanged(change: Int) {
        if (closed) return
        focus = change == AudioManager.AUDIOFOCUS_GAIN
        Log.i("PlusSession", "audioFocus=$change")
        permit()
    }

    @Synchronized fun modeChanged(mode: Int) {
        if (closed) return
        reportedMode = mode
        Log.i("PlusSession", "audioMode=$mode")
        permit()
    }

    // The final enqueue always reads the current OS mode. Avoid extra Binder calls
    // before every read while allowed. While paused, also detect recovery on API 30.
    @Synchronized fun beforeRead(): Permit? = current ?: permit()

    // Recheck the OS even before a delayed callback, and on API 30 without mode callbacks.
    @Synchronized fun permit(): Permit? {
        if (closed) return null
        val mode = runCatching { readMode() }.getOrDefault(AudioManager.MODE_INVALID)
        val allowed = focus && reportedMode == AudioManager.MODE_NORMAL && mode == AudioManager.MODE_NORMAL
        if (allowed != (current != null)) {
            current = if (allowed) Permit(System.currentTimeMillis()) else null
            Log.i("PlusSession", "mediaAllowed=$allowed focus=$focus mode=$mode reported=$reportedMode audioSent=$sent")
            if (!allowed) onBlocked()
        }
        return current
    }

    // Only the nonblocking WebSocket enqueue runs under this lock, never encoding or AudioRecord.read.
    @Synchronized fun enqueue(ticket: Permit, audio: Boolean, send: () -> Boolean): Boolean {
        if (permit() !== ticket || !send()) return false
        if (audio) sent++
        return true
    }

    @Synchronized fun close() {
        closed = true
        current = null
        Log.i("PlusSession", "mediaClosed audioSent=$sent")
    }
}

internal class LiveAudioPrivacy(context: Context, main: Handler, onBlocked: () -> Unit) : AutoCloseable {
    private val audio = checkNotNull(context.getSystemService(AudioManager::class.java))
    val guard = LiveMediaGuard({ audio.mode }, onBlocked)
    private var removeListener: (() -> Unit)? = null
    private val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
        .setAudioAttributes(AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .setWillPauseWhenDucked(true)
        .setAcceptsDelayedFocusGain(true)
        .setOnAudioFocusChangeListener({ guard.focusChanged(it) }, main)
        .build()

    fun start() {
        if (Build.VERSION.SDK_INT >= 31) listenForModes()
        check(audio.mode == AudioManager.MODE_NORMAL) { "Audio is in use" }
        when (audio.requestAudioFocus(request)) {
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> guard.focusChanged(AudioManager.AUDIOFOCUS_GAIN)
            AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> Log.i("PlusSession", "audioFocus=delayed")
            else -> error("Audio focus unavailable")
        }
    }

    @android.annotation.TargetApi(31)
    private fun listenForModes() {
        val listener = AudioManager.OnModeChangedListener { guard.modeChanged(it) }
        audio.addOnModeChangedListener({ it.run() }, listener)
        removeListener = { audio.removeOnModeChangedListener(listener) }
    }

    override fun close() {
        guard.close()
        try {
            removeListener?.invoke()
        } finally {
            removeListener = null
            audio.abandonAudioFocusRequest(request)
        }
    }
}
