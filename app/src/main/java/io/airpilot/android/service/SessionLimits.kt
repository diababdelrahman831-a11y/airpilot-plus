// SPDX-License-Identifier: Apache-2.0
package io.airpilot.android.service

import android.content.Context
import android.os.Handler
import android.os.SystemClock
import android.util.Log

class SessionLimits(private val context: Context, private val handler: Handler, private val timeout: () -> Unit) {
    companion object {
        private fun prefs(c: Context) = c.getSharedPreferences("plus_duration", Context.MODE_PRIVATE)
        fun minutes(c: Context, scheduled: Boolean) =
            prefs(c).getInt(if (scheduled) "scheduled" else "manual", if (scheduled) 2 else 30).coerceIn(0,120)
        fun stopOnLock(c: Context) = prefs(c).getBoolean("lock", false)
        fun save(c: Context, manual: Int, scheduled: Int, lock: Boolean) {
            require(manual in 0..120 && scheduled in 0..120)
            prefs(c).edit().putInt("manual",manual).putInt("scheduled",scheduled).putBoolean("lock",lock).apply()
            AgentForegroundService.active?.applyLimits()
        }
    }

    private var started = 0L
    private var scheduled = false
    private val check = Runnable { reschedule(scheduled) }
    private fun remaining(value: Int) = value * 60_000L - (SystemClock.elapsedRealtime() - started)
    fun expired(value: Int) = value > 0 && remaining(value) <= 0

    fun start(isScheduled: Boolean) {
        started = SystemClock.elapsedRealtime()
        Log.i("PlusSession","start scheduled=$isScheduled")
        reschedule(isScheduled)
    }
    fun cancel() = handler.removeCallbacks(check)
    fun reschedule(isScheduled: Boolean) {
        cancel()
        scheduled = isScheduled
        val value = minutes(context, scheduled)
        val left = remaining(value)
        Log.i("PlusSession","minutes=$value elapsedMs=${SystemClock.elapsedRealtime()-started} stopOnLock=${stopOnLock(context)}")
        if (value == 0) return
        if (left <= 0) timeout() else handler.postDelayed(check, left)
    }
}
