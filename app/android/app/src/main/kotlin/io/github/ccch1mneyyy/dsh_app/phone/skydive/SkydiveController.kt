package io.github.ccch1mneyyy.dsh_app.phone.skydive

import android.Manifest
import android.app.Activity
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import android.view.WindowManager
import io.github.ccch1mneyyy.dsh_app.BuildConfig
import io.github.ccch1mneyyy.dsh_app.phone.PhoneControl
import io.github.ccch1mneyyy.dsh_app.phone.PhonePolicies
import io.github.ccch1mneyyy.dsh_app.phone.background.BackgroundControl
import io.github.ccch1mneyyy.dsh_app.phone.background.Proto
import io.github.ccch1mneyyy.dsh_app.phone.background.SkydiveStreamSession
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * End-to-end orchestrator for Skydive real-time phone control on Android:
 * - `probe`: POC 1 connectivity check (`/realtime/sd` + ICE + `skydive_v1` + `session.created` + RTT).
 * - `startSession` / `runOnceTask`: POC 2 & experimental `PhoneOperatorBridge` channel supporting
 *   `background_virtual` (privileged VirtualDisplay + H.264 socket), `main_privileged`
 *   (MediaProjection + privileged InputManager on Display 0), and `main_a11y` (MediaProjection + A11y).
 *
 * Security invariant: `accessToken` is held strictly in memory for the HTTP handshake and never
 * logged, stored, or echoed in events/errors.
 */
