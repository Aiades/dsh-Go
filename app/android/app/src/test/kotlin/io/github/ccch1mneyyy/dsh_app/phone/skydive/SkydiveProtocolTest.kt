package io.github.ccch1mneyyy.dsh_app.phone.skydive

import io.github.ccch1mneyyy.dsh_app.phone.Json
import org.junit.Assert.*
import org.junit.Test
import java.io.BufferedInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.atomic.AtomicReference

class SkydiveProtocolTest {
    private val validAnswerSdp = listOf(
        "v=0",
        "o=- 1 2 IN IP4 127.0.0.1",
        "s=-",
        "t=0 0",
        "m=audio 9 UDP/TLS/RTP/SAVPF 111",
        "a=rtpmap:111 opus/48000/2",
        "m=video 9 UDP/TLS/RTP/SAVPF 102",
        "a=rtpmap:102 H264/90000",
        "m=application 9 UDP/DTLS/SCTP webrtc-datachannel",
    ).joinToString("\r\n", postfix = "\r\n")

    @Test fun credentialsToStringRedactsToken() {
        val creds = SkydiveCredentials(accessToken = "eyJhbGciOiJSUzI1NiJ9.secret.sig", accountId = "acct-12345")
        val rendered = creds.toString()
        assertFalse(rendered.contains("eyJhbGciOiJSUzI1NiJ9"))
        assertFalse(rendered.contains("secret"))
        assertTrue(rendered.contains("<redacted>"))
    }

    @Test fun modelSlugValidationAndResolution() {
        assertTrue(SkydiveHandshakeClient.isValidModelSlug("sd-fast"))
        assertTrue(SkydiveHandshakeClient.isValidModelSlug("sd-ultrafast"))
        assertTrue(SkydiveHandshakeClient.isValidModelSlug("a"))
        assertTrue(SkydiveHandshakeClient.isValidModelSlug("m" + "0".repeat(63)))
        assertFalse(SkydiveHandshakeClient.isValidModelSlug(""))
        assertFalse(SkydiveHandshakeClient.isValidModelSlug("-leading"))
        assertFalse(SkydiveHandshakeClient.isValidModelSlug("_leading"))
        assertFalse(SkydiveHandshakeClient.isValidModelSlug("SD-Fast"))
        assertFalse(SkydiveHandshakeClient.isValidModelSlug("bad slug"))
        assertFalse(SkydiveHandshakeClient.isValidModelSlug("m" + "0".repeat(64)))

        assertEquals("sd-fast", SkydiveHandshakeClient.resolveModel("default"))
        assertEquals("sd-fast", SkydiveHandshakeClient.resolveModel("fast"))
        assertEquals("sd-ultrafast", SkydiveHandshakeClient.resolveModel("ultrafast"))
        assertEquals("sd-ultrafast", SkydiveHandshakeClient.resolveModel("sd-ultrafast"))
        assertEquals("sd-custom_1", SkydiveHandshakeClient.resolveModel("default", "sd-custom_1"))
        assertThrows(IllegalArgumentException::class.java) {
            SkydiveHandshakeClient.resolveModel("default", "INVALID MODEL!")
        }
    }

