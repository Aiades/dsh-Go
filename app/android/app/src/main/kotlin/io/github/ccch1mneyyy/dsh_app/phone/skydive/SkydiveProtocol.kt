package io.github.ccch1mneyyy.dsh_app.phone.skydive

import io.github.ccch1mneyyy.dsh_app.phone.Json
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.math.BigDecimal
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.util.Locale
import java.util.UUID

const val DEFAULT_SD_URL = "https://chatgpt.com/realtime/sd"

data class SkydiveCredentials(
    val accessToken: String,
    val accountId: String,
) {
    override fun toString(): String =
        "SkydiveCredentials(accessToken=<redacted>, accountId=${if (accountId.isBlank()) "" else "<set>"})"
}

data class SkydiveSessionConfig(
    val platform: String = "macos",
    val reasoningEffort: String = "low",
    val model: String? = "sd-fast",
)

data class SkydiveHandshakeResponse(
    val sessionId: String,
    val answerSdp: String,
)

sealed class SkydiveHandshakeException(val code: String, message: String) : Exception(message) {
    class Unauthorized(
        message: String = "Skydive authentication expired or invalid (HTTP 401)",
    ) : SkydiveHandshakeException("unauthorized", message)

    class Forbidden(
        val detail: String,
    ) : SkydiveHandshakeException("forbidden", detail.ifBlank { "Skydive access forbidden (HTTP 403)" })

    class HttpError(
        val status: Int,
        val body: String,
    ) : SkydiveHandshakeException("http_error", "Skydive handshake failed (HTTP $status): $body")

    class TransportError(
        cause: Throwable,
    ) : SkydiveHandshakeException("transport_error", cause.message ?: cause.javaClass.simpleName) {
        init {
            initCause(cause)
        }
    }
}

object SkydiveHandshakeClient {
    private const val USER_AGENT = "Skydive/1.0 (macOS) SkydiveEvents/1"
    private const val OAI_CLIENT_VERSION = "26.1212.21740"
    private const val X_SKYDIVE_PREVIEW = "1"
    private const val MODEL_FAST = "sd-fast"
    private const val MODEL_ULTRAFAST = "sd-ultrafast"
    private const val MAX_RESPONSE_BYTES = 1024 * 1024
    private const val FORBIDDEN_BODY_LIMIT = 300
    private const val HTTP_ERROR_BODY_LIMIT = 500
    private val MODEL_SLUG_REGEX = Regex("^[a-z0-9][a-z0-9_-]{0,63}$")

    fun isValidModelSlug(slug: String): Boolean = MODEL_SLUG_REGEX.matches(slug)

    fun resolveModel(speed: String, explicitModel: String? = null): String {
        val explicit = explicitModel?.trim()
        if (!explicit.isNullOrEmpty()) {
            require(isValidModelSlug(explicit)) { "Invalid Skydive model slug: $explicit" }
            return explicit
        }
        return when (speed.trim().lowercase(Locale.ROOT)) {
            "ultrafast", "ultra-fast", "ultra_fast", "sd-ultrafast", "sd_ultrafast" -> MODEL_ULTRAFAST
            else -> MODEL_FAST
        }
    }

    fun buildHandshakeBody(offerSdp: String, config: SkydiveSessionConfig): String {
        val normalizedPlatform = when (config.platform.trim().lowercase(Locale.ROOT)) {
            "windows" -> "windows"
            else -> "macos"
        }
        val normalizedReasoning = when (config.reasoningEffort.trim().lowercase(Locale.ROOT)) {
            "low", "medium", "high", "xhigh" -> config.reasoningEffort.trim().lowercase(Locale.ROOT)
            else -> "low"
        }
        val computer = linkedMapOf<String, Any?>(
            "platform" to normalizedPlatform,
            "reasoning_effort" to normalizedReasoning,
            "drawing" to linkedMapOf("supported" to emptyList<String>()),
            "previews" to emptyList<String>(),
            "timing" to linkedMapOf("client_action_freshness" to 1),
        )
        val session = linkedMapOf<String, Any?>(
            "type" to "skydive",
        )
        val model = config.model?.trim()
        if (!model.isNullOrEmpty()) {
            require(isValidModelSlug(model)) { "Invalid Skydive model slug: $model" }
            session["model"] = model
        }
        session["computer"] = computer

        val root = linkedMapOf<String, Any?>(
            "session" to session,
            "transport" to linkedMapOf(
                "type" to "webrtc",
                "sdp" to offerSdp,
            ),
        )
        return Json.write(root)
    }

