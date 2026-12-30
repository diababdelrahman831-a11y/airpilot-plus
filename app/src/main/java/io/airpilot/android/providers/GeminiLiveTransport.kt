// SPDX-License-Identifier: Apache-2.0
// Copyright 2026 Peter Adel / AirPilot Contributors
// https://github.com/0PeterAdel/airpilot

package io.airpilot.android.providers

import android.util.Base64
import android.util.Log
import io.airpilot.android.agent.ActionParser
import io.airpilot.android.agent.PromptBuilder
import io.airpilot.android.capture.LiveMediaGuard
import io.airpilot.android.capture.LiveMediaGuard.Input
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.atomic.AtomicLong

/**
 * Bidirectional WebSocket transport for Google Gemini Live API (`BidiGenerateContent`).
 * Supports:
 * - Real-time 16 kHz PCM16LE mic audio streaming
 * - Adaptive <= 1 FPS JPEG screen frame streaming with WS backpressure guard
 * - 24 kHz PCM16LE assistant audio playback + barge-in interruption
 * - Tool calling (`toolCall` -> `toolResponse`)
 * - Low-latency VAD, mediaResolution, sliding-window context compression & safe setup fallback
 * - Session resumption with exponential backoff reconnect
 */
internal class GeminiLiveTransport(
    private val model: String,
    private val apiKey: String,
    private val baseUrl: String = ProviderType.GEMINI.defaultBaseUrl,
    private val callbacks: Callbacks,
    private val client: WebSocket.Factory = defaultWsClient(),
    private val memoryBlock: String = "",
    private val mediaResolution: String? = DEFAULT_MEDIA_RESOLUTION,
    private val networkMonitor: NetworkQualityMonitor? = null,
    private val media: LiveMediaGuard? = null,
) : AutoCloseable {

    interface Callbacks {
        fun onReady()
        fun onAudioOut(pcm24k: ByteArray)
        fun onTranscript(text: String)
        fun onUserTranscript(text: String, isFinal: Boolean) {}
        fun onInterrupted()
        fun onToolCall(callId: String, name: String, args: JSONObject)
        fun onError(message: String)
        fun onClosed()
    }

    companion object {
        const val MIN_FRAME_INTERVAL_MS = 1000L // Idle Gemini Live video cap: <= 1 FPS
        const val FORCE_FRAME_INTERVAL_MS = 180L // Immediate post-action screen refresh guard
        const val MAX_WS_QUEUE_BYTES_FOR_VIDEO = 48_000L
        const val DEFAULT_MEDIA_RESOLUTION = "MEDIA_RESOLUTION_LOW"
        const val MAX_RECONNECT_ATTEMPTS = 3
        internal val RECONNECT_BACKOFF_MS = longArrayOf(300L, 900L, 2000L)

        fun defaultWsClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()

        fun buildWsUrl(restBaseUrl: String): String {
            val trimmed = restBaseUrl.trim().trimEnd('/')
            if ((trimmed.startsWith("wss://") || trimmed.startsWith("ws://")) && trimmed.contains("BidiGenerateContent")) {
                return trimmed
            }
            val uri = URI(trimmed)
            val scheme = if (uri.scheme == "http" || uri.scheme == "ws") "ws" else "wss"
            val host = uri.authority ?: "generativelanguage.googleapis.com"
            val version = uri.path.split('/').firstOrNull { it.startsWith("v") } ?: "v1beta"
            return "$scheme://$host/ws/google.ai.generativelanguage.$version.GenerativeService.BidiGenerateContent"
        }

        fun buildSetupPayload(
            model: String,
            systemInstruction: String = PromptBuilder.GEMINI_LIVE_SYSTEM_PROMPT,
            tools: JSONArray = ActionParser.liveToolDeclarations(),
            resumptionHandle: String? = null,
            mediaResolution: String? = DEFAULT_MEDIA_RESOLUTION,
            includeLatencyTuning: Boolean = true,
        ): JSONObject {
            val resource = if (model.startsWith("models/")) model else "models/$model"
            val resumption = JSONObject()
            if (!resumptionHandle.isNullOrBlank()) {
                resumption.put("handle", resumptionHandle)
            }
            val generationConfig = JSONObject()
                .put("responseModalities", JSONArray().put("AUDIO"))
            if (includeLatencyTuning && !mediaResolution.isNullOrBlank()) {
                generationConfig.put("mediaResolution", mediaResolution)
            }
            val realtimeInputConfig = JSONObject()
                .put("activityHandling", "START_OF_ACTIVITY_INTERRUPTS")
            if (includeLatencyTuning) {
                realtimeInputConfig.put(
                    "automaticActivityDetection",
                    JSONObject()
                        .put("disabled", false)
                        .put("startOfSpeechSensitivity", "START_SENSITIVITY_LOW")
                        .put("endOfSpeechSensitivity", "END_SENSITIVITY_HIGH")
                        .put("silenceDurationMs", 450),
                )
            }
            val compression = if (includeLatencyTuning) {
                JSONObject()
                    .put("triggerTokens", 24000)
                    .put("slidingWindow", JSONObject().put("targetTokens", 12000))
            } else {
                JSONObject().put("slidingWindow", JSONObject())
            }
            val setup = JSONObject()
                .put("model", resource)
                .put("generationConfig", generationConfig)
                .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemInstruction))))
                .put("tools", JSONArray().put(JSONObject().put("functionDeclarations", tools)))
                .put("outputAudioTranscription", JSONObject())
                .put("inputAudioTranscription", JSONObject())
                .put("realtimeInputConfig", realtimeInputConfig)
                .put("contextWindowCompression", compression)
                .put("sessionResumption", resumption)
            return JSONObject().put("setup", setup)
        }

        internal fun shouldSendFrame(
            nowMs: Long,
            lastFrameAtMs: Long,
            force: Boolean,
            queueSizeBytes: Long,
            networkTier: NetworkTier,
            visualHash: Long,
            lastSentVisualHash: Long,
            uiFingerprint: String,
            lastSentUiFingerprint: String,
        ): Boolean {
            if (queueSizeBytes >= MAX_WS_QUEUE_BYTES_FOR_VIDEO) return false
            if (!force && networkTier == NetworkTier.SLOW) return false
            val minGap = if (force) FORCE_FRAME_INTERVAL_MS else MIN_FRAME_INTERVAL_MS
            if (nowMs - lastFrameAtMs < minGap) return false
            if (!force &&
                visualHash != 0L &&
                visualHash == lastSentVisualHash &&
                (uiFingerprint.isEmpty() || uiFingerprint == lastSentUiFingerprint)
            ) {
                return false
            }
            return true
        }
    }

    private val closed = AtomicBoolean(false)
    private val ready = AtomicBoolean(false)
    private val useMinimalSetup = AtomicBoolean(false)
    private var reconnectAttempts = 0
    private var readySinceNs = 0L
    private var setupDeadline: ScheduledFuture<*>? = null
    private var draining = false
    private val lastFrameAtMs = AtomicLong(0L)
    private val lastSentVisualHash = AtomicLong(0L)
    @Volatile private var lastSentUiFingerprint: String = ""
    @Volatile private var ws: WebSocket? = null
    @Volatile private var resumptionHandle: String? = null
    @Volatile private var rotating = false
    private val reconnectScheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "AirPilot-LiveReconnect").apply { isDaemon = true }
    }

    fun queueSizeBytes(): Long = ws?.queueSize() ?: 0L

    internal fun isUsingMinimalSetup(): Boolean = useMinimalSetup.get()

    private var audioStarted = false
    private var resuming = false

    private fun scheduleConnect(delayMs: Long) {
        if (closed.get()) return
        try {
            reconnectScheduler.schedule({
                try {
                    connect()
                } catch (e: Exception) {
                    if (!closed.get()) callbacks.onError("Gemini Live reconnect failed: ${e.javaClass.simpleName}")
                }
            }, delayMs, TimeUnit.MILLISECONDS)
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            if (!closed.get()) throw e
        }
    }

    @Synchronized
    private fun current(socket: WebSocket) = !closed.get() && socket === ws

    @Synchronized
    fun connect() {
        if (closed.get() || ws != null) return
        if (media?.deferIfBlocked { scheduleConnect(0) } == true) {
            Log.i("PlusSocket", "deferred until normal mode and focus")
            return
        }
        if (apiKey.isBlank()) {
            callbacks.onError("Missing Gemini API key")
            return
        }
        val url = buildWsUrl(baseUrl)
        val request = Request.Builder()
            .url(url)
            .header("x-goog-api-key", apiKey)
            .build()

        val handle = resumptionHandle
        resuming = handle != null
        Log.i("PlusSocket", "connect resume=$resuming")
        val socket = client.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (!current(webSocket)) return
                    val sysPrompt = if (memoryBlock.isNotBlank()) {
                        "${PromptBuilder.GEMINI_LIVE_SYSTEM_PROMPT}\n\n$memoryBlock"
                    } else {
                        PromptBuilder.GEMINI_LIVE_SYSTEM_PROMPT
                    }
                    val setup = buildSetupPayload(
                        model = model,
                        systemInstruction = sysPrompt,
                        resumptionHandle = handle,
                        mediaResolution = mediaResolution,
                        includeLatencyTuning = !useMinimalSetup.get(),
                    )
                    val encoded = setup.toString()
                    val ticket = media?.permit()
                    val sent = if (media == null) webSocket.send(encoded) else
                        ticket != null && media.enqueue(ticket, Input.SETUP) {
                            !closed.get() && ws === webSocket && webSocket.send(encoded)
                        }
                    if (!sent) webSocket.cancel()
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (current(webSocket)) handleServerMessage(text, webSocket)
                }

                override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                    if (current(webSocket)) handleServerMessage(bytes.utf8(), webSocket)
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (!current(webSocket)) return
                    val code = response?.code
                    Log.w("PlusSocket", "failure http=$code type=${t.javaClass.simpleName}")
                    if (recover(webSocket, code == null || code in 500..599)) return
                    val detail = sanitizeError(t.message ?: t.javaClass.simpleName, apiKey)
                    callbacks.onError(if (code != null) "Gemini Live HTTP $code: $detail" else "Gemini Live error: $detail")
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    if (!current(webSocket)) return
                    Log.i("PlusSocket", "closing code=$code reason=${sanitizeError(reason, apiKey)}")
                    val paused = media != null && media.permit() == null
                    webSocket.close(1000, null)
                    if (paused) recover(webSocket, transient = true, closedDuringPause = true)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (!current(webSocket)) return
                    Log.i("PlusSocket", "closed code=$code reason=${sanitizeError(reason, apiKey)}")
                    if (recover(webSocket, code in setOf(1000, 1001, 1006, 1011, 1012, 1013))) return
                    callbacks.onClosed()
                }
            },
        )
        ws = socket
        setupDeadline = reconnectScheduler.schedule({
            synchronized(this) {
                if (current(socket) && !ready.get()) {
                    Log.w("PlusSocket", "setup timeout")
                    socket.cancel()
                    if (!recover(socket, true)) callbacks.onError("Gemini Live setup timeout")
                }
            }
        }, 25, TimeUnit.SECONDS)
    }

    // One owner per socket. Invalidate it before backoff, including on a failed resume.
    @Synchronized
    private fun recover(socket: WebSocket, transient: Boolean, closedDuringPause: Boolean = false): Boolean {
        if (!current(socket)) return true
        setupDeadline?.cancel(false)
        val wasReady = ready.getAndSet(false)
        ws = null
        draining = false
        val paused = closedDuringPause || (media != null && media.permit() == null)
        if (paused || resuming) {
            // A rejected handle gets exactly one fresh setup. A call never spends retry budget.
            if (resuming) resumptionHandle = null
            if (paused) reconnectAttempts = 0
            rotating = true
            Log.i("PlusSocket", "recover paused=$paused fresh=${resumptionHandle == null}")
            connect()
            return true
        }
        if (!transient) return false
        if (!audioStarted && useMinimalSetup.compareAndSet(false, true)) {
            rotateSocket()
            return true
        }
        if (wasReady && System.nanoTime() - readySinceNs >= TimeUnit.SECONDS.toNanos(30)) {
            reconnectAttempts = 0
        }
        if (reconnectAttempts >= MAX_RECONNECT_ATTEMPTS) return false
        val delayMs = RECONNECT_BACKOFF_MS[reconnectAttempts++]
        rotating = true
        Log.i("PlusSocket", "retry=$reconnectAttempts delayMs=$delayMs resume=${resumptionHandle != null}")
        scheduleConnect(delayMs)
        return true
    }

    fun sendAudioChunk(pcm16k: ByteArray, ticket: LiveMediaGuard.Permit): Boolean {
        val socket = ws ?: return false
        if (closed.get() || !ready.get() || pcm16k.isEmpty()) return false
        val msg = JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "audio",
                JSONObject()
                    .put("mimeType", "audio/pcm;rate=16000")
                    .put("data", encodeBase64(pcm16k)),
            ),
        ).toString()
        return media?.enqueue(ticket, Input.AUDIO, pcm16k) {
            !closed.get() && ready.get() && socket === ws && socket.send(msg)
        } == true
    }

    fun sendScreenFrame(
        jpeg: ByteArray,
        capturedAtMs: Long,
        nowMs: Long = System.currentTimeMillis(),
        force: Boolean = false,
        visualHash: Long = 0L,
        uiFingerprint: String = "",
    ): Boolean {
        val socket = ws ?: return false
        if (closed.get() || !ready.get() || jpeg.isEmpty()) return false
        val ticket = media?.permit() ?: return false
        if (capturedAtMs <= ticket.sinceMs) return false
        val queued = socket.queueSize()
        networkMonitor?.recordQueueBytes(queued)
        val tier = networkMonitor?.currentTier() ?: NetworkTier.FAST
        val prev = lastFrameAtMs.get()
        if (!shouldSendFrame(
                nowMs = nowMs,
                lastFrameAtMs = prev,
                force = force,
                queueSizeBytes = queued,
                networkTier = tier,
                visualHash = visualHash,
                lastSentVisualHash = lastSentVisualHash.get(),
                uiFingerprint = uiFingerprint,
                lastSentUiFingerprint = lastSentUiFingerprint,
            )
        ) {
            return false
        }
        if (!lastFrameAtMs.compareAndSet(prev, nowMs)) return false
        if (visualHash != 0L) lastSentVisualHash.set(visualHash)
        if (uiFingerprint.isNotEmpty()) lastSentUiFingerprint = uiFingerprint
        val msg = JSONObject().put(
            "realtimeInput",
            JSONObject().put(
                "video",
                JSONObject()
                    .put("mimeType", "image/jpeg")
                    .put("data", encodeBase64(jpeg)),
            ),
        )
        val encoded = msg.toString()
        return media.enqueue(ticket, Input.SCREEN) {
            !closed.get() && ready.get() && socket === ws && socket.send(encoded)
        }
    }

    fun sendTextContext(text: String, ticket: LiveMediaGuard.Permit): Boolean {
        if (text.isBlank()) return false
        val msg = JSONObject().put("realtimeInput", JSONObject().put("text", text))
        return sendControl(msg, ticket, Input.TEXT)
    }

    fun sendToolResponse(callId: String, name: String, responseObj: JSONObject, ticket: LiveMediaGuard.Permit) {
        val fnResp = JSONObject()
            .put("id", callId)
            .put("name", name)
            .put("response", responseObj)
        val payload = JSONObject().put(
            "toolResponse",
            JSONObject().put("functionResponses", JSONArray().put(fnResp)),
        )
        sendControl(payload, ticket, Input.TOOL)
    }

    private fun sendControl(payload: JSONObject, ticket: LiveMediaGuard.Permit, kind: Input): Boolean {
        val socket = ws ?: return false
        val encoded = payload.toString()
        return media?.enqueue(ticket, kind) {
            !closed.get() && ready.get() && socket === ws && socket.send(encoded)
        } == true
    }

    internal fun handleServerMessage(raw: String, source: WebSocket? = ws) {
        if (closed.get()) return
        val msg = runCatching { JSONObject(raw) }.getOrNull() ?: return

        msg.optJSONObject("error")?.let { err ->
            synchronized(this) {
                if (closed.get() || source !== ws) return
                if (source != null && (resuming || (media != null && media.permit() == null))) {
                    recover(source, transient = true)
                    source.cancel()
                    return
                }
            }
            if (!ready.get() && !closed.get() && useMinimalSetup.compareAndSet(false, true)) {
                Log.w("AirPilot", "Gemini Live setup rejected optional tuning; retrying minimal setup")
                if (ws != null) rotateSocket()
                return
            }
            val detail = sanitizeError(err.optString("message", err.optString("status", "unknown")), apiKey)
            callbacks.onError("Gemini Live error: $detail")
            return
        }

        val resumption = msg.optJSONObject("sessionResumptionUpdate") ?: msg.optJSONObject("session_resumption_update")
        if (resumption != null) {
            val handle = resumption.optString("newHandle", resumption.optString("new_handle", ""))
            if (!resumption.optBoolean("resumable", true)) resumptionHandle = null
            else if (handle.isNotBlank()) resumptionHandle = handle
        }

        if (msg.has("goAway") || msg.has("go_away")) {
            Log.i("PlusSocket", "goAway resumable=${resumptionHandle != null}")
            draining = true
        }
        if (draining && resumptionHandle != null && ready.get()) {
            rotateSocket()
            return
        }

        if (msg.has("setupComplete") || msg.has("setup_complete")) {
            synchronized(this) {
                if (closed.get() || source !== ws) return
                setupDeadline?.cancel(false)
                if (!ready.getAndSet(true)) readySinceNs = System.nanoTime()
                Log.i("PlusSocket", "setupComplete rotating=$rotating resumed=$resuming")
                resuming = false
                rotating = false
                if (!audioStarted) {
                    audioStarted = true
                    callbacks.onReady()
                }
            }
            return
        }

        val toolCall = msg.optJSONObject("toolCall")
        if (toolCall != null) {
            val calls = toolCall.optJSONArray("functionCalls")
            if (calls != null) {
                for (i in 0 until calls.length()) {
                    val fc = calls.optJSONObject(i) ?: continue
                    val id = fc.optString("id", "")
                    val name = fc.optString("name", "")
                    val args = fc.optJSONObject("args") ?: JSONObject()
                    if (name.isNotBlank()) callbacks.onToolCall(id, name, args)
                }
            }
        }

        val serverContent = msg.optJSONObject("serverContent") ?: msg.optJSONObject("server_content") ?: return
        if (serverContent.optBoolean("interrupted", false)) {
            Log.i("PlusSocket", "interrupted")
            callbacks.onInterrupted()
            return
        }

        val inTx = serverContent.optJSONObject("inputTranscription") ?: serverContent.optJSONObject("input_transcription")
        val inText = inTx?.optString("text", "").orEmpty()
        val turnComplete = serverContent.optBoolean("turnComplete", false) ||
            serverContent.optBoolean("turn_complete", false) ||
            serverContent.optBoolean("generationComplete", false) ||
            serverContent.optBoolean("generation_complete", false)
        if (inText.isNotEmpty() || turnComplete) {
            Log.i("PlusSocket", "inputText=${inText.isNotEmpty()} complete=$turnComplete")
            callbacks.onUserTranscript(inText, turnComplete)
        }

        val outTx = serverContent.optJSONObject("outputTranscription") ?: serverContent.optJSONObject("output_transcription")
        outTx?.optString("text", "")?.takeIf { it.isNotBlank() }?.let(callbacks::onTranscript)

        val modelTurn = serverContent.optJSONObject("modelTurn") ?: serverContent.optJSONObject("model_turn") ?: return
        val parts = modelTurn.optJSONArray("parts") ?: return
        for (i in 0 until parts.length()) {
            val part = parts.optJSONObject(i) ?: continue
            if (part.optBoolean("thought", false)) continue
            val inline = part.optJSONObject("inlineData") ?: part.optJSONObject("inline_data")
            if (inline != null) {
                val b64 = inline.optString("data", "")
                if (b64.isNotEmpty()) {
                    val audio = decodeBase64(b64)
                    if (audio.isNotEmpty()) callbacks.onAudioOut(audio)
                }
            }
            val text = part.optString("text", "")
            if (text.isNotBlank()) callbacks.onTranscript(text)
        }
    }

    @Synchronized
    private fun rotateSocket() {
        if (closed.get()) return
        setupDeadline?.cancel(false)
        draining = false
        ready.set(false)
        rotating = true
        Log.i("AirPilot", "Rotating Gemini Live WebSocket (minimal=${useMinimalSetup.get()}, resume=${resumptionHandle != null})")
        val old = ws
        ws = null
        old?.close(1000, "resuming")
        connect()
    }

    @Synchronized
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        ready.set(false)
        runCatching { reconnectScheduler.shutdownNow() }
        ws?.cancel()
        ws = null
    }

    private fun decodeBase64(b64: String): ByteArray =
        try {
            Base64.decode(b64, Base64.DEFAULT)
        } catch (_: Throwable) {
            java.util.Base64.getDecoder().decode(b64)
        }
}