    @Test fun buildHandshakeBodyNormalizesPlatformAndOmitsBlankModel() {
        val body = SkydiveHandshakeClient.buildHandshakeBody(
            offerSdp = "v=0\r\n",
            config = SkydiveSessionConfig(platform = "android", reasoningEffort = "high", model = "sd-ultrafast"),
        )
        @Suppress("UNCHECKED_CAST")
        val root = Json.parse(body) as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val session = root["session"] as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val computer = session["computer"] as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val transport = root["transport"] as Map<String, Any?>

        assertEquals("skydive", session["type"])
        assertEquals("sd-ultrafast", session["model"])
        assertEquals("macos", computer["platform"])
        assertEquals("high", computer["reasoning_effort"])
        assertEquals(mapOf("supported" to emptyList<Any>()), computer["drawing"])
        assertEquals(emptyList<Any>(), computer["previews"])
        assertEquals(mapOf("client_action_freshness" to 1L), computer["timing"])
        assertEquals("webrtc", transport["type"])
        assertEquals("v=0\r\n", transport["sdp"])

        val winNoModel = SkydiveHandshakeClient.buildHandshakeBody(
            offerSdp = "v=0\r\n",
            config = SkydiveSessionConfig(platform = "Windows", reasoningEffort = "bogus", model = "  "),
        )
        @Suppress("UNCHECKED_CAST")
        val s2 = (Json.parse(winNoModel) as Map<String, Any?>)["session"] as Map<String, Any?>
        @Suppress("UNCHECKED_CAST")
        val c2 = s2["computer"] as Map<String, Any?>
        assertFalse(s2.containsKey("model"))
        assertEquals("windows", c2["platform"])
        assertEquals("low", c2["reasoning_effort"])
    }