    fun createSession(
        creds: SkydiveCredentials,
        offerSdp: String,
        config: SkydiveSessionConfig,
        sdUrl: String = DEFAULT_SD_URL,
        timeoutMs: Int = 15_000,
    ): SkydiveHandshakeResponse {
        val bodyBytes = buildHandshakeBody(offerSdp, config).toByteArray(Charsets.UTF_8)
        var conn: HttpURLConnection? = null
        try {
            val url = URL(sdUrl)
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                doOutput = true
                // Never follow redirects automatically so Authorization is never forwarded elsewhere.
                instanceFollowRedirects = false
                setRequestProperty("Authorization", "Bearer ${creds.accessToken}")
                setRequestProperty("ChatGPT-Account-ID", creds.accountId)
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("OAI-Client-Version", OAI_CLIENT_VERSION)
                setRequestProperty("X-Skydive-Preview", X_SKYDIVE_PREVIEW)
                setRequestProperty("Content-Type", "application/json")
                setFixedLengthStreamingMode(bodyBytes.size)
            }
            conn.outputStream.use { it.write(bodyBytes) }
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val responseText = stream?.use { readBoundedUtf8(it) }.orEmpty()

            return when (status) {
                HttpURLConnection.HTTP_CREATED -> parseHandshakeResponse(responseText)
                HttpURLConnection.HTTP_UNAUTHORIZED -> throw SkydiveHandshakeException.Unauthorized()
                HttpURLConnection.HTTP_FORBIDDEN ->
                    throw SkydiveHandshakeException.Forbidden(responseText.take(FORBIDDEN_BODY_LIMIT))
                else ->
                    throw SkydiveHandshakeException.HttpError(status, responseText.take(HTTP_ERROR_BODY_LIMIT))
            }
        } catch (e: SkydiveHandshakeException) {
            throw e
        } catch (e: IOException) {
            throw SkydiveHandshakeException.TransportError(e)
        } catch (e: SecurityException) {
            throw SkydiveHandshakeException.TransportError(e)
        } finally {
            conn?.disconnect()
        }
    }

    internal fun hasValidH264VideoAnswer(answerSdp: String): Boolean {
        var inActiveVideo = false
        for (rawLine in answerSdp.lineSequence()) {
            val line = rawLine.trim()
            if (line.startsWith("m=", ignoreCase = true)) {
                inActiveVideo = false
                if (line.startsWith("m=video ", ignoreCase = true)) {
                    val parts = line.split(' ').filter { it.isNotEmpty() }
                    val port = parts.getOrNull(1)?.toIntOrNull()
                    if (port != null && port > 0) {
                        inActiveVideo = true
                    }
                }
            } else if (inActiveVideo &&
                line.startsWith("a=rtpmap:", ignoreCase = true) &&
                line.contains("H264/90000", ignoreCase = true)
            ) {
                return true
            }
        }
        return false
    }

    private fun parseHandshakeResponse(body: String): SkydiveHandshakeResponse {
        val parsed = try {
            Json.parse(body) as? Map<*, *>
        } catch (_: Json.JsonException) {
            null
        } ?: throw SkydiveHandshakeException.HttpError(
            HttpURLConnection.HTTP_CREATED,
            "Malformed JSON handshake response: ${body.take(HTTP_ERROR_BODY_LIMIT)}",
        )
        val sessionId = (parsed["session"] as? Map<*, *>)?.get("id") as? String
        val answerSdp = (parsed["transport"] as? Map<*, *>)?.get("sdp") as? String
        if (sessionId.isNullOrBlank() || answerSdp.isNullOrBlank()) {
            throw SkydiveHandshakeException.HttpError(
                HttpURLConnection.HTTP_CREATED,
                "Missing session.id or transport.sdp in handshake response",
            )
        }
        if (!hasValidH264VideoAnswer(answerSdp)) {
            throw SkydiveHandshakeException.HttpError(
                HttpURLConnection.HTTP_CREATED,
                "Answer SDP does not accept active H264/90000 video",
            )
        }
        return SkydiveHandshakeResponse(sessionId = sessionId, answerSdp = answerSdp)
    }

    private fun readBoundedUtf8(input: InputStream): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var total = 0
        while (total < MAX_RESPONSE_BYTES) {
            val n = input.read(buf, 0, minOf(buf.size, MAX_RESPONSE_BYTES - total))
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toString(Charsets.UTF_8.name())
    }
}

