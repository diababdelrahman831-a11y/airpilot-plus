// SPDX-License-Identifier: Apache-2.0
package io.airpilot.android

import android.media.AudioManager
import io.airpilot.android.capture.LiveMediaGuard
import org.junit.Assert.*
import org.junit.Test

class LiveMediaGuardTest {
    private var mode = AudioManager.MODE_NORMAL
    private var failed = false
    private var blocks = 0
    private var sends = 0
    private val guard = LiveMediaGuard({ check(!failed); mode }, { blocks++ })
    private fun gain() = guard.focusChanged(AudioManager.AUDIOFOCUS_GAIN)
    private fun send(ticket: LiveMediaGuard.Permit) =
        guard.enqueue(ticket, LiveMediaGuard.Input.AUDIO) { sends++; true }

    @Test fun noAdmissionUntilGrantedAndNeverAfterShutdown() {
        assertNull(guard.beforeRead())
        guard.modeChanged(AudioManager.MODE_NORMAL)
        assertNull(guard.beforeRead())
        gain()
        val ticket = checkNotNull(guard.beforeRead())
        assertTrue(send(ticket))
        guard.close()
        guard.close()
        gain()
        guard.modeChanged(AudioManager.MODE_NORMAL)
        assertNull(guard.beforeRead())
        assertFalse(send(ticket))
        assertEquals(1, sends)
    }

    @Test fun everyLossBlocksEvenWhenModeIsNormal() {
        gain()
        for (loss in listOf(AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK)) {
            val before = checkNotNull(guard.beforeRead())
            guard.focusChanged(loss)
            guard.modeChanged(AudioManager.MODE_NORMAL)
            assertNull(guard.beforeRead())
            assertFalse(send(before))
            gain()
            assertFalse(send(before))
            assertTrue(send(checkNotNull(guard.beforeRead())))
        }
        assertEquals(3, sends)
        assertEquals(3, blocks)
    }

    @Test fun ringtoneCallVoipAndUnknownModeAllInvalidateInflightRead() {
        gain()
        for (unsafe in listOf(AudioManager.MODE_RINGTONE, AudioManager.MODE_IN_CALL,
            AudioManager.MODE_IN_COMMUNICATION, AudioManager.MODE_CALL_SCREENING, AudioManager.MODE_INVALID, 100)) {
            val before = checkNotNull(guard.beforeRead())
            mode = unsafe
            assertFalse(send(before))
            guard.modeChanged(unsafe)
            gain()
            mode = AudioManager.MODE_NORMAL
            assertNull(guard.beforeRead())
            guard.modeChanged(mode)
            assertFalse(send(before))
            assertTrue(send(checkNotNull(guard.beforeRead())))
        }
        assertEquals(6, sends)
        assertEquals(6, blocks)
    }

    @Test fun modeRecoveryBeforeFocusCannotResumeTheMic() {
        gain()
        val before = checkNotNull(guard.beforeRead())
        guard.modeChanged(AudioManager.MODE_RINGTONE)
        guard.focusChanged(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        guard.modeChanged(AudioManager.MODE_IN_COMMUNICATION)
        guard.modeChanged(AudioManager.MODE_NORMAL)
        assertNull(guard.beforeRead())
        assertFalse(send(before))
        gain()
        assertTrue(send(checkNotNull(guard.beforeRead())))
        assertEquals(1, blocks)
    }

    @Test fun failedModeReadFailsClosedEvenWithoutCallbacks() {
        gain()
        val before = checkNotNull(guard.beforeRead())
        failed = true
        assertFalse(send(before))
        assertNull(guard.beforeRead())
        failed = false
        assertFalse(send(before))
        assertTrue(send(checkNotNull(guard.beforeRead())))
        assertEquals(1, sends)
    }
}