    @Test fun createSessionVerifiesExactHeadersAndStatusSemantics() {
        val capturedHeaders = AtomicReference<Map<String, String>>(emptyMap())
        val capturedMethod = AtomicReference<String>("")
        val statusToReturn = AtomicReference(201)
        val bodyToReturn = AtomicReference(
            Json.write(
                mapOf(
                    "session" to mapOf("id" to "sess_abc"),
                    "transport" to mapOf("sdp" to validAnswerSdp),
                ),
            ),
        )

        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val serverThread = Thread {
            while (!server.isClosed) {
                val sock = try {
                    server.accept()
                } catch (_: SocketException) {
                    break
                }
                sock.use { client ->
                    client.soTimeout = 5_000
                    val input = BufferedInputStream(client.getInputStream())
                    fun readLineCrLf(): String? {
                        val sb = StringBuilder()
                        while (true) {
                            val b = input.read()
                            if (b == -1) return if (sb.isEmpty()) null else sb.toString()
                            if (b == '\n'.code) break
                            if (b != '\r'.code) sb.append(b.toChar())
                        }
                        return sb.toString()
                    }
                    val reqLine = readLineCrLf() ?: return@use
                    capturedMethod.set(reqLine.substringBefore(' '))
                    val headers = linkedMapOf<String, String>()
                    var contentLength = 0
                    while (true) {
                        val line = readLineCrLf()
                        if (line.isNullOrEmpty()) break
                        val idx = line.indexOf(':')
                        if (idx > 0) {
                            val k = line.substring(0, idx).trim().lowercase()
                            val v = line.substring(idx + 1).trim()
                            headers[k] = v
                            if (k == "content-length") contentLength = v.toIntOrNull() ?: 0
                        }
                    }
                    capturedHeaders.set(headers)
                    var remaining = contentLength
                    val sink = ByteArray(1024)
                    while (remaining > 0) {
                        val n = input.read(sink, 0, minOf(sink.size, remaining))
                        if (n <= 0) break
                        remaining -= n
                    }
                    val code = statusToReturn.get()
                    val outBytes = bodyToReturn.get().toByteArray(Charsets.UTF_8)
                    val out = client.getOutputStream()
                    val head = "HTTP/1.1 $code OK\r\nContent-Type: application/json\r\nContent-Length: ${outBytes.size}\r\nConnection: close\r\n\r\n"
                    out.write(head.toByteArray(Charsets.US_ASCII))
                    out.write(outBytes)
                    out.flush()
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
        try {
            val url = "http://127.0.0.1:${server.localPort}/realtime/sd"
            val creds = SkydiveCredentials(accessToken = "tok-xyz", accountId = "acct-999")
            val resp = SkydiveHandshakeClient.createSession(creds, "v=0\r\n", SkydiveSessionConfig(), sdUrl = url)
            assertEquals("sess_abc", resp.sessionId)
            assertEquals(validAnswerSdp, resp.answerSdp)
            assertEquals("POST", capturedMethod.get())
            val h = capturedHeaders.get()
            assertEquals("Bearer tok-xyz", h["authorization"])
            assertEquals("acct-999", h["chatgpt-account-id"])
            assertEquals("Skydive/1.0 (macOS) SkydiveEvents/1", h["user-agent"])
            assertEquals("26.1212.21740", h["oai-client-version"])
            assertEquals("1", h["x-skydive-preview"])
            assertEquals("application/json", h["content-type"])

            // HTTP 200 is NOT accepted (only 201 Created).
            statusToReturn.set(200)
            val err200 = assertThrows(SkydiveHandshakeException.HttpError::class.java) {
                SkydiveHandshakeClient.createSession(creds, "v=0\r\n", SkydiveSessionConfig(), sdUrl = url)
            }
            assertEquals(200, err200.status)

            // HTTP 401 -> Unauthorized.
            statusToReturn.set(401)
            bodyToReturn.set("unauthorized")
            assertThrows(SkydiveHandshakeException.Unauthorized::class.java) {
                SkydiveHandshakeClient.createSession(creds, "v=0\r\n", SkydiveSessionConfig(), sdUrl = url)
            }

            // HTTP 403 -> Forbidden truncated to 300 chars.
            statusToReturn.set(403)
            bodyToReturn.set("F".repeat(450))
            val err403 = assertThrows(SkydiveHandshakeException.Forbidden::class.java) {
                SkydiveHandshakeClient.createSession(creds, "v=0\r\n", SkydiveSessionConfig(), sdUrl = url)
            }
            assertEquals(300, err403.detail.length)

            // HTTP 500 -> HttpError truncated to 500 chars.
            statusToReturn.set(500)
            bodyToReturn.set("E".repeat(700))
            val err500 = assertThrows(SkydiveHandshakeException.HttpError::class.java) {
                SkydiveHandshakeClient.createSession(creds, "v=0\r\n", SkydiveSessionConfig(), sdUrl = url)
            }
            assertEquals(500, err500.status)
            assertEquals(500, err500.body.length)

            // HTTP 201 with rejected (port 0) video section -> HttpError.
            statusToReturn.set(201)
            val rejectedVideo = "v=0\r\nm=video 0 UDP/TLS/RTP/SAVPF 102\r\na=rtpmap:102 H264/90000\r\n"
            bodyToReturn.set(
                Json.write(
                    mapOf(
                        "session" to mapOf("id" to "sess_bad"),
                        "transport" to mapOf("sdp" to rejectedVideo),
                    ),
                ),
            )
            assertThrows(SkydiveHandshakeException.HttpError::class.java) {
                SkydiveHandshakeClient.createSession(creds, "v=0\r\n", SkydiveSessionConfig(), sdUrl = url)
            }
        } finally {
            server.close()
            serverThread.join(2_000)
        }
    }

    @Test fun parseServerEventsFiltersPreviewOpsAndParsesAllCommands() {
        val raw = """
            {
              "type": "computer.commands",
              "batch_seq": 42,
              "updates": [
                {"op": "begin", "command_id": "p1", "command": {"type": "computer.click"}},
                {"op": "delta", "command_id": "p2", "command": {"type": "computer.click"}},
                {"op": "cancelled", "command_id": "p3", "command": {"type": "computer.click"}},
                {"op": "cancel", "command_id": "p4", "command": {"type": "computer.click"}},
                {"op": "unknown_op", "command_id": "p5", "command": {"type": "computer.click"}},
                {"op": "ready", "command_id": "c1", "input_video_capture_ntp_ms": 1700000000123,
                  "command": {"type": "computer.move", "x": {"absolute": 100}, "y": {"relative": -20.5}}},
                {"command_id": "c2", "command": {"type": "computer.click", "button": "left"}},
                {"op": "", "command_id": "c3", "command": {"type": "computer.scroll", "dx": 0, "dy": 320}},
                {"op": "ready", "command_id": "c4", "command": {"type": "computer.key", "name": "enter"}},
                {"op": "ready", "command_id": "c5", "command": {"type": "computer.type", "text": "你好"}},
                {"op": "ready", "command_id": "c6", "command": {"type": "computer.back"}},
                {"op": "ready", "command_id": "c7", "command": {"type": "computer.open_app", "package": "com.android.settings"}},
                {"op": "ready", "command_id": "c8", "command": {"type": "computer.click_text", "text": "电池"}},
                {"op": "ready", "command_id": "c9", "command": {"type": "computer.drawing.stroke"}},
                {"op": "ready", "command_id": "c10", "command": {"type": "computer.stop"}}
              ]
            }
        """.trimIndent()

        val event = SkydiveEvents.parseServerEvent(raw) as SkydiveServerEvent.ComputerCommands
        assertEquals(42L, event.batchSeq)
        assertEquals(10, event.updates.size)
        assertEquals(listOf("c1", "c2", "c3", "c4", "c5", "c6", "c7", "c8", "c9", "c10"), event.updates.map { it.commandId })

        assertEquals(1700000000123L, event.updates[0].inputVideoCaptureNtpMs)
        assertEquals(
            SkydiveCommand.Move(SkydiveCoord.Absolute(100.0), SkydiveCoord.Relative(-20.5)),
            event.updates[0].command,
        )
        assertEquals(SkydiveCommand.Click("left", null, null), event.updates[1].command)
        assertEquals(
            SkydiveCommand.Scroll(SkydiveCoord.Scalar(0.0), SkydiveCoord.Scalar(320.0), null, null),
            event.updates[2].command,
        )
        assertEquals(SkydiveCommand.Press("enter"), event.updates[3].command)
        assertEquals(SkydiveCommand.Text("你好"), event.updates[4].command)
        assertEquals(SkydiveCommand.Gesture("back"), event.updates[5].command)
        assertEquals(SkydiveCommand.LaunchApp("com.android.settings"), event.updates[6].command)
        assertEquals(SkydiveCommand.TapText("电池"), event.updates[7].command)
        assertEquals(SkydiveCommand.Unknown("computer.drawing.stroke"), event.updates[8].command)
        assertEquals(SkydiveCommand.Stop, event.updates[9].command)

        val created = SkydiveEvents.parseServerEvent("""{"type":"session.created","session":{"id":"s_1"}}""")
        assertEquals("s_1", (created as SkydiveServerEvent.SessionCreated).sessionId)

        val errNested = SkydiveEvents.parseServerEvent(
            """{"type":"error","error":{"code":"rate_limit_exceeded","message":"slow down"}}""",
        ) as SkydiveServerEvent.Error
        assertEquals("rate_limit_exceeded", errNested.code)
        assertEquals("slow down", errNested.message)

        val errFlat = SkydiveEvents.parseServerEvent("""{"type":"error","code":"bad","message":"oops"}""")
        assertEquals(SkydiveServerEvent.Error("bad", "oops"), errFlat)
        assertEquals(SkydiveServerEvent.Closed, SkydiveEvents.parseServerEvent("""{"type":"closed"}"""))
    }

    @Test fun buildInputTextAppendAndCommandResultsMatchWireSchema() {
        val appendJson = SkydiveEvents.buildInputTextAppend("打开设置查看电池")
        @Suppress("UNCHECKED_CAST")
        val append = Json.parse(appendJson) as Map<String, Any?>
        assertEquals("input.text.append", append["type"])
        assertTrue(Regex("^event_[0-9a-f]{32}$").matches(append["event_id"] as String))
        assertTrue(Regex("^[0-9a-f-]{36}$").matches(append["submission_id"] as String))
        assertEquals("打开设置查看电池", append["text"])
        assertEquals("typed", append["source"])

        val resJson = SkydiveEvents.buildCommandResults(
            listOf(
                SkydiveCommandResult.succeeded("cmd_ok", 1797753409734.4),
                SkydiveCommandResult.failed("cmd_bad", 1797753409800.0, "io_error"),
            ),
        )
        assertFalse(resJson.contains("batch_seq"))
        assertFalse(resJson.contains("timestamp_ms"))
        assertFalse(resJson.contains("E12"))
        assertTrue(resJson.contains("1797753409734.4"))
        assertTrue(resJson.contains("1797753409800.0"))

        @Suppress("UNCHECKED_CAST")
        val resObj = Json.parse(resJson) as Map<String, Any?>
        assertEquals("computer.command.results", resObj["type"])
        @Suppress("UNCHECKED_CAST")
        val items = resObj["results"] as List<Map<String, Any?>>
        assertEquals(2, items.size)
        assertEquals("cmd_ok", items[0]["command_id"])
        assertEquals("succeeded", items[0]["status"])
        assertFalse(items[0].containsKey("code"))
        assertEquals(1797753409734.4, (items[0]["timestamp"] as Number).toDouble(), 0.01)

        assertEquals("cmd_bad", items[1]["command_id"])
        assertEquals("failed", items[1]["status"])
        assertEquals("io_error", items[1]["code"])
        assertEquals(1797753409800.0, (items[1]["timestamp"] as Number).toDouble(), 0.01)

        assertTrue(SkydiveEvents.unixMillisDouble() > 1_700_000_000_000.0)
        assertEquals("computer.click", SkydiveEvents.commandTypeName(SkydiveCommand.Click("left", null, null)))
        assertTrue(SkydiveEvents.summarizeCommand(SkydiveCommand.Text("secret-text")).contains("len=11"))
    }

    @Test fun filterLinkLocalCandidatesDropsFe80Only() {
        val offer = listOf(
            "v=0",
            "a=candidate:1 1 udp 2122260223 192.168.1.5 50000 typ host",
            "a=candidate:2 1 udp 2122262783 fe80::1234:5678:9abc:def0 50001 typ host",
            "a=candidate:3 1 udp 2122262783 FE9F:1::2 50002 typ host",
            "a=candidate:4 1 udp 2122262783 2408:8207::1 50003 typ host",
        ).joinToString("\r\n", postfix = "\r\n")

        val filtered = SkydiveWebRtcSession.filterLinkLocalCandidates(offer)
        assertTrue(filtered.contains("192.168.1.5"))
        assertTrue(filtered.contains("2408:8207::1"))
        assertFalse(filtered.contains("fe80::"))
        assertFalse(filtered.contains("FE9F:1::2"))
    }

    @Test fun webRtcSessionListenerAndFrameStatsAliasesMatchNestedTypes() {
        val nested: SkydiveWebRtcSession.Listener = object : SkydiveWebRtcSession.Listener {
            override fun onConnectionState(state: String) = Unit
            override fun onDataChannelOpen() = Unit
            override fun onDataChannelMessage(text: String) = Unit
            override fun onDataChannelClosed() = Unit
            override fun onKeyFrameRequested() = Unit
            override fun onError(code: String, message: String) = Unit
        }
        val topLevel: Listener = object : Listener {
            override fun onConnectionState(state: String) = Unit
            override fun onDataChannelOpen() = Unit
            override fun onDataChannelMessage(text: String) = Unit
            override fun onDataChannelClosed() = Unit
            override fun onKeyFrameRequested() = Unit
            override fun onError(code: String, message: String) = Unit
        }
        val stats: FrameStats = SkydiveWebRtcSession.FrameStats(10L, 2L, 480, 1056, 15.0)
        assertNotNull(nested)
        assertNotNull(topLevel)
        assertEquals(10L, stats.framesSubmitted)
        assertEquals(2L, stats.keyFramesSubmitted)
        assertEquals(480, stats.width)
        assertEquals(1056, stats.height)
        assertEquals(15.0, stats.recentFps, 0.0)
    }
}