sealed class SkydiveCoord {
    data class Absolute(val value: Double) : SkydiveCoord()
    data class Relative(val value: Double) : SkydiveCoord()
    data class Scalar(val value: Double) : SkydiveCoord()
}

sealed class SkydiveCommand {
    data class Move(val x: SkydiveCoord, val y: SkydiveCoord) : SkydiveCommand()
    data class Click(val button: String?, val x: SkydiveCoord?, val y: SkydiveCoord?) : SkydiveCommand()
    data class Drag(val x: SkydiveCoord?, val y: SkydiveCoord?) : SkydiveCommand()
    data object Release : SkydiveCommand()
    data class Scroll(
        val dx: SkydiveCoord?,
        val dy: SkydiveCoord?,
        val x: SkydiveCoord?,
        val y: SkydiveCoord?,
    ) : SkydiveCommand()

    data class Sleep(val ms: Double?) : SkydiveCommand()
    data class Press(val key: String?) : SkydiveCommand()
    data class Text(val text: String) : SkydiveCommand()
    data object Stop : SkydiveCommand()
    data object Wait : SkydiveCommand()
    data class Fling(
        val x: SkydiveCoord?,
        val y: SkydiveCoord?,
        val dx: SkydiveCoord?,
        val dy: SkydiveCoord?,
        val durationMs: Long?,
    ) : SkydiveCommand()

    data class Pinch(
        val x: SkydiveCoord?,
        val y: SkydiveCoord?,
        val scale: Double?,
        val span: Double?,
        val durationMs: Long?,
    ) : SkydiveCommand()

    data class LongPress(val x: SkydiveCoord?, val y: SkydiveCoord?, val ms: Long?) : SkydiveCommand()
    data class Gesture(val name: String) : SkydiveCommand()
    data class LaunchApp(val app: String) : SkydiveCommand()
    data class TapText(val text: String) : SkydiveCommand()
    data class Unknown(val rawType: String) : SkydiveCommand()
}

data class SkydiveCommandUpdate(
    val op: String,
    val commandId: String,
    val inputVideoCaptureNtpMs: Long?,
    val command: SkydiveCommand,
)

sealed class SkydiveServerEvent {
    data class SessionCreated(val sessionId: String?, val rawJson: String) : SkydiveServerEvent()
    data object InputAccepted : SkydiveServerEvent()
    data class ComputerCommands(
        val batchSeq: Long?,
        val updates: List<SkydiveCommandUpdate>,
    ) : SkydiveServerEvent()

    data object SafetyStarted : SkydiveServerEvent()
    data object SafetyFinished : SkydiveServerEvent()
    data object TelemetryReport : SkydiveServerEvent()
    data class Error(val code: String?, val message: String?) : SkydiveServerEvent()
    data object Closed : SkydiveServerEvent()
    data class Other(val eventType: String) : SkydiveServerEvent()
}

data class SkydiveCommandResult(
    val commandId: String,
    val status: String,
    val timestamp: Double,
    val code: String? = null,
) {
    companion object {
        fun succeeded(commandId: String, timestamp: Double): SkydiveCommandResult =
            SkydiveCommandResult(commandId = commandId, status = "succeeded", timestamp = timestamp, code = null)

        fun failed(commandId: String, timestamp: Double, code: String): SkydiveCommandResult =
            SkydiveCommandResult(commandId = commandId, status = "failed", timestamp = timestamp, code = code)
    }
}

object SkydiveEvents {
    private val PREVIEW_OPS = setOf("begin", "delta", "cancelled", "cancel")

