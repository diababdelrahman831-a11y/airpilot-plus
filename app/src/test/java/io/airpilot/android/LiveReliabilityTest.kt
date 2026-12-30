// SPDX-License-Identifier: Apache-2.0
package io.airpilot.android

import android.media.AudioManager
import io.airpilot.android.capture.AudioStreamer
import io.airpilot.android.capture.LiveMediaGuard
import io.airpilot.android.providers.GeminiLiveTransport
import io.airpilot.android.service.releaseResource
import io.airpilot.android.ui.observeSessionStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.EOFException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class LiveReliabilityTest : GeminiLiveTransport.Callbacks {
    private class Socket(val listener: WebSocketListener, val req: Request) : WebSocket {
        var payload = ""
        var stopped = false
        override fun request() = req
        override fun queueSize() = 0L
        override fun send(text: String): Boolean { payload = text; return !stopped }
        override fun send(bytes: ByteString) = false
        override fun close(code: Int, reason: String?): Boolean { stopped = true; return true }
        override fun cancel() { stopped = true }
        fun message(body: String) = listener.onMessage(this, body)
        fun ready() = message("""{"setupComplete":{}}""")
        fun end(code: Int) = listener.onClosed(this, code, "")
        fun fail() = listener.onFailure(this, EOFException(), null)
    }

    private var starts = 0
    private var ends = 0
    private val sockets = LinkedBlockingQueue<Socket>()
    private var mode = AudioManager.MODE_NORMAL
    private val guard = LiveMediaGuard({ mode }).apply { focusChanged(AudioManager.AUDIOFOCUS_GAIN) }
    private val live = GeminiLiveTransport("test", "unused", callbacks = this,
        media = guard,
        client = object : WebSocket.Factory {
            override fun newWebSocket(request: Request, listener: WebSocketListener) =
                Socket(listener, request).also { sockets.add(it) }
        })

    private fun next(): Socket {
        val s = checkNotNull(sockets.poll(5, TimeUnit.SECONDS))
        s.listener.onOpen(s, Response.Builder().request(s.req).protocol(Protocol.HTTP_1_1)
            .code(101).message("Switching Protocols").build())
        return s
    }

    @After fun cleanup() = live.close()
    override fun onReady() { starts++ }
    override fun onClosed() { ends++ }
    override fun onError(message: String) { ends++ }
    override fun onAudioOut(pcm24k: ByteArray) = Unit
    override fun onTranscript(text: String) = Unit
    override fun onInterrupted() = Unit
    override fun onToolCall(callId: String, name: String, args: JSONObject) = Unit

    @Test fun plannedDrainWaitsForUsableHandleAndKeepsAudio() {
        live.connect()
        val old = next()
        old.ready()
        old.message("""{"sessionResumptionUpdate":{"newHandle":"invalid","resumable":false}}""")
        old.message("""{"goAway":{"timeLeft":"10s"}}""")
        assertFalse(old.stopped)
        old.message("""{"session_resumption_update":{"new_handle":"ok","resumable":true}}""")
        val current = next()
        assertTrue(old.stopped)
        assertEquals("ok", JSONObject(current.payload).getJSONObject("setup")
            .getJSONObject("sessionResumption").getString("handle"))
        old.fail()
        old.end(1000)
        current.ready()
        assertEquals(1, starts)
        assertEquals(0, ends)
    }

    @Test fun unexpectedClosuresAndFailedResumesShareBoundedBackoff() {
        live.connect()
        val first = next()
        first.ready()
        first.end(1000)
        first.fail()
        guard.focusChanged(AudioManager.AUDIOFOCUS_GAIN)
        assertFalse(live.sendAudioChunk(byteArrayOf(1, 2), checkNotNull(guard.beforeRead())))
        next().fail() // abnormal disconnection before setupComplete
        next().end(1011)
        val last = next()
        last.ready()
        assertEquals(0, ends)
        last.end(1006)
        assertEquals(1, starts)
        assertEquals(1, ends)
        assertTrue(sockets.isEmpty())
    }

    @Test fun shutdownCancelsPendingResume() {
        live.connect()
        val socket = next()
        socket.ready()
        socket.fail()
        live.close()
        assertNull(sockets.poll(600, TimeUnit.MILLISECONDS))
        assertEquals(0, ends)
    }

    @Test fun noMediaOrReconnectDuringCallEvenIfFocusReturns() {
        live.connect()
        val socket = next()
        socket.ready()
        guard.focusChanged(AudioManager.AUDIOFOCUS_GAIN)
        val old = checkNotNull(guard.beforeRead())
        val pcm = byteArrayOf(1, 2)
        assertTrue(live.sendAudioChunk(pcm, old))
        assertTrue(JSONObject(socket.payload).getJSONObject("realtimeInput").has("audio"))
        mode = AudioManager.MODE_IN_COMMUNICATION // Before the callback arrives.
        val previous = socket.payload
        assertFalse(live.sendAudioChunk(byteArrayOf(3, 4), old))
        assertEquals(previous, socket.payload)
        guard.focusChanged(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        socket.fail()
        guard.focusChanged(AudioManager.AUDIOFOCUS_GAIN)
        assertNull(sockets.poll(450, TimeUnit.MILLISECONDS))
        assertFalse(live.sendAudioChunk(pcm, old))
        assertFalse(live.sendScreenFrame(pcm, Long.MAX_VALUE, force = true))
        assertEquals(previous, socket.payload)
        mode = AudioManager.MODE_NORMAL
        val fresh = checkNotNull(guard.beforeRead())
        val next = next()
        next.ready()
        assertFalse(live.sendAudioChunk(pcm, old))
        assertFalse(live.sendScreenFrame(pcm, fresh.sinceMs - 1, force = true))
        assertTrue(live.sendAudioChunk(pcm, fresh))
        guard.close()
        assertFalse(live.sendAudioChunk(pcm, fresh))
    }

    @Test fun longCallPolicyCloseDefersUntilFocusAndFallsBackOnceOnBadHandle() {
        live.connect()
        val s = next()
        s.ready()
        s.message("""{"sessionResumptionUpdate":{"newHandle":"prior","resumable":true}}""")
        val old = checkNotNull(guard.beforeRead())
        guard.focusChanged(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        guard.modeChanged(AudioManager.MODE_RINGTONE)
        guard.modeChanged(AudioManager.MODE_IN_CALL)
        s.listener.onClosing(s, 1008, "idle")
        s.end(1008)
        s.fail()
        guard.modeChanged(AudioManager.MODE_NORMAL)
        assertNull(sockets.poll(400, TimeUnit.MILLISECONDS))
        assertEquals(0, ends)
        guard.focusChanged(AudioManager.AUDIOFOCUS_GAIN)
        val resume = next()
        assertEquals("prior", JSONObject(resume.payload).getJSONObject("setup")
            .getJSONObject("sessionResumption").getString("handle"))
        resume.end(1008)
        val fresh = next()
        assertFalse(JSONObject(fresh.payload).getJSONObject("setup")
            .getJSONObject("sessionResumption").has("handle"))
        fresh.ready()
        assertFalse(live.sendAudioChunk(byteArrayOf(1, 2), old))
        assertTrue(live.sendAudioChunk(byteArrayOf(1, 2), checkNotNull(guard.beforeRead())))
        assertEquals(1, starts)
        assertEquals(0, ends)
        fresh.end(1008)
        assertEquals(1, ends)
        assertTrue(sockets.isEmpty())
    }

    @Test fun callRejectsAllInputsAndInvalidatesOutstandingToolResults() {
        live.connect()
        val s = next()
        s.ready()
        val old = checkNotNull(guard.beforeRead())
        val initial = s.payload
        mode = AudioManager.MODE_IN_CALL
        assertFalse(live.sendTextContext("blocked", old))
        live.sendToolResponse("old", "test", JSONObject(), old)
        assertFalse(live.sendScreenFrame(byteArrayOf(9), Long.MAX_VALUE, force = true))
        assertFalse(live.sendAudioChunk(byteArrayOf(3, 4), old))
        assertEquals(initial, s.payload)
        mode = AudioManager.MODE_NORMAL
        val fresh = checkNotNull(guard.beforeRead())
        live.sendToolResponse("old", "test", JSONObject(), old)
        assertFalse(live.sendTextContext("late", old))
        assertEquals(initial, s.payload)
        assertTrue(live.sendTextContext("allowed", fresh))
        live.sendToolResponse("new", "test", JSONObject(), fresh)
        assertTrue(JSONObject(s.payload).has("toolResponse"))
    }

    @Test fun callCloseWithRevokedHandleUsesFreshSetupAfterModeThenFocus() {
        live.connect()
        val s = next()
        s.ready()
        s.message("""{"sessionResumptionUpdate":{"newHandle":"discard","resumable":true}}""")
        s.message("""{"sessionResumptionUpdate":{"resumable":false}}""")
        guard.modeChanged(AudioManager.MODE_IN_COMMUNICATION)
        guard.focusChanged(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        s.end(4001)
        guard.modeChanged(AudioManager.MODE_NORMAL)
        assertTrue(sockets.isEmpty())
        guard.focusChanged(AudioManager.AUDIOFOCUS_GAIN)
        val fresh = next()
        assertFalse(JSONObject(fresh.payload).getJSONObject("setup")
            .getJSONObject("sessionResumption").has("handle"))
        fresh.ready()
        assertEquals(1, starts)
        assertEquals(0, ends)
    }

    @Test fun blockedSetupAndPendingRetryDoNotConnectAfterStop() {
        live.connect()
        val s = sockets.take()
        mode = AudioManager.MODE_IN_CALL
        s.listener.onOpen(s, Response.Builder().request(s.req).protocol(Protocol.HTTP_1_1)
            .code(101).message("Switching Protocols").build())
        assertEquals("", s.payload)
        assertTrue(s.stopped)
        s.fail()
        guard.close()
        live.close()
        mode = AudioManager.MODE_NORMAL
        guard.focusChanged(AudioManager.AUDIOFOCUS_GAIN)
        assertNull(sockets.poll(400, TimeUnit.MILLISECONDS))
        assertEquals(0, ends)
    }

    @Test fun callDuringBackoffBlocksNetworkAndJsonErrorOnResumeFallsBack() {
        live.connect()
        val s = next()
        s.ready()
        s.message("""{"sessionResumptionUpdate":{"newHandle":"prior","resumable":true}}""")
        s.fail()
        guard.modeChanged(AudioManager.MODE_IN_CALL)
        assertNull(sockets.poll(500, TimeUnit.MILLISECONDS))
        guard.modeChanged(AudioManager.MODE_NORMAL)
        val resume = next()
        resume.message("""{"error":{"message":"expired"}}""")
        val fresh = next()
        assertFalse(JSONObject(fresh.payload).getJSONObject("setup").getJSONObject("sessionResumption").has("handle"))
        fresh.ready()
        assertEquals(1, starts)
        assertEquals(0, ends)
    }

    @Test fun stopBeforeSetupCannotReopenOrSend() {
        live.connect()
        val socket = next()
        guard.focusChanged(AudioManager.AUDIOFOCUS_GAIN)
        val ticket = checkNotNull(guard.beforeRead())
        guard.close()
        live.close()
        socket.ready()
        guard.focusChanged(AudioManager.AUDIOFOCUS_GAIN)
        assertEquals(0, starts)
        assertNull(guard.beforeRead())
        assertFalse(live.sendAudioChunk(byteArrayOf(1, 2), ticket))
        assertTrue(socket.stopped)
    }

    @Test fun policyCloseIsTerminal() {
        live.connect()
        val socket = next()
        socket.ready()
        socket.end(1008)
        assertEquals(1, ends)
        assertTrue(sockets.isEmpty())
    }

    @Test fun invalidBlockingReadCannotSpin() {
        AudioStreamer.checkRead(640)
        for (result in listOf(0, -1, -2, -3, -6)) {
            assertThrows(IllegalStateException::class.java) { AudioStreamer.checkRead(result) }
        }
    }

    @Test fun failedReleaseDoesNotSkipOtherOwners() {
        val released = mutableListOf<String>()
        releaseResource("route") { throw IllegalArgumentException("already unbound") }
        releaseResource("audio") { released.add("audio") }
        releaseResource("capture") { released.add("capture") }
        assertEquals(listOf("audio", "capture"), released)
    }

    @Test fun visibleHomeRefreshesAfterTimeoutAndStopsObservingWhenPaused() = runTest {
        val status = MutableStateFlow("connecting")
        val rendered = mutableListOf<String>()
        val job = observeSessionStatus(status) { rendered += status.value }
        yield()
        status.value = "listening"
        yield()
        status.value = "timeout"
        yield()
        job.cancel()
        status.value = "another session"
        yield()
        assertEquals(listOf("connecting", "listening", "timeout"), rendered)
    }
}