class SkydiveController(
    private val appContext: Context,
    private val activityProvider: () -> Activity? = { null },
    private val emitEvent: (Map<String, Any?>) -> Unit = {},
    private val micPermissionChecker: () -> Boolean = {
        appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    },
) {
    data class StartParams(
        val accessToken: String,
        val accountId: String,
        val prompt: String = "",
        val captureMode: String = MODE_BACKGROUND_VIRTUAL,
        val speed: String = "default",
        val model: String? = null,
        val reasoning: String = "low",
        val once: Boolean = false,
        val maxDurationSec: Int = 0,
        val initialPackage: String? = null,
        val allowSettings: Boolean = false,
        val uiContext: Boolean = true,
        val voiceEnabled: Boolean = false,
        val voicePlayback: Boolean = true,
        val drawingEnabled: Boolean = true,
        val overlayEnabled: Boolean = true,
    ) {
        override fun toString(): String =
            "StartParams(captureMode=$captureMode, speed=$speed, model=$model, reasoning=$reasoning, once=$once, maxDurationSec=$maxDurationSec, initialPackage=$initialPackage, allowSettings=$allowSettings, uiContext=$uiContext, voiceEnabled=$voiceEnabled, voicePlayback=$voicePlayback, drawingEnabled=$drawingEnabled, overlayEnabled=$overlayEnabled)"
    }

    private class PendingConfirm(
        val commandId: String,
        val prompt: String,
    ) {
        val latch = CountDownLatch(1)
        val approvedRef = AtomicReference<Boolean?>(null)
        val cancelled = AtomicBoolean(false)

        fun resolve(approved: Boolean): Boolean {
            if (cancelled.get()) return false
            if (!approvedRef.compareAndSet(null, approved)) return false
            latch.countDown()
            return true
        }

        fun cancel(): Boolean {
            if (!cancelled.compareAndSet(false, true)) return false
            latch.countDown()
            return true
        }
    }

    private data class CompletionSummary(
        val completed: Boolean,
        val stopReason: String,
        val actionsExecuted: Int,
        val summary: String,
        val topPackage: String?,
        val errorCode: String?,
        val errorMessage: String?,
    )

    private class ActiveSession(
        val params: StartParams,
        val physW: Int,
        val physH: Int,
        val streamW: Int,
        val streamH: Int,
        val geometry: GeometryTracker,
        val planner: SkydiveActionPlanner,
        val safetyGuard: SkydiveSafetyGuard,
        val startedAtMs: Long,
    ) {
        val webrtcRef = AtomicReference<SkydiveWebRtcSession?>(null)
        val borrowRef = AtomicReference<BackgroundControl.SkydiveBorrow?>(null)
        val socketRef = AtomicReference<Closeable?>(null)
        @Volatile var readerThread: Thread? = null
        @Volatile var screenOffReceiver: BroadcastReceiver? = null
        @Volatile var telemetryFuture: ScheduledFuture<*>? = null
        @Volatile var watchdogFuture: ScheduledFuture<*>? = null
        val disconnectGraceLock = Any()
        @Volatile var disconnectGraceFuture: ScheduledFuture<*>? = null
        val disconnectGraceGen = AtomicLong(0)
        val reconnectLock = Any()
        val reconnectBackoff = ReconnectBackoff()
        val bitrateController = AdaptiveBitrateController()
        val reconnecting = AtomicBoolean(false)
        val telemetryTicks = AtomicLong(0)
        @Volatile var lastRttMs: Double? = null
        @Volatile var lastFractionLost: Double? = null
        val pendingConfirmRef = AtomicReference<PendingConfirm?>(null)
        val streamingPreviews = ConcurrentHashMap<String, String>()
        @Volatile var sessionId: String? = null
        @Volatile var phase: String = PHASE_STARTING
        @Volatile var topPackage: String? = null
        @Volatile var safetyPaused: Boolean = false
        @Volatile var safetyRule: String? = null
        @Volatile var safetyReason: String? = null
        @Volatile var lastActionSummary: String? = null
        @Volatile var cachedConfigFrame: ByteArray? = null
        @Volatile var cachedIdrFrame: ByteArray? = null
        @Volatile var cachedIdrPtsUs: Long = 0L
        @Volatile var usesProjection: Boolean = false
        @Volatile var micMuted: Boolean = false
        @Volatile var speakerMuted: Boolean = if (params.voiceEnabled) !params.voicePlayback else true
        val initialPromptSent = AtomicBoolean(false)
        val stopping = AtomicBoolean(false)
        val actionsExecuted = AtomicInteger(0)
        val completionLatch = CountDownLatch(1)
        val completionRef = AtomicReference<CompletionSummary?>(null)
    }

    private val sessionLock = Any()
    @Volatile private var active: ActiveSession? = null

    private val a11yExecutor = SkydiveA11yExecutor(appContext)
    private val overlayHost = SkydiveOverlayHost(appContext)
    private val annotationOverlay = SkydiveAnnotationOverlay(overlayHost)
    private val hudOverlay = SkydiveHudOverlay(
        host = overlayHost,
        callbacks = object : SkydiveHudOverlay.Callbacks {
            override fun onToggleMicMute() {
                asyncExecutor.execute {
                    val cur = active ?: return@execute
                    if (!cur.stopping.get() && cur.params.voiceEnabled) {
                        setMicMuted(!cur.micMuted)
                    }
                }
            }

            override fun onSendText(text: String) {
                asyncExecutor.execute {
                    sendInstruction(text)
                }
            }

            override fun onClearAnnotations() {
                asyncExecutor.execute {
                    clearAnnotations()
                }
            }

            override fun onResolveConfirm(commandId: String, approved: Boolean) {
                asyncExecutor.execute {
                    resolveConfirm(commandId, approved)
                }
            }

            override fun onStop() {
                asyncExecutor.execute {
                    stopSession("user_stopped")
                }
            }
        },
    )
    private val commandExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "dsh-skydive-cmd").apply { isDaemon = true }
    }
    private val asyncExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "dsh-skydive-io").apply { isDaemon = true }
    }
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "dsh-skydive-sched").apply { isDaemon = true }
    }

    // ---- status ------------------------------------------------------------

    fun status(): Map<String, Any?> {
        val (physW, physH) = physicalDisplaySize()
        val rec = computeStreamSize(physW, physH, DEFAULT_MAX_LONG_EDGE)
        val priv = runCatching { BackgroundControl.get(appContext).privilegedSummary() }.getOrNull()
        val overlay = overlayHost.overlayStatus()
        val cur = active
        val isActive = cur != null && !cur.stopping.get()
        val voiceActive = isActive && cur!!.params.voiceEnabled
        return linkedMapOf(
            "privilegedMode" to (priv?.mode ?: "off"),
            "privilegedReady" to (priv?.ready == true),
            "a11yConnected" to a11yExecutor.isConnected(),
            "active" to isActive,
            "phase" to (cur?.phase ?: PHASE_IDLE),
            "deviceWidth" to physW,
            "deviceHeight" to physH,
            "recommendedStreamWidth" to rec.width,
            "recommendedStreamHeight" to rec.height,
            "micPermissionGranted" to runCatching { micPermissionChecker() }.getOrDefault(false),
            "voiceEnabled" to voiceActive,
            "micMuted" to (if (voiceActive) cur!!.micMuted else false),
            "speakerMuted" to (if (voiceActive) cur!!.speakerMuted else true),
            "overlayMode" to (overlay["mode"] as? String ?: SkydiveOverlayHost.MODE_NONE),
            "overlayAvailable" to (overlay["available"] == true),
            "drawingCount" to annotationOverlay.count(),
        )
    }

    fun openOverlaySettings(): Map<String, Any?> {
        val opened = overlayHost.openOverlaySettings()
        return mapOf("ok" to opened)
    }

    // ---- POC 1: probe ------------------------------------------------------

    fun probe(
        accessToken: String,
        accountId: String,
        speed: String = "default",
        model: String? = null,
        reasoning: String = "low",
    ): Map<String, Any?> {
        if (accessToken.isBlank() || accountId.isBlank()) {
            return probeFailure("missing_credentials", "请先登录有效的 ChatGPT 账号")
        }
        val resolvedModel = SkydiveHandshakeClient.resolveModel(speed, model)
        val config = SkydiveSessionConfig(
            platform = "macos",
            reasoningEffort = normalizeReasoning(reasoning),
            model = resolvedModel,
            enableDrawing = false,
            enablePreviews = false,
            enableExtensions = false,
        )
        val creds = SkydiveCredentials(accessToken, accountId)

        val iceLatch = CountDownLatch(1)
        val createdLatch = CountDownLatch(1)
        val errorRef = AtomicReference<Pair<String, String>?>(null)
        val createdSessionId = AtomicReference<String?>(null)
        var iceMs: Long? = null
        var sessionCreatedMs: Long? = null
        var handshakeMs: Long? = null
        var handshakeSessionId: String? = null
        var tIceStart = 0L

        val webrtc = SkydiveWebRtcSession(
            appContext,
            object : SkydiveWebRtcSession.Listener {
                override fun onConnectionState(state: String) {
                    when (state.uppercase()) {
                        "CONNECTED" -> {
                            if (iceMs == null && tIceStart > 0L) {
                                iceMs = SystemClock.elapsedRealtime() - tIceStart
                            }
                            iceLatch.countDown()
                        }
                        "FAILED", "CLOSED" -> {
                            errorRef.compareAndSet(null, "ice_failed" to "WebRTC ICE state=$state")
                            iceLatch.countDown()
                            createdLatch.countDown()
                        }
                    }
                }

                override fun onDataChannelOpen() = Unit

                override fun onDataChannelMessage(text: String) {
                    when (val ev = SkydiveEvents.parseServerEvent(text)) {
                        is SkydiveServerEvent.SessionCreated -> {
                            ev.sessionId?.let { createdSessionId.compareAndSet(null, it) }
                            if (sessionCreatedMs == null && tIceStart > 0L) {
                                sessionCreatedMs = SystemClock.elapsedRealtime() - tIceStart
                            }
                            createdLatch.countDown()
                        }
                        is SkydiveServerEvent.Error -> {
                            errorRef.compareAndSet(
                                null,
                                (ev.code ?: "server_error") to (ev.message ?: "Skydive server error"),
                            )
                            createdLatch.countDown()
                        }
                        else -> Unit
                    }
                }

                override fun onDataChannelClosed() {
                    errorRef.compareAndSet(null, "datachannel_closed" to "skydive_v1 DataChannel closed")
                    createdLatch.countDown()
                }

                override fun onKeyFrameRequested() = Unit

                override fun onError(code: String, message: String) {
                    errorRef.compareAndSet(null, code to message)
                    iceLatch.countDown()
                    createdLatch.countDown()
                }
            },
        )

        return try {
            val offerSdp = webrtc.createGatheredOfferSdp(ICE_GATHER_TIMEOUT_MS)
            val tHs = SystemClock.elapsedRealtime()
            val resp = SkydiveHandshakeClient.createSession(creds, offerSdp, config)
            handshakeMs = SystemClock.elapsedRealtime() - tHs
            handshakeSessionId = resp.sessionId

            tIceStart = SystemClock.elapsedRealtime()
            webrtc.applyAnswerSdp(resp.answerSdp)

            if (!iceLatch.await(12_000L, TimeUnit.MILLISECONDS)) {
                return probeFailure(
                    "ice_timeout",
                    "WebRTC ICE 连接超时（请检查网络/UDP 代理）",
                    sessionId = handshakeSessionId,
                    handshakeMs = handshakeMs,
                )
            }
            errorRef.get()?.let { (code, msg) ->
                return probeFailure(code, msg, sessionId = handshakeSessionId, handshakeMs = handshakeMs, iceMs = iceMs)
            }
            if (!createdLatch.await(10_000L, TimeUnit.MILLISECONDS)) {
                return probeFailure(
                    "session_created_timeout",
                    "DataChannel 已联通但等待 session.created 超时",
                    sessionId = handshakeSessionId,
                    handshakeMs = handshakeMs,
                    iceMs = iceMs,
                )
            }
            errorRef.get()?.let { (code, msg) ->
                return probeFailure(
                    code,
                    msg,
                    sessionId = createdSessionId.get() ?: handshakeSessionId,
                    handshakeMs = handshakeMs,
                    iceMs = iceMs,
                    sessionCreatedMs = sessionCreatedMs,
                )
            }
            val rttMs = runCatching { webrtc.collectRttMs(1_000L) }.getOrNull()
            linkedMapOf(
                "ok" to true,
                "sessionId" to (createdSessionId.get() ?: handshakeSessionId),
                "handshakeMs" to handshakeMs,
                "iceMs" to iceMs,
                "sessionCreatedMs" to sessionCreatedMs,
                "rttMs" to rttMs,
                "errorCode" to null,
                "errorMessage" to null,
            )
        } catch (e: SkydiveHandshakeException) {
            probeFailure(e.code, sanitizeErrorMessage(e.message ?: e.code), handshakeSessionId, handshakeMs, iceMs, sessionCreatedMs)
        } catch (e: Throwable) {
            probeFailure(
                "probe_failed",
                sanitizeErrorMessage(e.message ?: e.javaClass.simpleName),
                handshakeSessionId,
                handshakeMs,
                iceMs,
                sessionCreatedMs,
            )
        } finally {
            runCatching { webrtc.close() }
        }
    }

    private fun probeFailure(
        code: String,
        message: String,
        sessionId: String? = null,
        handshakeMs: Long? = null,
        iceMs: Long? = null,
        sessionCreatedMs: Long? = null,
    ): Map<String, Any?> = linkedMapOf(
        "ok" to false,
        "sessionId" to sessionId,
        "handshakeMs" to handshakeMs,
        "iceMs" to iceMs,
        "sessionCreatedMs" to sessionCreatedMs,
        "rttMs" to null,
        "errorCode" to code,
        "errorMessage" to message,
    )

    // ---- POC 2: startSession & runOnceTask ---------------------------------

    fun startSession(params: StartParams): Map<String, Any?> = startSessionInternal(params).first

    private fun startSessionInternal(params: StartParams): Pair<Map<String, Any?>, ActiveSession?> {
        val micGranted = runCatching { micPermissionChecker() }.getOrDefault(false)
        validateStartParams(params, micPermissionGranted = micGranted)?.let { (code, msg) ->
            return startFailure(code, msg) to null
        }
        val mode = params.captureMode
        if (isDeviceLockedOrScreenOff()) {
            return startFailure(SkydiveSafetyGuard.RULE_LOCKED, "设备当前锁屏或熄屏，请亮屏解锁后再启动") to null
        }

        val (physW, physH) = physicalDisplaySize()
        val streamSize = computeStreamSize(physW, physH, DEFAULT_MAX_LONG_EDGE)
        val geometrySnapshot = if (mode == MODE_BACKGROUND_VIRTUAL) {
            GeometrySnapshot.passthrough(streamSize.width, streamSize.height)
        } else {
            // Video frames are encoded at (streamW x streamH) while main-screen inputs use physical pixels.
            GeometrySnapshot(
                wireW = streamSize.width,
                wireH = streamSize.height,
                videoW = physW,
                videoH = physH,
            )
        }
        val geometry = GeometryTracker(geometrySnapshot)
        val planner = SkydiveActionPlanner(geometry)
        val safetyGuard = SkydiveSafetyGuard(
            policiesProvider = { PhoneControl.peek()?.policies() ?: PhonePolicies() },
            installedPackage = BuildConfig.APPLICATION_ID,
        )

        val session = ActiveSession(
            params = params,
            physW = physW,
            physH = physH,
            streamW = streamSize.width,
            streamH = streamSize.height,
            geometry = geometry,
            planner = planner,
            safetyGuard = safetyGuard,
            startedAtMs = SystemClock.elapsedRealtime(),
        )

        synchronized(sessionLock) {
            if (active != null) {
                return startFailure("already_active", "已有正在运行的 Skydive 会话，请先停止") to null
            }
            active = session
        }

        try {
            emitPhase(session, PHASE_STARTING)
            registerScreenOffReceiver(session)

            // Validate explicit initialPackage before allocating displays.
            val initPkg = params.initialPackage?.trim()?.takeIf { it.isNotEmpty() }
            if (initPkg != null) {
                val initVerdict = checkLaunchQuerySafety(safetyGuard, initPkg, params.allowSettings)
                if (initVerdict is SkydiveSafetyGuard.Verdict.Block) {
                    throw SessionStartException("safety_blocked", initVerdict.reason)
                }
            }

            // Prepare capture + input backend.
            when (mode) {
                MODE_BACKGROUND_VIRTUAL -> setupBackgroundVirtual(session, initPkg)
                MODE_MAIN_PRIVILEGED -> setupMainPrivileged(session, initPkg)
                MODE_MAIN_A11Y -> setupMainA11y(session, initPkg)
            }

            // Establish WebRTC + /realtime/sd handshake.
            emitPhase(session, PHASE_CONNECTING)
            if (params.drawingEnabled) {
                annotationOverlay.attach(session.streamW, session.streamH)
            }
            if (params.overlayEnabled && !params.once) {
                hudOverlay.show(
                    initialPhase = PHASE_CONNECTING,
                    voice = params.voiceEnabled,
                    initialMicMuted = session.micMuted,
                )
            }
            val handshake = connectWebRtcTransport(session)
            emitVoiceState(session)

            startTelemetryAndWatchdog(session)

            return linkedMapOf<String, Any?>(
                "ok" to true,
                "sessionId" to handshake.sessionId,
                "captureMode" to mode,
                "streamWidth" to session.streamW,
                "streamHeight" to session.streamH,
                "voiceEnabled" to params.voiceEnabled,
                "micMuted" to session.micMuted,
                "speakerMuted" to session.speakerMuted,
                "errorCode" to null,
                "errorMessage" to null,
            ) to session
        } catch (e: SessionStartException) {
            teardownSession(session, completed = false, stopReason = e.code, errorCode = e.code, errorMessage = e.message)
            return startFailure(e.code, e.message ?: e.code) to null
        } catch (e: SkydiveHandshakeException) {
            val msg = sanitizeErrorMessage(e.message ?: e.code)
            teardownSession(session, completed = false, stopReason = e.code, errorCode = e.code, errorMessage = msg)
            return startFailure(e.code, msg) to null
        } catch (e: Throwable) {
            val msg = sanitizeErrorMessage(e.message ?: e.javaClass.simpleName)
            teardownSession(session, completed = false, stopReason = "start_failed", errorCode = "start_failed", errorMessage = msg)
            return startFailure("start_failed", msg) to null
        }
    }

    /**
     * Single-shot task execution for `PhoneOperatorBridge` experimental channel:
     * starts a `once=true` Skydive session and blocks until `computer.stop`, timeout,
     * safety block, error, or cancellation via [stopSession].
     */
    fun runOnceTask(params: StartParams): Map<String, Any?> {
        val boundedSec = if (params.maxDurationSec > 0) params.maxDurationSec else DEFAULT_ONCE_MAX_DURATION_SEC
        val onceParams = params.copy(once = true, maxDurationSec = boundedSec)
        val (started, session) = startSessionInternal(onceParams)
        if (started["ok"] != true || session == null) {
            val errCode = started["errorCode"] as? String ?: "start_failed"
            val errMsg = started["errorMessage"] as? String ?: "启动 Skydive 失败"
            return linkedMapOf(
                "completed" to false,
                "stopReason" to errCode,
                "actionsExecuted" to 0,
                "summary" to errMsg,
                "topPackage" to null,
                "errorCode" to errCode,
                "errorMessage" to errMsg,
            )
        }
        val waitSec = (onceParams.maxDurationSec.coerceAtLeast(15) + 20).toLong()
        val finished = try {
            session.completionLatch.await(waitSec, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            teardownSession(session, completed = false, stopReason = "cancelled", errorCode = "cancelled", errorMessage = "任务已取消")
            true
        }
        if (!finished) {
            teardownSession(session, completed = false, stopReason = "timeout", errorCode = "timeout", errorMessage = "达到单次任务最大时长")
        }
        val summary = session.completionRef.get() ?: CompletionSummary(
            completed = false,
            stopReason = "stopped",
            actionsExecuted = session.actionsExecuted.get(),
            summary = session.lastActionSummary ?: "会话已结束",
            topPackage = session.topPackage,
            errorCode = null,
            errorMessage = null,
        )
        return linkedMapOf(
            "completed" to summary.completed,
            "stopReason" to summary.stopReason,
            "actionsExecuted" to summary.actionsExecuted,
            "summary" to summary.summary,
            "topPackage" to summary.topPackage,
            "errorCode" to summary.errorCode,
            "errorMessage" to summary.errorMessage,
        )
    }

    fun sendInstruction(text: String): Map<String, Any?> {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) {
            return mapOf("ok" to false, "errorCode" to "empty_text", "errorMessage" to "指令不能为空")
        }
        val session = active
        if (session == null || session.stopping.get()) {
            return mapOf("ok" to false, "errorCode" to "not_active", "errorMessage" to "当前没有运行中的 Skydive 会话")
        }
        val webrtc = session.webrtcRef.get()
            ?: return mapOf("ok" to false, "errorCode" to "not_connected", "errorMessage" to "WebRTC 尚未连接")

        // If previously paused by safety, allow resume only when the environment is safe again.
        if (session.safetyPaused) {
            val (locked, topPkg) = sampleEnvironment(session)
            val verdict = session.safetyGuard.checkEnvironment(locked, topPkg, session.params.allowSettings)
            if (verdict is SkydiveSafetyGuard.Verdict.Block) {
                return mapOf("ok" to false, "errorCode" to verdict.rule, "errorMessage" to verdict.reason)
            }
            session.safetyPaused = false
            session.safetyRule = null
            session.safetyReason = null
            session.safetyGuard.resetFrameMonitor()
            emitPhase(session, PHASE_STREAMING)
        }

        val payload = SkydiveEvents.buildInputTextAppend(trimmed)
        val sent = webrtc.sendDataChannelText(payload)
        if (!sent) {
            return mapOf("ok" to false, "errorCode" to "datachannel_unavailable", "errorMessage" to "DataChannel 尚未就绪")
        }
        requestKeyFrame(session)
        webrtc.forceRefreshLatestFrame()
        return mapOf("ok" to true, "errorCode" to null, "errorMessage" to null)
    }

    fun handoffToMain(): Map<String, Any?> {
        val session = active
        if (session == null || session.stopping.get()) {
            return mapOf("ok" to false, "moved" to false, "packageName" to null, "errorCode" to "not_active", "errorMessage" to "当前没有运行中的会话")
        }
        if (session.params.captureMode != MODE_BACKGROUND_VIRTUAL) {
            return mapOf("ok" to false, "moved" to false, "packageName" to session.topPackage, "errorCode" to "not_virtual", "errorMessage" to "当前已在主屏运行，无需移交")
        }
        val borrow = session.borrowRef.get()
            ?: return mapOf("ok" to false, "moved" to false, "packageName" to null, "errorCode" to "channel_unavailable", "errorMessage" to "特权通道不可用")
        val reply = runCatching {
            borrow.channel.execute(Bundle().apply { putString(Proto.OP, Proto.OP_SKYDIVE_HANDOFF) })
        }.getOrNull()
        val ok = reply?.getBoolean(Proto.OK) == true
        val moved = ok && reply.getBoolean(Proto.SKYDIVE_HANDOFF_MOVED, false)
        val pkg = reply?.getString(Proto.SKYDIVE_TOP_PKG) ?: session.topPackage
        if (moved) {
            asyncExecutor.execute {
                teardownSession(session, completed = false, stopReason = "handoff_to_main", errorCode = null, errorMessage = null)
            }
        }
        return linkedMapOf(
            "ok" to ok,
            "moved" to moved,
            "packageName" to pkg,
            "errorCode" to if (ok) null else (reply?.getString(Proto.ERROR) ?: "handoff_failed"),
            "errorMessage" to if (ok) null else "移交到主屏失败",
        )
    }

    fun setMicMuted(muted: Boolean): Map<String, Any?> {
        val session = active
        if (session == null || session.stopping.get()) {
            return mapOf("ok" to false, "errorCode" to "not_active", "errorMessage" to "当前没有运行中的 Skydive 会话")
        }
        if (!session.params.voiceEnabled) {
            return mapOf("ok" to false, "errorCode" to "voice_not_enabled", "errorMessage" to "当前会话未开启原生实时语音")
        }
        val webrtc = session.webrtcRef.get()
            ?: return mapOf("ok" to false, "errorCode" to "not_connected", "errorMessage" to "WebRTC 尚未连接")
        val ok = webrtc.setMicMuted(muted)
        if (ok) {
            session.micMuted = muted
            emitVoiceState(session)
        }
        return linkedMapOf(
            "ok" to ok,
            "voiceEnabled" to true,
            "micMuted" to session.micMuted,
            "speakerMuted" to session.speakerMuted,
            "errorCode" to if (ok) null else "voice_control_failed",
            "errorMessage" to if (ok) null else "切换麦克风静音失败",
        )
    }

    fun setSpeakerMuted(muted: Boolean): Map<String, Any?> {
        val session = active
        if (session == null || session.stopping.get()) {
            return mapOf("ok" to false, "errorCode" to "not_active", "errorMessage" to "当前没有运行中的 Skydive 会话")
        }
        if (!session.params.voiceEnabled) {
            return mapOf("ok" to false, "errorCode" to "voice_not_enabled", "errorMessage" to "当前会话未开启原生实时语音")
        }
        val webrtc = session.webrtcRef.get()
            ?: return mapOf("ok" to false, "errorCode" to "not_connected", "errorMessage" to "WebRTC 尚未连接")
        val ok = webrtc.setSpeakerMuted(muted)
        if (ok) {
            session.speakerMuted = muted
            emitVoiceState(session)
        }
        return linkedMapOf(
            "ok" to ok,
            "voiceEnabled" to true,
            "micMuted" to session.micMuted,
            "speakerMuted" to session.speakerMuted,
            "errorCode" to if (ok) null else "voice_control_failed",
            "errorMessage" to if (ok) null else "切换扬声器静音失败",
        )
    }

    fun resolveConfirm(commandId: String?, approved: Boolean): Map<String, Any?> {
        val session = active
        if (session == null || session.stopping.get()) {
            return mapOf("ok" to false, "errorCode" to "not_active", "errorMessage" to "当前没有运行中的 Skydive 会话")
        }
        val pending = session.pendingConfirmRef.get()
            ?: return mapOf("ok" to false, "errorCode" to "no_pending_confirm", "errorMessage" to "当前没有待确认的请求")
        if (!commandId.isNullOrBlank() && pending.commandId != commandId) {
            return mapOf("ok" to false, "errorCode" to "confirm_mismatch", "errorMessage" to "确认请求已过期")
        }
        val resolved = pending.resolve(approved)
        return linkedMapOf(
            "ok" to resolved,
            "commandId" to pending.commandId,
            "approved" to approved,
            "errorCode" to if (resolved) null else "already_resolved",
            "errorMessage" to if (resolved) null else "该确认请求已处理",
        )
    }

    fun sendAudioClear(): Map<String, Any?> {
        val session = active
        if (session == null || session.stopping.get()) {
            return mapOf("ok" to false, "errorCode" to "not_active", "errorMessage" to "当前没有运行中的 Skydive 会话")
        }
        val webrtc = session.webrtcRef.get()
            ?: return mapOf("ok" to false, "errorCode" to "not_connected", "errorMessage" to "WebRTC 尚未连接")
        webrtc.clearAudioPlayout()
        val sent = webrtc.sendDataChannelText(SkydiveEvents.buildAudioClear())
        return linkedMapOf(
            "ok" to sent,
            "errorCode" to if (sent) null else "datachannel_unavailable",
            "errorMessage" to if (sent) null else "DataChannel 尚未就绪",
        )
    }

    fun clearAnnotations(): Map<String, Any?> {
        val session = active
        if (session == null || session.stopping.get()) {
            return mapOf("ok" to false, "count" to 0, "errorCode" to "not_active", "errorMessage" to "当前没有运行中的 Skydive 会话")
        }
        onClearAnnotationsHook(session)
        session.webrtcRef.get()?.sendDataChannelText(SkydiveEvents.buildAnnotationsClear())
        return mapOf("ok" to true, "count" to 0, "errorCode" to null, "errorMessage" to null)
    }

    fun stopSession(reason: String = "user_stopped"): Map<String, Any?> {
        val session = synchronized(sessionLock) { active }
        if (session != null) {
            teardownSession(session, completed = false, stopReason = reason, errorCode = null, errorMessage = null)
        }
        return mapOf("ok" to true)
    }

    fun shutdown() {
        stopSession("plugin_detached")
        annotationOverlay.detach()
        hudOverlay.detach()
        a11yExecutor.close()
        runCatching { scheduler.shutdownNow() }
        runCatching { commandExecutor.shutdownNow() }
        runCatching { asyncExecutor.shutdownNow() }
    }

    // ---- Capture & backend setup -------------------------------------------

    private fun setupBackgroundVirtual(session: ActiveSession, initialPkg: String?) {
        val bg = BackgroundControl.get(appContext)
        val borrow = bg.borrowForSkydive(allowSharedChannel = true)
            ?: throw SessionStartException("privileged_unavailable", "特权后台通道未就绪（请先在「不打扰模式」连接 Shizuku/ADB/Root）")
        session.borrowRef.set(borrow)

        val baseDpi = appContext.resources.configuration.densityDpi.coerceAtLeast(160)
        val scaledDpi = (baseDpi * minOf(session.streamW, session.streamH) /
            minOf(session.physW, session.physH).coerceAtLeast(1)).coerceIn(213, 480)
        val req = Bundle().apply {
            putString(Proto.OP, Proto.OP_SKYDIVE_START)
            putString(Proto.SKYDIVE_MODE, SkydiveStreamSession.MODE_BACKGROUND_VIRTUAL)
            putInt(Proto.SKYDIVE_WIDTH, session.streamW)
            putInt(Proto.SKYDIVE_HEIGHT, session.streamH)
            putInt(Proto.SKYDIVE_DPI, scaledDpi)
            putInt(Proto.SKYDIVE_FPS, DEFAULT_FPS)
            putInt(Proto.SKYDIVE_BITRATE, DEFAULT_BITRATE)
            if (!initialPkg.isNullOrEmpty()) putString(Proto.SKYDIVE_INITIAL_PKG, initialPkg)
            putStringArrayList(
                Proto.SKYDIVE_DENY_PACKAGES,
                ArrayList(session.safetyGuard.blockedLaunchPackages(session.params.allowSettings)),
            )
        }
        val reply = borrow.channel.execute(req)
        if (!reply.getBoolean(Proto.OK)) {
            val err = reply.getString(Proto.ERROR) ?: "skydive_start_failed"
            val detail = reply.getString(Proto.ERROR_DETAIL)
            throw SessionStartException(err, detail ?: "特权虚拟屏启动失败（$err）")
        }
        session.topPackage = reply.getString(Proto.SKYDIVE_TOP_PKG)
        val socketName = reply.getString(Proto.SKYDIVE_SOCKET_NAME)
        val tcpPort = reply.getInt(Proto.SKYDIVE_TCP_PORT, -1)
        val token = reply.getString(Proto.SKYDIVE_TOKEN).orEmpty()
        if (token.isEmpty() || (socketName.isNullOrEmpty() && tcpPort <= 0)) {
            throw SessionStartException("stream_endpoint_missing", "特权进程未返回有效的视频流端点")
        }
        startPrivilegedStreamReader(session, socketName, tcpPort, token)
    }

    private fun setupMainPrivileged(session: ActiveSession, initialPkg: String?) {
        val bg = BackgroundControl.get(appContext)
        val borrow = bg.borrowForSkydive(allowSharedChannel = true)
            ?: throw SessionStartException("privileged_unavailable", "特权通道未就绪（请先在「不打扰模式」连接 Shizuku/ADB/Root）")
        session.borrowRef.set(borrow)

        val reply = borrow.channel.execute(Bundle().apply {
            putString(Proto.OP, Proto.OP_SKYDIVE_START)
            putString(Proto.SKYDIVE_MODE, SkydiveStreamSession.MODE_MAIN_PRIVILEGED)
        })
        if (!reply.getBoolean(Proto.OK)) {
            val err = reply.getString(Proto.ERROR) ?: "skydive_start_failed"
            throw SessionStartException(err, "特权主屏注入初始化失败（$err）")
        }
        session.topPackage = reply.getString(Proto.SKYDIVE_TOP_PKG)
        startMainProjection(session)

        if (!initialPkg.isNullOrEmpty()) {
            runCatching {
                borrow.channel.execute(Bundle().apply {
                    putString(Proto.OP, Proto.OP_SKYDIVE_LAUNCH)
                    putString(Proto.SKYDIVE_APP_QUERY, initialPkg)
                    putStringArray(Proto.SKYDIVE_APP_CANDIDATES, SkydiveAppAliases.resolve(initialPkg).toTypedArray())
                    putStringArrayList(
                        Proto.SKYDIVE_DENY_PACKAGES,
                        ArrayList(session.safetyGuard.blockedLaunchPackages(session.params.allowSettings)),
                    )
                })
            }.getOrNull()?.getString(Proto.SKYDIVE_TOP_PKG)?.let { session.topPackage = it }
        }
    }

    private fun setupMainA11y(session: ActiveSession, initialPkg: String?) {
        if (!a11yExecutor.isConnected()) {
            throw SessionStartException("a11y_disconnected", "无障碍服务未连接，请先在系统设置开启「DSH 手机操控」")
        }
        session.topPackage = a11yExecutor.foregroundPackage(session.physW, session.physH)
        startMainProjection(session)

        if (!initialPkg.isNullOrEmpty()) {
            val res = a11yExecutor.execute(
                ResolvedAction.LaunchApp(initialPkg),
                session.physW,
                session.physH,
                session.safetyGuard,
                session.params.allowSettings,
            )
            if (res.ok && !res.detail.isNullOrBlank()) {
                session.topPackage = res.detail
            }
        }
    }

    private fun startMainProjection(session: ActiveSession) {
        session.usesProjection = true
        val startRes = SkydiveProjectionService.startCapture(
            appContext = appContext,
            hostActivity = activityProvider(),
            width = session.streamW,
            height = session.streamH,
            fps = DEFAULT_FPS,
            bitrate = DEFAULT_BITRATE,
            sink = { bytes, isKey, isConfig, ptsUs, w, h ->
                onIncomingVideoFrame(session, bytes, isKey, isConfig, ptsUs, w, h)
            },
            onStopped = { reason ->
                if (!session.stopping.get()) {
                    asyncExecutor.execute {
                        teardownSession(
                            session,
                            completed = false,
                            stopReason = reason,
                            errorCode = if (reason == "screen_off") SkydiveSafetyGuard.RULE_SCREEN_OFF else reason,
                            errorMessage = if (reason == "screen_off") "屏幕已关闭，已停止录屏" else "主屏录屏已停止",
                        )
                    }
                }
            },
            withMicrophone = session.params.voiceEnabled,
        )
        if (!startRes.ok) {
            val code = startRes.errorCode ?: "projection_denied"
            val msg = if (code == "projection_denied" || code == "projection_cancelled") {
                "未授予屏幕录制权限，已取消启动"
            } else {
                "主屏采集启动失败（$code）"
            }
            throw SessionStartException(code, msg)
        }
    }

    /**
     * Connects to the privileged dual-stack H.264 stream server: prefers abstract [LocalSocket]
     * and seamlessly falls back to `127.0.0.1:tcpPort` if Android 14+/16 SELinux raises EACCES.
     */
    private fun startPrivilegedStreamReader(
        session: ActiveSession,
        socketName: String?,
        tcpPort: Int,
        token: String,
    ) {
        val (sock, input) = openStreamSocket(socketName, tcpPort, token)
        session.socketRef.set(sock)
        val thread = Thread({
            val buffered = BufferedInputStream(input, 65536)
            val header = ByteArray(16)
            try {
                while (!session.stopping.get()) {
                    readFully(buffered, header, 16)
                    if (header[0] != SkydiveStreamSession.FRAME_MAGIC_0 ||
                        header[1] != SkydiveStreamSession.FRAME_MAGIC_1
                    ) {
                        throw IOException("invalid frame magic")
                    }
                    val flags = ((header[2].toInt() and 0xFF) shl 8) or (header[3].toInt() and 0xFF)
                    val ptsUs = ((header[4].toLong() and 0xFF) shl 56) or
                        ((header[5].toLong() and 0xFF) shl 48) or
                        ((header[6].toLong() and 0xFF) shl 40) or
                        ((header[7].toLong() and 0xFF) shl 32) or
                        ((header[8].toLong() and 0xFF) shl 24) or
                        ((header[9].toLong() and 0xFF) shl 16) or
                        ((header[10].toLong() and 0xFF) shl 8) or
                        (header[11].toLong() and 0xFF)
                    val len = ((header[12].toInt() and 0xFF) shl 24) or
                        ((header[13].toInt() and 0xFF) shl 16) or
                        ((header[14].toInt() and 0xFF) shl 8) or
                        (header[15].toInt() and 0xFF)
                    if (len <= 0 || len > MAX_VIDEO_FRAME_BYTES) {
                        throw IOException("invalid frame length: $len")
                    }
                    val payload = ByteArray(len)
                    readFully(buffered, payload, len)
                    val isKey = (flags and SkydiveStreamSession.FRAME_FLAG_KEYFRAME) != 0
                    val isConfig = (flags and SkydiveStreamSession.FRAME_FLAG_CONFIG) != 0
                    onIncomingVideoFrame(session, payload, isKey, isConfig, ptsUs, session.streamW, session.streamH)
                }
            } catch (_: Throwable) {
                if (!session.stopping.get()) {
                    asyncExecutor.execute {
                        teardownSession(
                            session,
                            completed = false,
                            stopReason = "stream_closed",
                            errorCode = "stream_closed",
                            errorMessage = "特权视频流已断开",
                        )
                    }
                }
            } finally {
                runCatching { sock.close() }
            }
        }, "dsh-skydive-rx").apply {
            isDaemon = true
            start()
        }
        session.readerThread = thread
    }

    private fun openStreamSocket(socketName: String?, tcpPort: Int, token: String): Pair<Closeable, InputStream> {
        val tokenBytes = (token + "\n").toByteArray(Charsets.UTF_8)
        var lastError: Throwable? = null

        if (!socketName.isNullOrEmpty()) {
            try {
                val local = LocalSocket()
                local.connect(LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT))
                local.outputStream.write(tokenBytes)
                local.outputStream.flush()
                return local to local.inputStream
            } catch (e: IOException) {
                lastError = e
            } catch (e: SecurityException) {
                lastError = e
            }
        }

        if (tcpPort > 0) {
            try {
                val tcp = Socket()
                tcp.tcpNoDelay = true
                tcp.connect(InetSocketAddress("127.0.0.1", tcpPort), 3_000)
                tcp.getOutputStream().write(tokenBytes)
                tcp.getOutputStream().flush()
                return tcp to tcp.getInputStream()
            } catch (e: IOException) {
                lastError = e
            }
        }
        throw SessionStartException(
            "stream_connect_failed",
            "无法连接特权视频流（${lastError?.javaClass?.simpleName ?: "unknown"}）",
        )
    }

    private fun onIncomingVideoFrame(
        session: ActiveSession,
        bytes: ByteArray,
        isKeyFrame: Boolean,
        isConfig: Boolean,
        ptsUs: Long,
        width: Int,
        height: Int,
    ) {
        if (session.stopping.get()) return
        if (isConfig) session.cachedConfigFrame = bytes
        if (isKeyFrame && !isConfig) {
            session.cachedIdrFrame = bytes
            session.cachedIdrPtsUs = ptsUs
            // Check black-frame / FLAG_SECURE suspect only after streaming is active.
            if (session.phase == PHASE_STREAMING && !session.safetyPaused) {
                val verdict = session.safetyGuard.recordIdrFrame(bytes.size, session.topPackage)
                if (verdict is SkydiveSafetyGuard.Verdict.Block) {
                    handleSafetyBlock(session, verdict)
                }
            }
        }
        session.webrtcRef.get()?.submitH264Frame(bytes, isKeyFrame, width, height, ptsUs)
    }

    // ---- WebRTC & DataChannel event loop -----------------------------------

    private fun connectWebRtcTransport(session: ActiveSession): SkydiveHandshakeResponse {
        val params = session.params
        val resolvedModel = SkydiveHandshakeClient.resolveModel(params.speed, params.model)
        val config = SkydiveSessionConfig(
            platform = "macos",
            reasoningEffort = normalizeReasoning(params.reasoning),
            model = resolvedModel,
            enableDrawing = params.drawingEnabled,
            enablePreviews = true,
            enableExtensions = !params.once,
        )
        val creds = SkydiveCredentials(params.accessToken, params.accountId)
        val webrtc = createWebRtcSession(session)
        try {
            val offerSdp = webrtc.createGatheredOfferSdp(
                iceGatherTimeoutMs = ICE_GATHER_TIMEOUT_MS,
                voiceEnabled = params.voiceEnabled,
                voicePlayback = !session.speakerMuted,
            )
            if (params.voiceEnabled && session.micMuted) {
                webrtc.setMicMuted(true)
            }
            if (session.stopping.get()) {
                throw IllegalStateException("session_stopped")
            }
            val handshake = SkydiveHandshakeClient.createSession(creds, offerSdp, config)
            if (session.stopping.get()) {
                throw IllegalStateException("session_stopped")
            }
            session.sessionId = handshake.sessionId

            // Flush any cached SPS/PPS + IDR captured during setup right before remote answer.
            session.cachedConfigFrame?.let { cfg ->
                webrtc.submitH264Frame(cfg, isKeyFrame = false, width = session.streamW, height = session.streamH, ptsUs = 0L)
            }
            session.cachedIdrFrame?.let { idr ->
                webrtc.submitH264Frame(idr, isKeyFrame = true, width = session.streamW, height = session.streamH, ptsUs = session.cachedIdrPtsUs)
            }

            val prev = session.webrtcRef.getAndSet(webrtc)
            if (prev != null && prev !== webrtc) {
                runCatching { prev.close() }
            }
            if (session.stopping.get()) {
                if (session.webrtcRef.compareAndSet(webrtc, null)) {
                    runCatching { webrtc.close() }
                }
                throw IllegalStateException("session_stopped")
            }
            webrtc.applyAnswerSdp(handshake.answerSdp)
            requestKeyFrame(session)
            return handshake
        } catch (t: Throwable) {
            if (session.webrtcRef.compareAndSet(webrtc, null)) {
                runCatching { webrtc.close() }
            } else {
                runCatching { webrtc.close() }
            }
            throw t
        }
    }

    private fun createWebRtcSession(session: ActiveSession): SkydiveWebRtcSession {
        val selfRef = AtomicReference<SkydiveWebRtcSession?>(null)
        val created = SkydiveWebRtcSession(
            appContext,
            object : SkydiveWebRtcSession.Listener {
                private fun isCurrent(): Boolean {
                    val self = selfRef.get()
                    return !session.stopping.get() && self != null && session.webrtcRef.get() === self
                }

                override fun onConnectionState(state: String) {
                    if (!isCurrent()) return
                    when (state.uppercase()) {
                        "CONNECTED" -> {
                            cancelDisconnectGrace(session)
                            synchronized(session.reconnectLock) {
                                session.reconnectBackoff.onConnected(SystemClock.elapsedRealtime())
                            }
                            if (session.phase == PHASE_RECONNECTING && !session.safetyPaused) {
                                emitPhase(session, PHASE_STREAMING)
                            }
                            requestKeyFrame(session)
                            selfRef.get()?.forceRefreshLatestFrame()
                        }
                        "DISCONNECTED" -> {
                            scheduleDisconnectGrace(session, selfRef.get()!!)
                        }
                        "FAILED", "CLOSED" -> {
                            cancelDisconnectGrace(session)
                            val code = "webrtc_${state.lowercase()}"
                            handleTransportDisconnect(session, code, "WebRTC 连接状态：$state")
                        }
                    }
                }

                override fun onDataChannelOpen() = Unit

                override fun onDataChannelMessage(text: String) {
                    if (!isCurrent()) return
                    val event = SkydiveEvents.parseServerEvent(text)
                    handleServerEvent(session, event)
                }

                override fun onDataChannelClosed() {
                    if (!isCurrent()) return
                    cancelDisconnectGrace(session)
                    handleTransportDisconnect(session, "datachannel_closed", "DataChannel 已断开")
                }

                override fun onKeyFrameRequested() {
                    if (isCurrent()) {
                        asyncExecutor.execute { requestKeyFrame(session) }
                    }
                }

                override fun onError(code: String, message: String) {
                    if (!isCurrent()) return
                    emitError(code, sanitizeErrorMessage(message), fatal = false)
                }
            },
        )
        selfRef.set(created)
        return created
    }

    private fun scheduleDisconnectGrace(session: ActiveSession, webrtc: SkydiveWebRtcSession) {
        val gen = session.disconnectGraceGen.incrementAndGet()
        synchronized(session.disconnectGraceLock) {
            session.disconnectGraceFuture?.cancel(false)
            if (session.stopping.get()) return
            if (!session.safetyPaused) {
                emitPhase(session, PHASE_RECONNECTING)
            }
            session.disconnectGraceFuture = scheduler.schedule({
                if (session.stopping.get()) return@schedule
                if (session.disconnectGraceGen.get() != gen) return@schedule
                if (session.webrtcRef.get() !== webrtc) return@schedule
                handleTransportDisconnect(
                    session,
                    "webrtc_disconnected_timeout",
                    "WebRTC 连接断开超过 ${DISCONNECT_GRACE_MS / 1000} 秒",
                )
            }, DISCONNECT_GRACE_MS, TimeUnit.MILLISECONDS)
        }
    }

    private fun cancelDisconnectGrace(session: ActiveSession) {
        session.disconnectGraceGen.incrementAndGet()
        synchronized(session.disconnectGraceLock) {
            session.disconnectGraceFuture?.cancel(false)
            session.disconnectGraceFuture = null
        }
    }

    private fun handleTransportDisconnect(session: ActiveSession, code: String, message: String?) {
        if (session.stopping.get()) return
        if (!isRecoverableDisconnect(code, session.params.once)) {
            asyncExecutor.execute {
                val completed = session.params.once && code == "server_closed" && session.actionsExecuted.get() > 0
                teardownSession(
                    session,
                    completed = completed,
                    stopReason = code,
                    errorCode = if (code == "server_closed" || code == "datachannel_closed") null else code,
                    errorMessage = if (code == "server_closed" || code == "datachannel_closed") null else message,
                )
            }
            return
        }
        if (!session.reconnecting.compareAndSet(false, true)) return
        asyncExecutor.execute {
            try {
                // Unblock any confirm waiting on the dropped session.
                cancelPendingConfirm(session)
                var currentReason = code
                while (!session.stopping.get()) {
                    val decision = synchronized(session.reconnectLock) {
                        session.reconnectBackoff.onDisconnect(SystemClock.elapsedRealtime())
                    }
                    if (!decision.shouldRetry) {
                        teardownSession(
                            session,
                            completed = false,
                            stopReason = currentReason,
                            errorCode = currentReason,
                            errorMessage = "自动重连失败（已达最大次数 ${session.reconnectBackoff.maxAttempts}）",
                        )
                        return@execute
                    }
                    if (!session.safetyPaused) {
                        emitPhase(session, PHASE_RECONNECTING)
                    }
                    emitReconnect(
                        attempt = decision.attempt,
                        maxAttempts = session.reconnectBackoff.maxAttempts,
                        reason = currentReason,
                        delayMs = decision.delayMs,
                    )
                    // Close only the dropped WebRTC transport; keep VirtualDisplay / MediaProjection / overlays alive.
                    session.webrtcRef.getAndSet(null)?.let { old -> runCatching { old.close() } }

                    if (!sleepInterruptibly(decision.delayMs) { session.stopping.get() }) {
                        return@execute
                    }
                    try {
                        connectWebRtcTransport(session)
                        return@execute
                    } catch (e: SkydiveHandshakeException) {
                        val errMsg = sanitizeErrorMessage(e.message ?: e.code)
                        if (!isRecoverableDisconnect(e.code, session.params.once)) {
                            emitError(e.code, errMsg, fatal = true)
                            teardownSession(
                                session,
                                completed = false,
                                stopReason = e.code,
                                errorCode = e.code,
                                errorMessage = errMsg,
                            )
                            return@execute
                        }
                        currentReason = e.code
                    } catch (_: Throwable) {
                        currentReason = "transport_error"
                    }
                }
            } finally {
                session.reconnecting.set(false)
            }
        }
    }

    private fun handleServerEvent(session: ActiveSession, event: SkydiveServerEvent) {
        when (event) {
            is SkydiveServerEvent.SessionCreated -> {
                event.sessionId?.let { session.sessionId = it }
                synchronized(session.reconnectLock) {
                    session.reconnectBackoff.onConnected(SystemClock.elapsedRealtime())
                }
                if (!session.safetyPaused) {
                    emitPhase(session, PHASE_STREAMING)
                }
                asyncExecutor.execute {
                    requestKeyFrame(session)
                    session.webrtcRef.get()?.forceRefreshLatestFrame()
                    sendInitialPromptIfPending(session)
                }
            }
            is SkydiveServerEvent.ComputerLabelUpdated -> {
                val title = event.title?.trim()
                if (!title.isNullOrEmpty()) {
                    emitLabel(text = title, streaming = false, source = "label_updated", labelId = event.labelId)
                }
            }
            SkydiveServerEvent.AudioClear -> {
                session.webrtcRef.get()?.clearAudioPlayout()
            }
            is SkydiveServerEvent.ComputerCommands -> {
                if (event.previewUpdates.isNotEmpty()) {
                    handlePreviewUpdates(session, event.previewUpdates)
                }
                // Unblock an active confirm immediately even while commandExecutor is waiting on its latch.
                if (event.updates.any { it.command is SkydiveCommand.CancelConfirmation }) {
                    cancelPendingConfirm(session)
                }
                if (event.updates.isNotEmpty()) {
                    commandExecutor.execute {
                        executeCommandBatch(session, event.updates)
                    }
                }
            }
            is SkydiveServerEvent.Error -> {
                val code = event.code ?: "server_error"
                val msg = sanitizeErrorMessage(event.message ?: code)
                if (code == "session_expired") {
                    emitError(code, msg, fatal = session.params.once)
                    handleTransportDisconnect(session, code, msg)
                    return
                }
                val fatal = code == "rate_limit_exceeded" || code == "unauthorized" || code == "forbidden"
                emitError(code, msg, fatal = fatal)
                if (fatal) {
                    asyncExecutor.execute {
                        teardownSession(session, completed = false, stopReason = code, errorCode = code, errorMessage = msg)
                    }
                }
            }
            is SkydiveServerEvent.SessionClosed -> {
                val reason = event.reason?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: "server_closed"
                handleTransportDisconnect(session, reason, event.message ?: "服务端已关闭会话")
            }
            is SkydiveServerEvent.SafetyFinished -> {
                if (event.outcome.equals("blocked", ignoreCase = true) && !event.explanation.isNullOrBlank()) {
                    emitLabel(text = event.explanation, streaming = false, source = "safety")
                }
            }
            SkydiveServerEvent.InputAccepted,
            SkydiveServerEvent.SafetyStarted,
            SkydiveServerEvent.TelemetryReport,
            is SkydiveServerEvent.Other -> Unit
        }
    }

    private fun handlePreviewUpdates(session: ActiveSession, previews: List<SkydivePreviewUpdate>) {
        for (p in previews) {
            if (p.op == "cancelled" || p.op == "cancel") {
                session.streamingPreviews.remove(p.commandId)
                val pending = session.pendingConfirmRef.get()
                if (pending != null && pending.commandId == p.commandId) {
                    pending.cancel()
                }
                onPreviewCancelledHook(session, p.commandId)
                continue
            }
            val typeNorm = p.commandType?.removePrefix("computer.")?.lowercase().orEmpty()
            val isTextPreview = typeNorm == "label" || p.field == "text" || p.preview != null || p.appendText != null
            if (!isTextPreview) continue

            val nextText = when (p.op) {
                "begin" -> p.preview ?: p.appendText ?: ""
                "delta" -> {
                    val prev = session.streamingPreviews[p.commandId].orEmpty()
                    if (p.appendText != null) prev + p.appendText else (p.preview ?: prev)
                }
                else -> continue
            }
            if (session.streamingPreviews.size > 64) {
                session.streamingPreviews.clear()
            }
            session.streamingPreviews[p.commandId] = nextText
            if (nextText.isNotBlank()) {
                emitLabel(text = nextText, streaming = true, source = "preview", labelId = p.commandId)
                onLabelPreviewHook(session, p.commandId, nextText)
            }
        }
    }

    private fun sendInitialPromptIfPending(session: ActiveSession) {
        val rawPrompt = session.params.prompt.trim()
        if (rawPrompt.isEmpty() || !session.initialPromptSent.compareAndSet(false, true)) return
        val webrtc = session.webrtcRef.get() ?: return
        var finalPrompt = rawPrompt
        if (session.params.uiContext && session.params.captureMode != MODE_BACKGROUND_VIRTUAL && a11yExecutor.isConnected()) {
            val hint = runCatching {
                a11yExecutor.extractUiContextHint(
                    physW = session.physW,
                    physH = session.physH,
                    wireW = session.streamW,
                    wireH = session.streamH,
                    safetyGuard = session.safetyGuard,
                    allowSettings = session.params.allowSettings,
                )
            }.getOrNull()
            if (!hint.isNullOrBlank()) {
                finalPrompt = "$rawPrompt\n\n$hint"
            }
        }
        webrtc.sendDataChannelText(SkydiveEvents.buildInputTextAppend(finalPrompt))
    }

    private fun executeCommandBatch(session: ActiveSession, updates: List<SkydiveCommandUpdate>) {
        if (session.stopping.get()) return
        // Protocol §4.2: drop preview ops ("begin"/"delta"/"cancelled"/"cancel") and unknown ops without ACK.
        val executable = updates.filter { it.op.isEmpty() || it.op == "ready" }
        if (executable.isEmpty()) return

        val results = ArrayList<SkydiveCommandResult>(executable.size)
        var sawStop = false
        var sawHangup = false

        // Refresh live environment once before the batch, and re-sample before any subsequent
        // action that follows a navigation/input/delay action within the same batch.
        val envSample = sampleEnvironment(session)
        var locked = envSample.first
        var topPkg = envSample.second
        var needsEnvResample = false

        for (update in executable) {
            if (session.stopping.get()) return
            val ts = SkydiveEvents.unixMillisDouble()
            val cmd = update.command
            val cmdType = SkydiveEvents.commandTypeName(cmd)
            val summary = SkydiveEvents.summarizeCommand(cmd)

            if (cmd is SkydiveCommand.Stop) {
                sawStop = true
                results += SkydiveCommandResult.succeeded(update.commandId, ts)
                emitAction(update.commandId, cmdType, summary, "succeeded", null, topPkg)
                continue
            }
            if (cmd is SkydiveCommand.Hangup) {
                sawHangup = true
                results += SkydiveCommandResult.succeeded(update.commandId, ts)
                emitAction(update.commandId, cmdType, summary, "succeeded", null, topPkg)
                continue
            }
            if (cmd is SkydiveCommand.CancelConfirmation) {
                cancelPendingConfirm(session)
                results += SkydiveCommandResult.succeeded(update.commandId, ts)
                continue
            }
            if (cmd is SkydiveCommand.Confirm) {
                val promptText = cmd.text?.trim().takeUnless { it.isNullOrEmpty() } ?: "模型请求确认后继续操作"
                val pending = PendingConfirm(update.commandId, promptText)
                session.pendingConfirmRef.getAndSet(pending)?.cancel()
                emitConfirmRequest(update.commandId, promptText)
                val completedInTime = try {
                    pending.latch.await(CONFIRM_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    pending.cancel()
                    false
                }
                session.pendingConfirmRef.compareAndSet(pending, null)
                if (session.stopping.get()) return

                val approved = pending.approvedRef.get()
                val failCode = when {
                    pending.cancelled.get() -> "confirmation_cancelled"
                    approved == true -> null
                    approved == false -> "denied"
                    !completedInTime -> "confirmation_timeout"
                    else -> "confirmation_cancelled"
                }
                emitConfirmResolved(update.commandId, approved == true, failCode)
                if (failCode == null) {
                    results += SkydiveCommandResult.succeeded(update.commandId, ts)
                    emitAction(update.commandId, cmdType, summary, "succeeded", null, topPkg)
                } else {
                    results += SkydiveCommandResult.failed(update.commandId, ts, failCode)
                    emitAction(update.commandId, cmdType, summary, "failed", failCode, topPkg)
                }
                continue
            }
            if (cmd is SkydiveCommand.TaskActivate || cmd is SkydiveCommand.TaskFinish || cmd is SkydiveCommand.TaskDismiss) {
                val title = when (cmd) {
                    is SkydiveCommand.TaskActivate -> cmd.title
                    is SkydiveCommand.TaskFinish -> cmd.title
                    is SkydiveCommand.TaskDismiss -> cmd.title
                    else -> null
                }?.trim()
                if (!title.isNullOrEmpty()) {
                    emitLabel(text = title, streaming = false, source = "task")
                }
                results += SkydiveCommandResult.succeeded(update.commandId, ts)
                continue
            }
            if (isDrawingCommand(cmd)) {
                session.streamingPreviews.remove(update.commandId)
                val drawErr = handleDrawingCommand(session, update.commandId, cmd)
                if (drawErr == null) {
                    results += SkydiveCommandResult.succeeded(update.commandId, ts)
                    emitAction(update.commandId, cmdType, summary, "succeeded", null, topPkg)
                } else {
                    results += SkydiveCommandResult.failed(update.commandId, ts, drawErr)
                    emitAction(update.commandId, cmdType, summary, "failed", drawErr, topPkg)
                }
                continue
            }
            if (cmd is SkydiveCommand.Wait || cmd is SkydiveCommand.Unknown) {
                results += SkydiveCommandResult.succeeded(update.commandId, ts)
                continue
            }

            if (session.safetyPaused) {
                results += SkydiveCommandResult.failed(update.commandId, ts, "safety_blocked")
                emitAction(update.commandId, cmdType, summary, "failed", "safety_blocked", topPkg)
                continue
            }

            val planned = session.planner.plan(cmd)
            var cmdError: String? = null

            for (act in planned) {
                if (session.stopping.get()) return
                if (act is ResolvedAction.Stop) {
                    sawStop = true
                    continue
                }
                if (act is ResolvedAction.NoOp) continue

                if (needsEnvResample) {
                    val fresh = sampleEnvironment(session)
                    locked = fresh.first
                    topPkg = fresh.second
                    session.topPackage = topPkg
                    needsEnvResample = false
                }

                // Pre-action safety check.
                val safetyVerdict = checkActionSafety(session, act, locked, topPkg)
                if (safetyVerdict is SkydiveSafetyGuard.Verdict.Block) {
                    if (safetyVerdict.pauseSession) {
                        handleSafetyBlock(session, safetyVerdict)
                    } else {
                        emitSafety(session, safetyVerdict, paused = false)
                    }
                    cmdError = "safety_blocked"
                    break
                }

                val execResult = dispatchResolvedAction(session, act)
                if (!execResult.ok) {
                    cmdError = execResult.errorCode ?: "io_error"
                    if (cmdError == "locked") {
                        locked = true
                        handleSafetyBlock(
                            session,
                            SkydiveSafetyGuard.Verdict.Block(
                                rule = SkydiveSafetyGuard.RULE_LOCKED,
                                reason = "设备已锁屏，操作被拒绝。",
                            ),
                        )
                    }
                    break
                }
                execResult.topPackage?.let {
                    topPkg = it
                    session.topPackage = it
                }
                if (shouldResampleEnvironmentAfter(act)) {
                    needsEnvResample = true
                }
            }

            if (cmdError == null) {
                session.actionsExecuted.incrementAndGet()
                session.lastActionSummary = summary
                results += SkydiveCommandResult.succeeded(update.commandId, ts)
                emitAction(update.commandId, cmdType, summary, "succeeded", null, topPkg)
            } else {
                results += SkydiveCommandResult.failed(update.commandId, ts, cmdError)
                emitAction(update.commandId, cmdType, summary, "failed", cmdError, topPkg)
            }
        }

        val webrtc = session.webrtcRef.get() ?: return
        val ackJson = SkydiveEvents.buildCommandResults(results)
        webrtc.sendDataChannelText(ackJson)
        webrtc.forceRefreshLatestFrame()

        if (sawHangup || (sawStop && session.params.once)) {
            // Protocol §5.2: drain DataChannel bufferedAmount == 0 + 50ms grace (max 500ms) before closing.
            val deadline = SystemClock.elapsedRealtime() + 500L
            while (SystemClock.elapsedRealtime() < deadline && webrtc.bufferedAmount() > 0L) {
                try {
                    Thread.sleep(10L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            try {
                Thread.sleep(50L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            teardownSession(
                session,
                completed = true,
                stopReason = if (sawHangup) "hangup" else "computer_stop",
                errorCode = null,
                errorMessage = null,
            )
        }
    }

    private fun isDrawingCommand(cmd: SkydiveCommand): Boolean = when (cmd) {
        is SkydiveCommand.DrawRect,
        is SkydiveCommand.DrawCircle,
        is SkydiveCommand.DrawArc,
        is SkydiveCommand.DrawLine,
        is SkydiveCommand.DrawPolyline,
        is SkydiveCommand.DrawPlatter,
        is SkydiveCommand.DrawLabel,
        is SkydiveCommand.DrawInk,
        SkydiveCommand.ClearAnnotations,
        -> true
        else -> false
    }

    private fun handleDrawingCommand(session: ActiveSession, commandId: String, cmd: SkydiveCommand): String? {
        // Basic structural validation so malformed payloads fail with stable wire code.
        when (cmd) {
            is SkydiveCommand.DrawPolyline -> if (cmd.points.isEmpty()) return "malformed_drawing"
            is SkydiveCommand.DrawLabel -> {
                if (cmd.text.isBlank()) return "malformed_drawing"
                emitLabel(text = cmd.text.trim(), streaming = false, source = "draw_label", labelId = commandId)
            }
            is SkydiveCommand.DrawPlatter -> {
                val txt = cmd.text?.trim()
                if (!txt.isNullOrEmpty()) {
                    emitLabel(text = txt, streaming = false, source = "draw_label", labelId = commandId)
                }
            }
            is SkydiveCommand.DrawInk -> {
                if (cmd.tool == "text1" && !cmd.text.isNullOrBlank()) {
                    emitLabel(text = cmd.text.trim(), streaming = false, source = "draw_label", labelId = commandId)
                }
            }
            else -> Unit
        }
        if (!session.params.drawingEnabled) {
            return null
        }
        return onDrawingCommandHook(session, commandId, cmd)
    }

    private fun onDrawingCommandHook(session: ActiveSession, commandId: String, cmd: SkydiveCommand): String? {
        return when (val res = annotationOverlay.applyCommand(commandId, cmd)) {
            is SkydiveAnnotationStore.ApplyResult.Ok -> {
                if (res.changed) {
                    hudOverlay.updateDrawingCount(res.count)
                    emitDrawingState(res.count)
                }
                null
            }
            is SkydiveAnnotationStore.ApplyResult.Error -> res.code
        }
    }

    private fun onLabelPreviewHook(session: ActiveSession, commandId: String, text: String) {
        if (session.params.drawingEnabled) {
            annotationOverlay.setPreviewLabel(commandId, text)
        }
        if (session.params.overlayEnabled && !session.params.once) {
            hudOverlay.updateSubtitle(text)
        }
    }

    private fun onPreviewCancelledHook(session: ActiveSession, commandId: String) {
        annotationOverlay.removePreviewLabel(commandId)
    }

    private fun onClearAnnotationsHook(session: ActiveSession) {
        annotationOverlay.clearAll()
        hudOverlay.updateDrawingCount(0)
        emitDrawingState(0)
    }

    private fun shouldResampleEnvironmentAfter(action: ResolvedAction): Boolean = when (action) {
        is ResolvedAction.LaunchApp,
        is ResolvedAction.Tap,
        is ResolvedAction.LongPress,
        is ResolvedAction.TapText,
        is ResolvedAction.TouchUp,
        is ResolvedAction.Swipe,
        is ResolvedAction.SystemGesture,
        is ResolvedAction.Key,
        is ResolvedAction.Sleep,
        -> true
        else -> false
    }

    private fun checkActionSafety(
        session: ActiveSession,
        action: ResolvedAction,
        isLocked: Boolean,
        topPackage: String?,
    ): SkydiveSafetyGuard.Verdict {
        if (isLocked) {
            return session.safetyGuard.checkEnvironment(true, topPackage, session.params.allowSettings)
        }
        if (action is ResolvedAction.Key) {
            val keyVerdict = session.safetyGuard.checkKeyCode(action.keyCode)
            if (keyVerdict is SkydiveSafetyGuard.Verdict.Block) return keyVerdict
            // Allow HOME key to leave own_app cleanly on main screen.
            if (action.keyCode == android.view.KeyEvent.KEYCODE_HOME) return SkydiveSafetyGuard.Verdict.Allow
        }
        if (action is ResolvedAction.SystemGesture && action.name.equals("home", ignoreCase = true)) {
            return SkydiveSafetyGuard.Verdict.Allow
        }
        if (action is ResolvedAction.LaunchApp) {
            return checkLaunchQuerySafety(session.safetyGuard, action.app, session.params.allowSettings)
        }
        if (action is ResolvedAction.Sleep || action is ResolvedAction.Stop || action is ResolvedAction.NoOp) {
            return SkydiveSafetyGuard.Verdict.Allow
        }
        return session.safetyGuard.checkEnvironment(false, topPackage, session.params.allowSettings)
    }

    private fun checkLaunchQuerySafety(
        guard: SkydiveSafetyGuard,
        query: String,
        allowSettings: Boolean,
    ): SkydiveSafetyGuard.Verdict {
        val trimmed = query.trim()
        if (PACKAGE_REGEX.matches(trimmed)) {
            val v = guard.checkPackage(trimmed, allowSettings)
            if (v is SkydiveSafetyGuard.Verdict.Block) return v
        }
        for (candidate in SkydiveAppAliases.resolve(trimmed)) {
            val v = guard.checkPackage(candidate, allowSettings)
            if (v is SkydiveSafetyGuard.Verdict.Block) return v
        }
        return SkydiveSafetyGuard.Verdict.Allow
    }

    private data class ActionExecOutcome(
        val ok: Boolean,
        val errorCode: String? = null,
        val topPackage: String? = null,
    )

    private fun dispatchResolvedAction(session: ActiveSession, action: ResolvedAction): ActionExecOutcome {
        if (session.params.captureMode == MODE_MAIN_A11Y) {
            val r = a11yExecutor.execute(action, session.physW, session.physH, session.safetyGuard, session.params.allowSettings)
            val pkg = a11yExecutor.foregroundPackage(session.physW, session.physH)
            return ActionExecOutcome(r.ok, r.errorCode, pkg)
        }

        // Privileged execution (`background_virtual` or `main_privileged`).
        if (action is ResolvedAction.Sleep) {
            val ms = action.ms.coerceIn(0L, 30_000L)
            if (ms > 0L) {
                try {
                    Thread.sleep(ms)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return ActionExecOutcome(false, "cancelled")
                }
            }
            return ActionExecOutcome(true)
        }
        val borrow = session.borrowRef.get()
            ?: return ActionExecOutcome(false, "channel_unavailable")

        if (action is ResolvedAction.TapText) {
            if (session.params.captureMode == MODE_MAIN_PRIVILEGED && a11yExecutor.isConnected()) {
                val pt = a11yExecutor.findTextPoint(action.text, session.physW, session.physH)
                    ?: return ActionExecOutcome(false, "text_not_found")
                return dispatchResolvedAction(session, ResolvedAction.Tap(pt.first, pt.second))
            }
            return ActionExecOutcome(false, "tap_text_unavailable")
        }

        if (action is ResolvedAction.LaunchApp) {
            val reply = runCatching {
                borrow.channel.execute(Bundle().apply {
                    putString(Proto.OP, Proto.OP_SKYDIVE_LAUNCH)
                    putString(Proto.SKYDIVE_APP_QUERY, action.app)
                    putStringArray(Proto.SKYDIVE_APP_CANDIDATES, SkydiveAppAliases.resolve(action.app).toTypedArray())
                    putStringArrayList(
                        Proto.SKYDIVE_DENY_PACKAGES,
                        ArrayList(session.safetyGuard.blockedLaunchPackages(session.params.allowSettings)),
                    )
                })
            }.getOrNull() ?: return ActionExecOutcome(false, "ipc_error")
            val ok = reply.getBoolean(Proto.OK)
            val top = reply.getString(Proto.SKYDIVE_TOP_PKG) ?: reply.getString(Proto.PKG)
            return ActionExecOutcome(ok, if (ok) null else (reply.getString(Proto.ERROR) ?: "launch_failed"), top)
        }

        val bundle = Bundle().apply { putString(Proto.OP, Proto.OP_SKYDIVE_INJECT) }
        when (action) {
            is ResolvedAction.Tap -> {
                bundle.putString(Proto.SKYDIVE_ACTION, "tap")
                bundle.putInt(Proto.X, action.x)
                bundle.putInt(Proto.Y, action.y)
            }
            is ResolvedAction.LongPress -> {
                bundle.putString(Proto.SKYDIVE_ACTION, "long_press")
                bundle.putInt(Proto.X, action.x)
                bundle.putInt(Proto.Y, action.y)
                bundle.putLong(Proto.DURATION_MS, action.durationMs)
            }
            is ResolvedAction.TouchDown -> {
                bundle.putString(Proto.SKYDIVE_ACTION, "touch_down")
                bundle.putInt(Proto.X, action.x)
                bundle.putInt(Proto.Y, action.y)
            }
            is ResolvedAction.TouchMove -> {
                bundle.putString(Proto.SKYDIVE_ACTION, "touch_move")
                bundle.putInt(Proto.X, action.x)
                bundle.putInt(Proto.Y, action.y)
            }
            is ResolvedAction.TouchUp -> {
                bundle.putString(Proto.SKYDIVE_ACTION, "touch_up")
                bundle.putInt(Proto.X, action.x)
                bundle.putInt(Proto.Y, action.y)
            }
            is ResolvedAction.Swipe -> {
                bundle.putString(Proto.SKYDIVE_ACTION, "swipe")
                bundle.putInt(Proto.X, action.x0)
                bundle.putInt(Proto.Y, action.y0)
                bundle.putInt(Proto.X2, action.x1)
                bundle.putInt(Proto.Y2, action.y1)
                bundle.putLong(Proto.DURATION_MS, action.durationMs)
                bundle.putBoolean(Proto.SKYDIVE_EASE_OUT, action.easeOut)
            }
            is ResolvedAction.Pinch -> {
                bundle.putString(Proto.SKYDIVE_ACTION, "pinch")
                bundle.putInt(Proto.SKYDIVE_CX, action.cx)
                bundle.putInt(Proto.SKYDIVE_CY, action.cy)
                bundle.putFloat(Proto.SKYDIVE_START_SPAN, action.startHalfSpan)
                bundle.putFloat(Proto.SKYDIVE_END_SPAN, action.endHalfSpan)
                bundle.putLong(Proto.DURATION_MS, action.durationMs)
            }
            is ResolvedAction.SystemGesture -> {
                bundle.putString(Proto.SKYDIVE_ACTION, "system_gesture")
                bundle.putString(Proto.GESTURE, action.name)
            }
            is ResolvedAction.Key -> {
                bundle.putString(Proto.SKYDIVE_ACTION, "key")
                bundle.putInt(Proto.SKYDIVE_KEY_CODE, action.keyCode)
            }
            is ResolvedAction.Text -> {
                bundle.putString(Proto.SKYDIVE_ACTION, "text")
                bundle.putString(Proto.TEXT, action.text)
            }
            else -> return ActionExecOutcome(true)
        }

        val reply = runCatching { borrow.channel.execute(bundle) }.getOrNull()
            ?: return ActionExecOutcome(false, "ipc_error")
        val ok = reply.getBoolean(Proto.OK)
        val top = reply.getString(Proto.SKYDIVE_TOP_PKG)
        return ActionExecOutcome(ok, if (ok) null else (reply.getString(Proto.ERROR) ?: "inject_failed"), top)
    }

    // ---- Telemetry, screen-off & safety ------------------------------------

    private fun startTelemetryAndWatchdog(session: ActiveSession) {
        session.telemetryFuture = scheduler.scheduleAtFixedRate({
            if (session.stopping.get()) return@scheduleAtFixedRate
            try {
                val tick = session.telemetryTicks.incrementAndGet()
                val nowElapsed = SystemClock.elapsedRealtime()
                synchronized(session.reconnectLock) {
                    session.reconnectBackoff.checkHealthyReset(nowElapsed)
                }

                val (locked, topPkg) = sampleEnvironment(session)
                val webrtc = session.webrtcRef.get()
                val stats: FrameStats? = webrtc?.frameStats()
                if (tick == 1L || tick % 2L == 0L) {
                    val net = runCatching { webrtc?.collectNetworkStats(250L) }.getOrNull()
                    if (net != null) {
                        session.lastRttMs = net.rttMs
                        session.lastFractionLost = net.fractionLost
                        if (tick % 2L == 0L && session.phase == PHASE_STREAMING && !session.reconnecting.get()) {
                            val adj = session.bitrateController.observe(
                                NetworkSample(rttMs = net.rttMs, fractionLost = net.fractionLost),
                            )
                            when (adj) {
                                is AdaptiveBitrateController.Adjustment.Decrease -> applyVideoBitrate(session, adj.targetBps)
                                is AdaptiveBitrateController.Adjustment.Increase -> applyVideoBitrate(session, adj.targetBps)
                                AdaptiveBitrateController.Adjustment.Hold -> Unit
                            }
                        }
                    }
                }
                val rttMs = session.lastRttMs
                val elapsedSec = ((nowElapsed - session.startedAtMs) / 1000L).coerceAtLeast(0L)

                if (locked) {
                    handleSafetyBlock(
                        session,
                        SkydiveSafetyGuard.Verdict.Block(
                            rule = SkydiveSafetyGuard.RULE_LOCKED,
                            reason = "检测到设备已锁屏，已熔断停止操控。",
                        ),
                    )
                } else if (!session.safetyPaused && topPkg != null) {
                    val verdict = session.safetyGuard.checkPackage(topPkg, session.params.allowSettings)
                    // On main screen right after launch, allow the model to navigate away from own_app
                    // via launch_app/home rather than immediately killing the session before step 1.
                    val allowOwnAppStartupGrace =
                        verdict is SkydiveSafetyGuard.Verdict.Block &&
                            verdict.rule == SkydiveSafetyGuard.RULE_OWN_APP &&
                            session.params.captureMode != MODE_BACKGROUND_VIRTUAL &&
                            session.actionsExecuted.get() == 0
                    if (verdict is SkydiveSafetyGuard.Verdict.Block && !allowOwnAppStartupGrace) {
                        handleSafetyBlock(session, verdict)
                    }
                }

                emitEvent(
                    linkedMapOf(
                        "type" to "telemetry",
                        "fps" to (stats?.recentFps ?: 0.0),
                        "width" to (stats?.width ?: session.streamW),
                        "height" to (stats?.height ?: session.streamH),
                        "framesSubmitted" to (stats?.framesSubmitted ?: 0L),
                        "keyFramesSubmitted" to (stats?.keyFramesSubmitted ?: 0L),
                        "rttMs" to rttMs,
                        "fractionLost" to session.lastFractionLost,
                        "bitrateBps" to session.bitrateController.currentBitrateBps(),
                        "topPackage" to topPkg,
                        "actionsExecuted" to session.actionsExecuted.get(),
                        "elapsedSec" to elapsedSec,
                    ),
                )
            } catch (_: Throwable) {
            }
        }, 1_000L, 1_000L, TimeUnit.MILLISECONDS)

        val maxSec = session.params.maxDurationSec
        if (maxSec > 0) {
            session.watchdogFuture = scheduler.schedule({
                if (!session.stopping.get()) {
                    asyncExecutor.execute {
                        teardownSession(
                            session,
                            completed = false,
                            stopReason = "timeout",
                            errorCode = "timeout",
                            errorMessage = "已达到最大运行时长（${maxSec}s）",
                        )
                    }
                }
            }, maxSec.toLong(), TimeUnit.SECONDS)
        }
    }

    private fun registerScreenOffReceiver(session: ActiveSession) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (intent.action != Intent.ACTION_SCREEN_OFF) return
                val verdict = SkydiveSafetyGuard.Verdict.Block(
                    rule = SkydiveSafetyGuard.RULE_SCREEN_OFF,
                    reason = "检测到屏幕熄灭，已立即断流并停止操控。",
                    packageName = session.topPackage,
                )
                emitSafety(session, verdict, paused = false)
                asyncExecutor.execute {
                    teardownSession(
                        session,
                        completed = false,
                        stopReason = SkydiveSafetyGuard.RULE_SCREEN_OFF,
                        errorCode = SkydiveSafetyGuard.RULE_SCREEN_OFF,
                        errorMessage = verdict.reason,
                    )
                }
            }
        }
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                appContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                appContext.registerReceiver(receiver, filter)
            }
            session.screenOffReceiver = receiver
        }
    }

    private fun handleSafetyBlock(session: ActiveSession, verdict: SkydiveSafetyGuard.Verdict.Block) {
        if (session.stopping.get()) return
        val firstPause = !session.safetyPaused || session.safetyRule != verdict.rule
        session.safetyPaused = true
        session.safetyRule = verdict.rule
        session.safetyReason = verdict.reason
        if (firstPause) {
            emitPhase(session, PHASE_PAUSED_SAFETY)
            emitSafety(session, verdict, paused = true)
        }
        if (session.params.once) {
            asyncExecutor.execute {
                teardownSession(
                    session,
                    completed = false,
                    stopReason = "safety_blocked",
                    errorCode = verdict.rule,
                    errorMessage = verdict.reason,
                )
            }
        }
    }

    private fun sampleEnvironment(session: ActiveSession): Pair<Boolean, String?> {
        var locked = isDeviceLockedOrScreenOff()
        var topPkg = session.topPackage
        if (session.params.captureMode == MODE_MAIN_A11Y) {
            topPkg = a11yExecutor.foregroundPackage(session.physW, session.physH) ?: topPkg
        } else {
            val borrow = session.borrowRef.get()
            if (borrow != null && borrow.channel.alive()) {
                val reply = runCatching {
                    borrow.channel.execute(Bundle().apply { putString(Proto.OP, Proto.OP_SKYDIVE_STATUS) })
                }.getOrNull()
                if (reply?.getBoolean(Proto.OK) == true) {
                    locked = locked || reply.getBoolean(Proto.SKYDIVE_LOCKED, false)
                    reply.getString(Proto.SKYDIVE_TOP_PKG)?.let { topPkg = it }
                }
            }
        }
        session.topPackage = topPkg
        return locked to topPkg
    }

    private fun requestKeyFrame(session: ActiveSession) {
        if (session.stopping.get()) return
        if (session.params.captureMode == MODE_BACKGROUND_VIRTUAL) {
            val borrow = session.borrowRef.get() ?: return
            if (borrow.channel.alive()) {
                runCatching {
                    borrow.channel.execute(Bundle().apply { putString(Proto.OP, Proto.OP_SKYDIVE_REQUEST_IDR) })
                }
            }
        } else {
            SkydiveProjectionService.requestIdr()
        }
    }

    private fun applyVideoBitrate(session: ActiveSession, targetBps: Int) {
        if (session.stopping.get()) return
        if (session.params.captureMode == MODE_BACKGROUND_VIRTUAL) {
            val borrow = session.borrowRef.get() ?: return
            if (borrow.channel.alive()) {
                runCatching {
                    borrow.channel.execute(Bundle().apply {
                        putString(Proto.OP, Proto.OP_SKYDIVE_SET_BITRATE)
                        putInt(Proto.SKYDIVE_BITRATE, targetBps)
                    })
                }
            }
        } else {
            SkydiveProjectionService.setVideoBitrate(targetBps)
        }
    }

    private fun cancelPendingConfirm(session: ActiveSession) {
        session.pendingConfirmRef.getAndSet(null)?.cancel()
    }

    private fun sleepInterruptibly(durationMs: Long, shouldStop: () -> Boolean): Boolean {
        val deadline = SystemClock.elapsedRealtime() + durationMs.coerceAtLeast(0L)
        while (!shouldStop()) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0L) return true
            try {
                Thread.sleep(minOf(50L, remaining))
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return false
    }

    private fun teardownSession(
        session: ActiveSession,
        completed: Boolean,
        stopReason: String,
        errorCode: String?,
        errorMessage: String?,
    ) {
        if (!session.stopping.compareAndSet(false, true)) return
        session.phase = PHASE_STOPPING
        emitPhase(session, PHASE_STOPPING)
        cancelDisconnectGrace(session)
        cancelPendingConfirm(session)
        session.streamingPreviews.clear()
        val hadDrawings = annotationOverlay.count() > 0
        annotationOverlay.detach()
        hudOverlay.detach()
        if (hadDrawings) {
            emitDrawingState(0)
        }

        session.telemetryFuture?.cancel(false)
        session.telemetryFuture = null
        session.watchdogFuture?.cancel(false)
        session.watchdogFuture = null

        session.screenOffReceiver?.let { r ->
            session.screenOffReceiver = null
            runCatching { appContext.unregisterReceiver(r) }
        }

        session.webrtcRef.getAndSet(null)?.let { w ->
            runCatching { w.close() }
        }

        session.socketRef.getAndSet(null)?.let { s ->
            runCatching { s.close() }
        }
        session.readerThread?.let { t ->
            session.readerThread = null
            runCatching { t.interrupt() }
        }

        if (session.usesProjection) {
            session.usesProjection = false
            runCatching { SkydiveProjectionService.stop(appContext) }
        }

        session.borrowRef.getAndSet(null)?.let { borrow ->
            try {
                if (borrow.channel.alive()) {
                    runCatching {
                        borrow.channel.execute(Bundle().apply { putString(Proto.OP, Proto.OP_SKYDIVE_STOP) })
                    }
                }
            } finally {
                runCatching { BackgroundControl.get(appContext).releaseSkydiveBorrow(borrow) }
            }
        }

        synchronized(sessionLock) {
            if (active === session) active = null
        }

        val summaryText = errorMessage
            ?: session.safetyReason
            ?: session.lastActionSummary
            ?: if (completed) "任务已完成（执行 ${session.actionsExecuted.get()} 步）" else "会话已停止（$stopReason）"

        session.completionRef.set(
            CompletionSummary(
                completed = completed,
                stopReason = stopReason,
                actionsExecuted = session.actionsExecuted.get(),
                summary = summaryText,
                topPackage = session.topPackage,
                errorCode = errorCode,
                errorMessage = errorMessage,
            ),
        )
        session.phase = PHASE_IDLE
        emitEvent(
            linkedMapOf(
                "type" to "stopped",
                "reason" to stopReason,
                "completed" to completed,
                "actionsExecuted" to session.actionsExecuted.get(),
                "topPackage" to session.topPackage,
                "summary" to summaryText,
                "timestampMs" to System.currentTimeMillis(),
            ),
        )
        emitEvent(
            linkedMapOf(
                "type" to "phase",
                "phase" to PHASE_IDLE,
                "captureMode" to session.params.captureMode,
                "sessionId" to session.sessionId,
            ),
        )
        session.completionLatch.countDown()
    }

    // ---- Event helpers -----------------------------------------------------

    private fun emitPhase(session: ActiveSession, phase: String) {
        session.phase = phase
        if (session.params.overlayEnabled && !session.params.once && phase != PHASE_STOPPING && phase != PHASE_IDLE) {
            hudOverlay.updatePhase(phase)
        }
        emitEvent(
            linkedMapOf(
                "type" to "phase",
                "phase" to phase,
                "captureMode" to session.params.captureMode,
                "sessionId" to session.sessionId,
            ),
        )
    }

    private fun emitAction(
        commandId: String,
        commandType: String,
        summary: String,
        status: String,
        errorCode: String?,
        topPackage: String?,
    ) {
        emitEvent(
            linkedMapOf(
                "type" to "action",
                "commandId" to commandId,
                "commandType" to commandType,
                "summary" to summary,
                "status" to status,
                "code" to errorCode,
                "errorCode" to errorCode,
                "topPackage" to topPackage,
                "timestampMs" to System.currentTimeMillis(),
            ),
        )
    }

    private fun emitSafety(session: ActiveSession, verdict: SkydiveSafetyGuard.Verdict.Block, paused: Boolean) {
        emitEvent(
            linkedMapOf(
                "type" to "safety",
                "code" to verdict.rule,
                "rule" to verdict.rule,
                "reason" to verdict.reason,
                "packageName" to verdict.packageName,
                "canHandoff" to (session.params.captureMode == MODE_BACKGROUND_VIRTUAL),
                "paused" to paused,
                "timestampMs" to System.currentTimeMillis(),
            ),
        )
    }

    private fun emitVoiceState(session: ActiveSession) {
        if (session.params.overlayEnabled && !session.params.once) {
            hudOverlay.updateVoiceState(session.params.voiceEnabled, session.micMuted)
        }
        emitEvent(
            linkedMapOf(
                "type" to "voice_state",
                "voiceEnabled" to session.params.voiceEnabled,
                "micMuted" to session.micMuted,
                "speakerMuted" to session.speakerMuted,
                "timestampMs" to System.currentTimeMillis(),
            ),
        )
    }

    private fun emitError(code: String, message: String, fatal: Boolean) {
        emitEvent(
            linkedMapOf(
                "type" to "error",
                "code" to code,
                "message" to message,
                "fatal" to fatal,
                "timestampMs" to System.currentTimeMillis(),
            ),
        )
    }

    private fun emitLabel(text: String, streaming: Boolean, source: String, labelId: String? = null) {
        val cur = active
        if (cur != null && cur.params.overlayEnabled && !cur.params.once) {
            hudOverlay.updateSubtitle(text)
        }
        emitEvent(
            linkedMapOf(
                "type" to "label",
                "text" to text,
                "streaming" to streaming,
                "source" to source,
                "labelId" to labelId,
                "timestampMs" to System.currentTimeMillis(),
            ),
        )
    }

    private fun emitConfirmRequest(commandId: String, prompt: String) {
        val cur = active
        if (cur != null && cur.params.overlayEnabled && !cur.params.once) {
            hudOverlay.showConfirm(commandId, prompt)
        }
        emitEvent(
            linkedMapOf(
                "type" to "confirm_request",
                "commandId" to commandId,
                "prompt" to prompt,
                "timestampMs" to System.currentTimeMillis(),
            ),
        )
    }

    private fun emitConfirmResolved(commandId: String, approved: Boolean, reason: String?) {
        hudOverlay.hideConfirm(commandId)
        emitEvent(
            linkedMapOf(
                "type" to "confirm_resolved",
                "commandId" to commandId,
                "approved" to approved,
                "reason" to reason,
                "timestampMs" to System.currentTimeMillis(),
            ),
        )
    }

    private fun emitDrawingState(count: Int) {
        emitEvent(
            linkedMapOf(
                "type" to "drawing_state",
                "count" to count.coerceAtLeast(0),
                "timestampMs" to System.currentTimeMillis(),
            ),
        )
    }

    private fun emitReconnect(attempt: Int, maxAttempts: Int, reason: String, delayMs: Long) {
        val cur = active
        if (cur != null && cur.params.overlayEnabled && !cur.params.once) {
            hudOverlay.updatePhase(PHASE_RECONNECTING, statusHint = "重连中 $attempt/$maxAttempts")
        }
        emitEvent(
            linkedMapOf(
                "type" to "reconnect",
                "attempt" to attempt,
                "maxAttempts" to maxAttempts,
                "reason" to reason,
                "delayMs" to delayMs,
                "timestampMs" to System.currentTimeMillis(),
            ),
        )
    }

    // ---- Helpers -----------------------------------------------------------

    private fun startFailure(code: String, message: String): Map<String, Any?> = linkedMapOf(
        "ok" to false,
        "sessionId" to null,
        "captureMode" to null,
        "streamWidth" to 0,
        "streamHeight" to 0,
        "errorCode" to code,
        "errorMessage" to message,
    )

    private fun isDeviceLockedOrScreenOff(): Boolean {
        val power = appContext.getSystemService(PowerManager::class.java)
        val keyguard = appContext.getSystemService(KeyguardManager::class.java)
        return (power != null && !power.isInteractive) || (keyguard != null && keyguard.isKeyguardLocked)
    }

    @Suppress("DEPRECATION")
    private fun physicalDisplaySize(): Pair<Int, Int> {
        if (Build.VERSION.SDK_INT >= 30) {
            val wm = appContext.getSystemService(WindowManager::class.java)
            if (wm != null) {
                val b = wm.maximumWindowMetrics.bounds
                if (b.width() > 0 && b.height() > 0) return b.width() to b.height()
            }
        }
        val pt = Point()
        appContext.getSystemService(DisplayManager::class.java)
            ?.getDisplay(Display.DEFAULT_DISPLAY)
            ?.getRealSize(pt)
        return if (pt.x > 0 && pt.y > 0) pt.x to pt.y else 1080 to 2400
    }

    private fun normalizeReasoning(raw: String): String = when (raw.trim().lowercase()) {
        "low", "medium", "high", "xhigh" -> raw.trim().lowercase()
        else -> "low"
    }

    private fun sanitizeErrorMessage(raw: String): String =
        raw.replace(Regex("Bearer\\s+[A-Za-z0-9._-]+", RegexOption.IGNORE_CASE), "Bearer [REDACTED]")
            .take(500)

    private fun readFully(input: InputStream, buf: ByteArray, len: Int) {
        var off = 0
        while (off < len) {
            val n = input.read(buf, off, len - off)
            if (n < 0) throw EOFException("stream closed")
            off += n
        }
    }

    private class SessionStartException(val code: String, message: String) : Exception(message)

    companion object {
        const val MODE_BACKGROUND_VIRTUAL = "background_virtual"
        const val MODE_MAIN_PRIVILEGED = "main_privileged"
        const val MODE_MAIN_A11Y = "main_a11y"

        const val PHASE_IDLE = "idle"
        const val PHASE_STARTING = "starting"
        const val PHASE_CONNECTING = "connecting"
        const val PHASE_RECONNECTING = "reconnecting"
        const val PHASE_STREAMING = "streaming"
        const val PHASE_PAUSED_SAFETY = "paused_safety"
        const val PHASE_STOPPING = "stopping"

        private val VALID_CAPTURE_MODES = setOf(
            MODE_BACKGROUND_VIRTUAL,
            MODE_MAIN_PRIVILEGED,
            MODE_MAIN_A11Y,
        )

        internal fun validateStartParams(
            params: StartParams,
            micPermissionGranted: Boolean,
        ): Pair<String, String>? {
            if (params.accessToken.isBlank() || params.accountId.isBlank()) {
                return "missing_credentials" to "请先登录有效的 ChatGPT 账号"
            }
            if (params.captureMode !in VALID_CAPTURE_MODES) {
                return "invalid_mode" to "不支持的采集模式：${params.captureMode}"
            }
            if (params.voiceEnabled && !micPermissionGranted) {
                return "mic_permission_required" to "需要麦克风权限才能开启原生实时语音控屏"
            }
            if (params.prompt.isBlank() && !(params.voiceEnabled && !params.once)) {
                return "empty_prompt" to "请输入任务指令"
            }
            return null
        }
        private val PACKAGE_REGEX = Regex("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+")

        private const val DEFAULT_MAX_LONG_EDGE = 1056
        private const val DEFAULT_FPS = 20
        private const val DEFAULT_BITRATE = 2_500_000
        private const val DEFAULT_ONCE_MAX_DURATION_SEC = 180
        private const val DISCONNECT_GRACE_MS = 7_000L
        private const val CONFIRM_TIMEOUT_MS = 60_000L
        private const val ICE_GATHER_TIMEOUT_MS = 5_000L
        private const val MAX_VIDEO_FRAME_BYTES = 8 * 1024 * 1024
    }
}