    fun parseServerEvent(rawJson: String): SkydiveServerEvent {
        val root = try {
            Json.parse(rawJson) as? Map<*, *>
        } catch (_: Json.JsonException) {
            null
        } ?: return SkydiveServerEvent.Other("")

        return when (val type = root["type"] as? String ?: "") {
            "session.created" -> {
                val sessionId = (root["session"] as? Map<*, *>)?.get("id") as? String
                SkydiveServerEvent.SessionCreated(sessionId = sessionId, rawJson = rawJson)
            }
            "input.accepted" -> SkydiveServerEvent.InputAccepted
            "computer.commands" -> parseComputerCommands(root)
            "computer.safety.started" -> SkydiveServerEvent.SafetyStarted
            "computer.safety.finished" -> SkydiveServerEvent.SafetyFinished
            "telemetry.report" -> SkydiveServerEvent.TelemetryReport
            "error" -> {
                val errObj = (root["error"] as? Map<*, *>) ?: root
                SkydiveServerEvent.Error(
                    code = errObj["code"] as? String,
                    message = errObj["message"] as? String,
                )
            }
            "closed" -> SkydiveServerEvent.Closed
            else -> SkydiveServerEvent.Other(type)
        }
    }

    fun buildInputTextAppend(text: String): String {
        val payload = linkedMapOf<String, Any?>(
            "type" to "input.text.append",
            "event_id" to "event_${UUID.randomUUID().toString().replace("-", "")}",
            "submission_id" to UUID.randomUUID().toString(),
            "text" to text,
            "source" to "typed",
        )
        return Json.write(payload)
    }

    fun buildCommandResults(results: List<SkydiveCommandResult>): String {
        val items = results.map { r ->
            val obj = linkedMapOf<String, Any?>(
                "command_id" to r.commandId,
                "status" to r.status,
                "timestamp" to PlainJsonFloat(r.timestamp),
            )
            if (r.status != "succeeded" && !r.code.isNullOrEmpty()) {
                obj["code"] = r.code
            }
            obj
        }
        val payload = linkedMapOf<String, Any?>(
            "type" to "computer.command.results",
            "event_id" to UUID.randomUUID().toString(),
            "results" to items,
        )
        return Json.write(payload)
    }

    fun summarizeCommand(cmd: SkydiveCommand): String = when (cmd) {
        is SkydiveCommand.Move -> "move(${formatCoord(cmd.x)}, ${formatCoord(cmd.y)})"
        is SkydiveCommand.Click -> {
            val btn = cmd.button ?: "left"
            val xy = formatOptionalPair(cmd.x, cmd.y)
            if (xy.isEmpty()) "click($btn)" else "click($btn, $xy)"
        }
        is SkydiveCommand.Drag -> {
            val xy = formatOptionalPair(cmd.x, cmd.y)
            if (xy.isEmpty()) "drag" else "drag($xy)"
        }
        SkydiveCommand.Release -> "release"
        is SkydiveCommand.Scroll -> {
            val dx = cmd.dx?.let(::formatCoord) ?: "0"
            val dy = cmd.dy?.let(::formatCoord) ?: "0"
            "scroll(dx=$dx, dy=$dy)"
        }
        is SkydiveCommand.Sleep -> "sleep(${cmd.ms?.toLong() ?: 0}ms)"
        is SkydiveCommand.Press -> "press(${cmd.key.orEmpty()})"
        is SkydiveCommand.Text -> "text(len=${cmd.text.length})"
        SkydiveCommand.Stop -> "stop"
        SkydiveCommand.Wait -> "wait"
        is SkydiveCommand.Fling -> {
            val dx = cmd.dx?.let(::formatCoord) ?: "0"
            val dy = cmd.dy?.let(::formatCoord) ?: "default"
            "fling(dx=$dx, dy=$dy)"
        }
        is SkydiveCommand.Pinch -> "pinch(scale=${cmd.scale ?: 1.6})"
        is SkydiveCommand.LongPress -> "long_press(${cmd.ms ?: 650}ms)"
        is SkydiveCommand.Gesture -> "gesture(${cmd.name})"
        is SkydiveCommand.LaunchApp -> "launch_app(${cmd.app})"
        is SkydiveCommand.TapText -> "tap_text(${cmd.text.take(24)})"
        is SkydiveCommand.Unknown -> "unknown(${cmd.rawType})"
    }

