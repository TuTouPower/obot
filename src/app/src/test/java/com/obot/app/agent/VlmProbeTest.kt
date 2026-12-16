package com.obot.app.agent

import android.graphics.BitmapFactory
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class VlmProbeTest {
    private var server: TestHttpServer? = null

    @After
    fun tearDown() {
        server?.close()
        server = null
    }

    private fun profile(baseUrl: String) = VlmProfile(
        id = "probe",
        displayName = "探测模型",
        template = VlmTemplate.CUSTOM_OPENAI_COMPATIBLE,
        baseUrl = baseUrl,
        apiKey = "probe-key",
        model = "probe-model",
    )

    private fun chatResponse(content: String, reasoning: String? = null): String {
        val message = JSONObject().put("role", "assistant").put("content", content)
        if (reasoning != null) message.put("reasoning_content", reasoning)
        return JSONObject().put(
            "choices",
            JSONArray().put(JSONObject().put("message", message)),
        ).toString()
    }

    private fun startServer(
        code: Int = 200,
        body: String,
        delayMs: Long = 0,
    ): Pair<String, AtomicReference<RecordedRequest>> {
        val http = TestHttpServer(code, body, delayMs)
        server = http
        return http.baseUrl() to http.recorded
    }

    private fun client(readTimeoutMs: Long = 5_000) = OkHttpClient.Builder()
        .connectTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
        .callTimeout(readTimeoutMs, TimeUnit.MILLISECONDS)
        .build()

    @Test
    fun `challenge image is a random high contrast png data uri`() {
        val first = VlmProbeChallenge.random(Random(1))
        val second = VlmProbeChallenge.random(Random(2))
        val uri = first.imageDataUri()
        assertTrue(uri, uri.startsWith("data:image/png;base64,"))
        val bytes = java.util.Base64.getDecoder().decode(uri.substringAfter(","))
        assertEquals(
            listOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A),
            bytes.take(8),
        )
        val width = ((bytes[16].toInt() and 0xFF) shl 24) or ((bytes[17].toInt() and 0xFF) shl 16) or
            ((bytes[18].toInt() and 0xFF) shl 8) or (bytes[19].toInt() and 0xFF)
        val height = ((bytes[20].toInt() and 0xFF) shl 24) or ((bytes[21].toInt() and 0xFF) shl 16) or
            ((bytes[22].toInt() and 0xFF) shl 8) or (bytes[23].toInt() and 0xFF)
        assertTrue(width > 0 && height > 0)
        assertTrue(first.leftColor.name != first.rightColor.name)
        assertTrue(
            "随机挑战必须变化",
            listOf(first.leftColor.name, first.rightColor.name) != listOf(second.leftColor.name, second.rightColor.name) ||
                first.leftColor != second.leftColor ||
                first.rightColor != second.rightColor,
        )
    }

    @Test
    fun `challenge png pixels encode the declared left and right colors`() {
        val challenge = VlmProbeChallenge.random(Random(21))
        val bytes = java.util.Base64.getDecoder().decode(challenge.imageDataUri().substringAfter(","))
        val image = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
        val left = image.getPixel(8, image.height / 2)
        val right = image.getPixel(image.width - 8, image.height / 2)
        assertEquals(challenge.leftColor.red, (left shr 16) and 0xFF)
        assertEquals(challenge.leftColor.green, (left shr 8) and 0xFF)
        assertEquals(challenge.leftColor.blue, left and 0xFF)
        assertEquals(challenge.rightColor.red, (right shr 16) and 0xFF)
        assertEquals(challenge.rightColor.green, (right shr 8) and 0xFF)
        assertEquals(challenge.rightColor.blue, right and 0xFF)
    }

    @Test
    fun `probe accepts natural and english left right phrasing but rejects swapped colors`() {
        val challenge = VlmProbeChallenge.random(Random(31))
        val natural = "${challenge.leftColor.name}在左，${challenge.rightColor.name}在右"
        val (naturalBase, _) = startServer(body = chatResponse(natural))
        assertTrue(
            VlmMultimodalProbe(client = client(), random = Random(31)).probe(profile(naturalBase)).passed,
        )

        tearDown()
        val english = "left is ${challenge.leftColor.english}, right is ${challenge.rightColor.english}"
        val (englishBase, _) = startServer(body = chatResponse(english))
        assertTrue(
            VlmMultimodalProbe(client = client(), random = Random(31)).probe(profile(englishBase)).passed,
        )

        tearDown()
        val swapped = "左${challenge.rightColor.name}，右${challenge.leftColor.name}"
        val (swappedBase, _) = startServer(body = chatResponse(swapped))
        assertEquals(
            VlmProbeStatus.NON_MULTIMODAL,
            VlmMultimodalProbe(client = client(), random = Random(31)).probe(profile(swappedBase)).status,
        )
    }

    @Test
    fun `probe sends image with session headers and large token budget then passes on exact colors`() {
        val challenge = VlmProbeChallenge.random(Random(11))
        val (baseUrl, recorded) = startServer(
            body = chatResponse("左${challenge.leftColor.name}，右${challenge.rightColor.name}"),
        )
        val outcome = VlmMultimodalProbe(
            client = client(),
            sessionId = "session-fixed-11",
            random = Random(11),
        ).probe(profile(baseUrl).copy(template = VlmTemplate.OPENCODE_GO))

        assertTrue(outcome.message, outcome.passed)
        assertEquals(VlmProbeStatus.PASSED, outcome.status)
        val request = checkNotNull(recorded.get())
        assertTrue("必须携带规范应用 User-Agent", request.userAgent!!.startsWith("ObotAgent/"))
        assertEquals("session-fixed-11", request.session)
        val json = JSONObject(request.body)
        assertEquals("probe-model", json.getString("model"))
        assertTrue("max_tokens 必须 >= 1024", json.getInt("max_tokens") >= 1024)
        val content = json.getJSONArray("messages").getJSONObject(1).getJSONArray("content")
        val imageUrl = content.getJSONObject(1).getJSONObject("image_url").getString("url")
        assertTrue(imageUrl, imageUrl.startsWith("data:image/png;base64,"))
    }

    @Test
    fun `Go hy4-flash probe sends session header and reasoning effort`() {
        val challenge = VlmProbeChallenge.random(Random(11))
        val (baseUrl, recorded) = startServer(
            body = chatResponse("左${challenge.leftColor.name}，右${challenge.rightColor.name}"),
        )
        val outcome = VlmMultimodalProbe(
            client = client(),
            sessionId = "session-fixed-11",
            random = Random(11),
        ).probe(
            profile(baseUrl).copy(
                template = VlmTemplate.OPENCODE_GO,
                model = "hy4-flash",
            ),
        )
        assertTrue(outcome.message, outcome.passed)
        val request = checkNotNull(recorded.get())
        assertEquals("session-fixed-11", request.session)
        assertTrue(request.body, request.body.contains("\"reasoning_effort\":\"no_think\""))
    }

    @Test
    fun `custom profile probe sends no session header`() {
        val challenge = VlmProbeChallenge.random(Random(11))
        val (baseUrl, recorded) = startServer(
            body = chatResponse("左${challenge.leftColor.name}，右${challenge.rightColor.name}"),
        )
        val outcome = VlmMultimodalProbe(
            client = client(),
            sessionId = "session-fixed-11",
            random = Random(11),
        ).probe(profile(baseUrl))
        assertTrue(outcome.message, outcome.passed)
        val request = checkNotNull(recorded.get())
        assertEquals(null, request.session)
        assertTrue("自定义接口不得携带 reasoning_effort", !request.body.contains("reasoning_effort"))
    }

    @Test
    fun `http 200 silently dropping the image is rejected as non multimodal`() {
        val (baseUrl, _) = startServer(body = chatResponse("无图"))
        val outcome = VlmMultimodalProbe(client = client(), random = Random(3)).probe(profile(baseUrl))
        assertEquals(VlmProbeStatus.NON_MULTIMODAL, outcome.status)
        assertTrue(outcome.message.contains("不支持图片输入"))
        assertTrue(outcome.message.contains("多模态"))
    }

    @Test
    fun `wrong colours from a text only model are rejected`() {
        val challenge = VlmProbeChallenge.random(Random(5))
        val wrong = VlmProbeColor.PALETTE.first { it.name != challenge.leftColor.name && it.name != challenge.rightColor.name }
        val (baseUrl, _) = startServer(body = chatResponse("左${wrong.name}，右${wrong.name}"))
        val outcome = VlmMultimodalProbe(client = client(), random = Random(5)).probe(profile(baseUrl))
        assertEquals(VlmProbeStatus.NON_MULTIMODAL, outcome.status)
    }

    @Test
    fun `reasoning model with long thoughts but correct content passes`() {
        val challenge = VlmProbeChallenge.random(Random(13))
        val (baseUrl, _) = startServer(
            body = chatResponse(
                content = "左${challenge.leftColor.name}，右${challenge.rightColor.name}",
                reasoning = "思考".repeat(500),
            ),
        )
        val outcome = VlmMultimodalProbe(client = client(), random = Random(13)).probe(profile(baseUrl))
        assertTrue(outcome.message, outcome.passed)
    }

    @Test
    fun `authentication network and generic http failures are classified in Chinese`() {
        val (authBase, _) = startServer(code = 401, body = "{\"error\":\"bad key\"}")
        val auth = VlmMultimodalProbe(client = client(), random = Random(7)).probe(profile(authBase))
        assertEquals(VlmProbeStatus.AUTH_FAILED, auth.status)
        assertTrue(auth.message.contains("鉴权"))

        tearDown()
        val (httpBase, _) = startServer(code = 503, body = "{\"error\":\"down\"}")
        val http = VlmMultimodalProbe(client = client(), random = Random(7)).probe(profile(httpBase))
        assertEquals(VlmProbeStatus.HTTP_FAILED, http.status)
        assertTrue(http.message.contains("503"))

        tearDown()
        val (slowBase, _) = startServer(body = chatResponse("左红，右蓝"), delayMs = 600)
        val timeout = VlmMultimodalProbe(client = client(readTimeoutMs = 150), random = Random(7))
            .probe(profile(slowBase))
        assertEquals(VlmProbeStatus.NETWORK_FAILED, timeout.status)
        assertTrue(timeout.message.contains("网络") || timeout.message.contains("超时"))

        tearDown()
        val network = VlmMultimodalProbe(client = client(), random = Random(7))
            .probe(profile("http://127.0.0.1:1/v1"))
        assertEquals(VlmProbeStatus.NETWORK_FAILED, network.status)
    }

    @Test
    fun `image rejection empty and malformed responses are classified without crashing`() {
        for (code in listOf(400, 415, 422)) {
            tearDown()
            val (base, _) = startServer(code = code, body = "{\"error\":\"image_url unsupported\"}")
            val outcome = VlmMultimodalProbe(client = client(), random = Random(77)).probe(profile(base))
            assertEquals(VlmProbeStatus.NON_MULTIMODAL, outcome.status)
            assertTrue(outcome.message.contains("不支持图片输入"))
        }

        tearDown()
        val (emptyBase, _) = startServer(body = chatResponse(""))
        assertEquals(
            VlmProbeStatus.NON_MULTIMODAL,
            VlmMultimodalProbe(client = client(), random = Random(78)).probe(profile(emptyBase)).status,
        )

        tearDown()
        val (missingBase, _) = startServer(body = "{\"choices\":[]}")
        assertEquals(
            VlmProbeStatus.INVALID_RESPONSE,
            VlmMultimodalProbe(client = client(), random = Random(79)).probe(profile(missingBase)).status,
        )

        tearDown()
        val (badJsonBase, _) = startServer(body = "not-json")
        assertEquals(
            VlmProbeStatus.INVALID_RESPONSE,
            VlmMultimodalProbe(client = client(), random = Random(80)).probe(profile(badJsonBase)).status,
        )

        tearDown()
        val invalidUrl = VlmMultimodalProbe(client = client(), random = Random(81))
            .probe(profile("http://exa mple.com/v1"))
        assertEquals(VlmProbeStatus.INVALID_RESPONSE, invalidUrl.status)
        assertTrue(invalidUrl.message.contains("接口地址格式无效"))
    }

    private data class RecordedRequest(
        val body: String = "",
        val userAgent: String? = null,
        val session: String? = null,
    )
    private class TestHttpServer(
        private val code: Int,
        private val body: String,
        private val delayMs: Long,
    ) {
        private val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        val recorded = AtomicReference(RecordedRequest())
        private val worker = Thread {
            while (!socket.isClosed) {
                val connection = runCatching { socket.accept() }.getOrNull() ?: break
                connection.use { serve(it) }
            }
        }.apply {
            isDaemon = true
            start()
        }

        fun baseUrl(): String = "http://127.0.0.1:${socket.localPort}/v1"

        fun close() {
            socket.close()
            worker.join(1_000)
        }

        private fun serve(connection: Socket) {
            val input = connection.getInputStream()
            val header = StringBuilder()
            while (!header.endsWith("\r\n\r\n")) {
                val next = input.read()
                if (next < 0) break
                header.append(next.toChar())
            }
            val lines = header.toString().split("\r\n").filter { it.isNotEmpty() }
            val requestLine = lines.firstOrNull().orEmpty()
            val headers = lines.drop(1).mapNotNull { line ->
                val split = line.indexOf(':')
                if (split <= 0) null else line.substring(0, split).trim().lowercase() to line.substring(split + 1).trim()
            }.toMap()
            val length = headers["content-length"]?.toIntOrNull() ?: 0
            val payload = ByteArray(length)
            var read = 0
            while (read < length) {
                val count = input.read(payload, read, length - read)
                if (count < 0) break
                read += count
            }
            val path = requestLine.split(" ").getOrNull(1).orEmpty()
            if (path.startsWith("/v1/chat/completions")) {
                recorded.set(
                    RecordedRequest(
                        body = String(payload, 0, read, Charsets.UTF_8),
                        userAgent = headers["user-agent"],
                        session = headers["x-opencode-session"],
                    ),
                )
            }
            if (delayMs > 0) Thread.sleep(delayMs)
            val bytes = body.toByteArray(Charsets.UTF_8)
            val reason = if (code == 200) "OK" else "ERR"
            connection.getOutputStream().apply {
                write(
                    ("HTTP/1.1 $code $reason\r\nContent-Type: application/json\r\n" +
                        "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.UTF_8),
                )
                write(bytes)
                flush()
            }
        }
    }

    @Test
    fun `registered in-flight call cancellation converges probe immediately`() {
        val (baseUrl, _) = startServer(body = chatResponse("左红，右蓝"), delayMs = 5_000)
        val callRef = AtomicReference<okhttp3.Call?>()
        val outcomeRef = AtomicReference<VlmProbeOutcome?>()
        val entered = CountDownLatch(1)
        val userCancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val thread = Thread {
            entered.countDown()
            outcomeRef.set(
                VlmMultimodalProbe(client = client(readTimeoutMs = 30_000), random = Random(3))
                    .probe(profile(baseUrl), { call -> callRef.set(call) }) { userCancelled.get() },
            )
        }
        thread.start()
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (callRef.get() == null && System.nanoTime() < deadline) Thread.sleep(5)
        val call = callRef.get()
        assertTrue("探测必须先注册在途 Call", call != null)
        val startedAt = System.nanoTime()
        userCancelled.set(true)
        call!!.cancel()
        thread.join(3_000)
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
        assertTrue("取消后探测线程必须立即收敛", !thread.isAlive)
        assertTrue("收敛耗时应远小于服务端 5s 延迟，实际=${elapsedMs}ms", elapsedMs < 2_000)
        assertEquals("outcome=${outcomeRef.get()}", VlmProbeStatus.CANCELLED, outcomeRef.get()?.status)
    }

}