    fun commandTypeName(cmd: SkydiveCommand): String = when (cmd) {
        is SkydiveCommand.Move -> "computer.move"
        is SkydiveCommand.Click -> "computer.click"
        is SkydiveCommand.Drag -> "computer.drag"
        SkydiveCommand.Release -> "computer.release"
        is SkydiveCommand.Scroll -> "computer.scroll"
        is SkydiveCommand.Sleep -> "computer.sleep"
        is SkydiveCommand.Press -> "computer.press"
        is SkydiveCommand.Text -> "computer.text"
        SkydiveCommand.Stop -> "computer.stop"
        SkydiveCommand.Wait -> "computer.wait"
        is SkydiveCommand.Fling -> "computer.fling"
        is SkydiveCommand.Pinch -> "computer.pinch"
        is SkydiveCommand.LongPress -> "computer.long_press"
        is SkydiveCommand.Gesture -> "computer.gesture"
        is SkydiveCommand.LaunchApp -> "computer.launch_app"
        is SkydiveCommand.TapText -> "computer.tap_text"
        is SkydiveCommand.Unknown -> cmd.rawType.ifBlank { "computer.unknown" }
    }

    fun unixMillisDouble(): Double {
        val now = Instant.now()
        return now.epochSecond * 1000.0 + now.nano / 1_000_000.0
    }

    private fun parseComputerCommands(root: Map<*, *>): SkydiveServerEvent.ComputerCommands {
        val batchSeq = asLong(root["batch_seq"])
        val rawUpdates = root["updates"] as? List<*> ?: emptyList<Any?>()
        val parsedUpdates = ArrayList<SkydiveCommandUpdate>(rawUpdates.size)
        for (entry in rawUpdates) {
            val item = entry as? Map<*, *> ?: continue
            val op = (item["op"] as? String)?.trim().orEmpty()
            // Preview ops must never execute or receive an ACK, even when carrying a command payload.
            if (op in PREVIEW_OPS) continue
            if (op.isNotEmpty() && op != "ready") continue

            val commandId = item["command_id"] as? String
            if (commandId.isNullOrBlank()) continue
            val cmdMap = item["command"] as? Map<*, *> ?: continue
            val ntpMs = asLong(item["input_video_capture_ntp_ms"])
            parsedUpdates += SkydiveCommandUpdate(
                op = op,
                commandId = commandId,
                inputVideoCaptureNtpMs = ntpMs,
                command = parseCommand(cmdMap),
            )
        }
        return SkydiveServerEvent.ComputerCommands(batchSeq = batchSeq, updates = parsedUpdates)
    }

    private fun parseCommand(cmd: Map<*, *>): SkydiveCommand {
        val rawType = (cmd["type"] as? String)?.trim().orEmpty()
        return when (rawType) {
            "computer.move" -> SkydiveCommand.Move(
                x = parseCoord(cmd["x"]) ?: SkydiveCoord.Scalar(0.0),
                y = parseCoord(cmd["y"]) ?: SkydiveCoord.Scalar(0.0),
            )
            "computer.click" -> SkydiveCommand.Click(
                button = cmd["button"] as? String,
                x = parseCoord(cmd["x"]),
                y = parseCoord(cmd["y"]),
            )
            "computer.drag" -> SkydiveCommand.Drag(
                x = parseCoord(cmd["x"]),
                y = parseCoord(cmd["y"]),
            )
            "computer.release" -> SkydiveCommand.Release
            "computer.scroll" -> SkydiveCommand.Scroll(
                dx = parseCoord(cmd["dx"]),
                dy = parseCoord(cmd["dy"]),
                x = parseCoord(cmd["x"]),
                y = parseCoord(cmd["y"]),
            )
            "computer.sleep" -> SkydiveCommand.Sleep(ms = asDouble(cmd["ms"]))
            "computer.press", "computer.key" -> SkydiveCommand.Press(
                key = (cmd["key"] as? String) ?: (cmd["name"] as? String),
            )
            "computer.text", "computer.type" -> SkydiveCommand.Text(
                text = cmd["text"] as? String ?: "",
            )
            "computer.stop" -> SkydiveCommand.Stop
            "computer.wait" -> SkydiveCommand.Wait
            "computer.fling" -> SkydiveCommand.Fling(
                x = parseCoord(cmd["x"]),
                y = parseCoord(cmd["y"]),
                dx = parseCoord(cmd["dx"]),
                dy = parseCoord(cmd["dy"]),
                durationMs = asLong(cmd["duration_ms"]),
            )
            "computer.pinch" -> SkydiveCommand.Pinch(
                x = parseCoord(cmd["x"]),
                y = parseCoord(cmd["y"]),
                scale = asDouble(cmd["scale"]),
                span = asDouble(cmd["span"]),
                durationMs = asLong(cmd["duration_ms"]),
            )
            "computer.long_press" -> SkydiveCommand.LongPress(
                x = parseCoord(cmd["x"]),
                y = parseCoord(cmd["y"]),
                ms = asLong(cmd["ms"]),
            )
            "computer.gesture" -> SkydiveCommand.Gesture(
                name = (cmd["name"] as? String) ?: (cmd["gesture"] as? String) ?: "",
            )
            "computer.back" -> SkydiveCommand.Gesture("back")
            "computer.home" -> SkydiveCommand.Gesture("home")
            "computer.recents" -> SkydiveCommand.Gesture("recents")
            "computer.notifications" -> SkydiveCommand.Gesture("notifications")
            "computer.launch_app", "computer.open_app" -> SkydiveCommand.LaunchApp(
                app = (cmd["app"] as? String)
                    ?: (cmd["package"] as? String)
                    ?: (cmd["name"] as? String)
                    ?: "",
            )
            "computer.tap_text", "computer.click_text" -> SkydiveCommand.TapText(
                text = cmd["text"] as? String ?: "",
            )
            else -> SkydiveCommand.Unknown(rawType)
        }
    }

    private fun parseCoord(raw: Any?): SkydiveCoord? = when (raw) {
        null -> null
        is Number -> raw.toDouble().takeIf { it.isFinite() }?.let { SkydiveCoord.Scalar(it) }
        is Map<*, *> -> {
            asDouble(raw["absolute"])?.let { SkydiveCoord.Absolute(it) }
                ?: asDouble(raw["relative"])?.let { SkydiveCoord.Relative(it) }
        }
        else -> null
    }

    private fun asDouble(raw: Any?): Double? = when (raw) {
        is Number -> raw.toDouble().takeIf { it.isFinite() }
        else -> null
    }

    private fun asLong(raw: Any?): Long? = when (raw) {
        is Long -> raw
        is Int -> raw.toLong()
        is Short -> raw.toLong()
        is Byte -> raw.toLong()
        is Number -> raw.toDouble().takeIf { it.isFinite() }?.let { Math.round(it) }
        else -> null
    }

    private fun formatCoord(coord: SkydiveCoord): String = when (coord) {
        is SkydiveCoord.Absolute -> formatNum(coord.value)
        is SkydiveCoord.Relative -> if (coord.value >= 0) "+${formatNum(coord.value)}" else formatNum(coord.value)
        is SkydiveCoord.Scalar -> formatNum(coord.value)
    }

    private fun formatOptionalPair(x: SkydiveCoord?, y: SkydiveCoord?): String = when {
        x != null && y != null -> "${formatCoord(x)}, ${formatCoord(y)}"
        x != null -> "x=${formatCoord(x)}"
        y != null -> "y=${formatCoord(y)}"
        else -> ""
    }

    private fun formatNum(v: Double): String =
        if (v.isFinite() && v == Math.rint(v) && Math.abs(v) < 1e15) v.toLong().toString() else v.toString()

    // Emits a plain decimal JSON floating-point number (never scientific notation, always with '.').
    private class PlainJsonFloat(raw: Double) : Number() {
        private val safe: Double = if (raw.isFinite()) raw else 0.0
        override fun toByte(): Byte = safe.toInt().toByte()
        override fun toDouble(): Double = safe
        override fun toFloat(): Float = safe.toFloat()
        override fun toInt(): Int = safe.toInt()
        override fun toLong(): Long = safe.toLong()
        override fun toShort(): Short = safe.toInt().toShort()
        override fun toString(): String {
            val plain = BigDecimal.valueOf(safe).toPlainString()
            return if ('.' in plain) plain else "$plain.0"
        }
    }
}
