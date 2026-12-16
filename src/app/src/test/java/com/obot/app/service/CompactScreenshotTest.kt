package com.obot.app.service

import com.obot.app.agent.testAgentConfig
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.obot.app.agent.AgentConfig
import com.obot.app.agent.AgentPackages
import com.obot.app.agent.AgentScopeMode
import com.obot.app.agent.InMemorySecretStore
import com.obot.app.agent.LocalAgentRuntime
import com.obot.app.agent.LocalAgentStore
import com.obot.app.agent.StandaloneAgentHost
import com.obot.app.agent.VisualContentDelta
import com.obot.app.bridge.BleHidClient
import com.obot.app.bridge.HidTransport
import com.obot.app.bridge.LinkState
import com.obot.app.executor.PointerExecutor
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [32], qualifiers = "w1080dp-h1920dp-mdpi")
class CompactScreenshotTest {

    private class ModeTransport(private val modeLine: String) : HidTransport {
        val writes = CopyOnWriteArrayList<String>()
        override fun write(line: String): String {
            writes.add(line)
            if (line.startsWith("hello")) return "ok hello"
            val id = line.substringBefore(' ')
            val cmd = line.substringAfter(' ')
            return when {
                cmd == "status" -> "$id $modeLine"
                cmd == "wake_list" -> "$id ok {\"active\":\"\",\"words\":[]}"
                else -> "$id ok"
            }
        }
        override fun writeEmergency(line: String): String = write(line)
        override fun state(): LinkState = LinkState.CONNECTED
        override fun close() = Unit
    }

    @Before
    fun setUp() {
        StandaloneAgentHost.resetForTest()
    }

    @After
    fun tearDown() {
        StandaloneAgentHost.resetForTest()
    }

    private fun drawTestBitmap(width: Int, height: Int, variantColor: Int = Color.RED): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.WHITE)
        val paint = Paint().apply { color = Color.BLUE; strokeWidth = 10f }
        canvas.drawLine(0f, 0f, width.toFloat(), height.toFloat(), paint)
        canvas.drawCircle(width / 2f, height / 2f, minOf(width, height) / 5f, paint)
        paint.color = variantColor
        canvas.drawRect(80f, 120f, 320f, 260f, paint)
        return bitmap
    }

    @Suppress("DEPRECATION")
    private fun installAppWindow(service: ObotAccessibilityService) {
        val root = AccessibilityNodeInfo.obtain().apply {
            packageName = AgentPackages.TEST_APP
            text = "中间目标"
            isClickable = true
            setBoundsInScreen(Rect(400, 400, 680, 560))
        }
        val win = AccessibilityWindowInfo.obtain()
        shadowOf(win).apply {
            setType(AccessibilityWindowInfo.TYPE_APPLICATION)
            setActive(true)
            setBoundsInScreen(Rect(0, 0, 1080, 1920))
            setRoot(root)
        }
        shadowOf(service).setWindows(listOf(win))
    }

    private fun runGoalWithCompactCapture(
        shortSidePx: Int,
        modeLine: String,
    ): Triple<List<JSONObject>, List<String>, Int> {
        val app = RuntimeEnvironment.getApplication()
        val store = LocalAgentStore(app, InMemorySecretStore())
        store.saveConfig(
            testAgentConfig(
                vlmBaseUrl = "https://vlm.example.com",
                vlmApiKey = "k",
                vlmModel = "vlm-1",
                scopeMode = AgentScopeMode.DEV_TEST,
                announceSteps = false,
                captureMaxShortSide = shortSidePx,
            )
        )
        val transport = ModeTransport(modeLine)
        val client = BleHidClient(transport).apply { connect() }
        val executor = PointerExecutor(
            client = client,
            sleeper = {},
            screenSizeProvider = { 1080 to 1920 },
            systemBleHidReadyProvider = { true },
        )
        StandaloneAgentHost.installTestPeripheral(client = client, pointer = executor)

        val requests = mutableListOf<JSONObject>()
        val actions = ArrayDeque(
            listOf(
                JSONObject().put("type", "tap").put("x", 500).put("y", 250),
                JSONObject().put("type", "finish"),
            )
        )
        StandaloneAgentHost.testVlmHttpClient = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val buf = okio.Buffer()
                chain.request().body!!.writeTo(buf)
                val reqJson = JSONObject(buf.readUtf8())
                requests += reqJson
                val userText = reqJson.getJSONArray("messages").getJSONObject(1)
                    .getJSONArray("content").getJSONObject(0).getString("text")
                val seq = Regex("帧序号：(\\d+)").find(userText)!!.groupValues[1].toLong()
                val nextAction = actions.removeFirst()
                val content = JSONObject().put("frame_seq", seq).put("action", nextAction)
                if (nextAction.getString("type") == "finish") content.put("reply", "ok")
                val body = JSONObject().put(
                    "choices",
                    JSONArray().put(
                        JSONObject().put("message", JSONObject().put("role", "assistant").put("content", content.toString()))
                    )
                ).toString()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body.toResponseBody("application/json".toMediaType()))
                    .build()
            })
            .build()

        val result = StandaloneAgentHost.runManagedGoal(
            appContext = app,
            goal = "点击目标",
            store = store,
            onStatus = {},
            notifyVoiceFollowUp = false,
        )
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, result.status)
        return Triple(requests, transport.writes.toList(), result.stepsExecuted)
    }

    @Test
    fun `short side scaler compresses large portraits and landscapes proportionally and never upscales small images`() {
        assertEquals(720 to 1600, ScreenshotScalePolicy.scaleByShortSide(1080, 2400, 720))
        assertEquals(540 to 1200, ScreenshotScalePolicy.scaleByShortSide(1080, 2400, 540))
        assertEquals(720 to 1280, ScreenshotScalePolicy.scaleByShortSide(1080, 1920, 720))
        assertEquals(1600 to 720, ScreenshotScalePolicy.scaleByShortSide(2400, 1080, 720))
        assertEquals(720 to 1560, ScreenshotScalePolicy.scaleByShortSide(1440, 3120, 720))
        assertEquals(480 to 800, ScreenshotScalePolicy.scaleByShortSide(480, 800, 720))
        assertEquals(540 to 960, ScreenshotScalePolicy.scaleByShortSide(540, 960, 720))
    }

    @Test
    fun `real bitmap encoding compresses on-demand shots strictly smaller while keeping Mac share 1600px clarity`() {
        val controller = Robolectric.buildService(ObotAccessibilityService::class.java).create()
        val service = controller.get()
        try {
            ReflectionHelpers.callInstanceMethod<Void>(service, "onServiceConnected")
            shadowOf(Looper.getMainLooper()).idle()

            val bitmap = drawTestBitmap(1080, 1920)
            val defaultOnDemand = service.encodeBitmapForOnDemand(bitmap, AgentConfig.DEFAULT_CAPTURE_SHORT_SIDE)!!
            val sample = defaultOnDemand.contentSample!!
            assertEquals(96, sample.size)
            assertTrue("内容主区采样应反映真实亮度差异而非恒定值", sample.distinct().size > 1)

            val chromeJitterBitmap = drawTestBitmap(1080, 1920).apply {
                val c = Canvas(this)
                c.drawRect(40f, 10f, 500f, 180f, Paint().apply { color = Color.BLACK })
                c.drawRect(40f, 1720f, 1040f, 1900f, Paint().apply { color = Color.DKGRAY })
            }
            val chromeJitterShot = service.encodeBitmapForOnDemand(chromeJitterBitmap, AgentConfig.DEFAULT_CAPTURE_SHORT_SIDE)!!
            assertFalse(
                "仅顶栏和底栏变化时 contentSample 不应误判实质变化",
                VisualContentDelta.hasSubstantiveChange(sample, chromeJitterShot.contentSample, "d1", "d2"),
            )
            chromeJitterBitmap.recycle()

            val scrolledContentBitmap = drawTestBitmap(1080, 1920).apply {
                val c = Canvas(this)
                c.drawRect(120f, 480f, 960f, 1480f, Paint().apply { color = Color.BLACK })
            }
            val scrolledContentShot = service.encodeBitmapForOnDemand(scrolledContentBitmap, AgentConfig.DEFAULT_CAPTURE_SHORT_SIDE)!!
            assertTrue(
                "内容主区实际变化时 VisualContentDelta 必须检出实质推进",
                VisualContentDelta.hasSubstantiveChange(sample, scrolledContentShot.contentSample, "d1", "d2"),
            )
            scrolledContentBitmap.recycle()
            val decodedDefault = BitmapFactory.decodeByteArray(defaultOnDemand.jpeg, 0, defaultOnDemand.jpeg.size)
            assertEquals(720, decodedDefault.width)
            assertEquals(1280, decodedDefault.height)
            assertEquals(1080, defaultOnDemand.screenWidth)
            assertEquals(1920, defaultOnDemand.screenHeight)
            decodedDefault.recycle()

            val compact540 = service.encodeBitmapForOnDemand(bitmap, 540)!!
            val decoded540 = BitmapFactory.decodeByteArray(compact540.jpeg, 0, compact540.jpeg.size)
            assertEquals(540, decoded540.width)
            assertEquals(960, decoded540.height)
            assertEquals(1080, compact540.screenWidth)
            assertEquals(1920, compact540.screenHeight)
            assertTrue("540px 紧凑模式体积应严格小于 720px 模式", compact540.jpeg.size < defaultOnDemand.jpeg.size)
            decoded540.recycle()

            bitmap.recycle()

            // 横屏截图同样按短边压缩
            val landscape = drawTestBitmap(1920, 1080)
            val landscape540 = service.encodeBitmapForOnDemand(landscape, 540)!!
            val decodedLand = BitmapFactory.decodeByteArray(landscape540.jpeg, 0, landscape540.jpeg.size)
            assertEquals(960, decodedLand.width)
            assertEquals(540, decodedLand.height)
            assertEquals(1920, landscape540.screenWidth)
            assertEquals(1080, landscape540.screenHeight)
            decodedLand.recycle()
            landscape.recycle()

            // 小尺寸原图不放大
            val small = Bitmap.createBitmap(480, 800, Bitmap.Config.ARGB_8888)
            val encodedSmall = service.encodeBitmapForOnDemand(small, 720)!!
            val decodedSmall = BitmapFactory.decodeByteArray(encodedSmall.jpeg, 0, encodedSmall.jpeg.size)
            assertEquals(480, decodedSmall.width)
            assertEquals(800, decodedSmall.height)
            decodedSmall.recycle()
            small.recycle()
        } finally {
            service.stopSharing()
            controller.destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test
    fun `StandaloneAgentHost wires captureMaxShortSide through OnDemandCapture to VLM request metadata and PointerExecutor without coordinate drift`() {
        val controller = Robolectric.buildService(ObotAccessibilityService::class.java).create()
        val service = controller.get()
        try {
            ReflectionHelpers.callInstanceMethod<Void>(service, "onServiceConnected")
            shadowOf(Looper.getMainLooper()).idle()
            var shotStep = 0
            service.onDemandBitmapHook = {
                shotStep++
                installAppWindow(service)
                drawTestBitmap(1080, 1920, if (shotStep % 2 == 1) Color.RED else Color.GREEN)
            }
            installAppWindow(service)

            // 1) 540px + BLE_ABS：VLM 请求 JPEG 实为 540x960，文本保留真实屏幕 1080x1920，HID 坐标无偏移
            val (req540Abs, writes540Abs, _) = runGoalWithCompactCapture(
                shortSidePx = 540,
                modeLine = "ok {\"mode\":\"ble_abs\",\"usb\":\"asleep\",\"ble\":\"ok\",\"ble_abs\":true,\"keyboard\":false,\"path_guard\":true}",
            )
            val content540 = req540Abs.first().getJSONArray("messages").getJSONObject(1).getJSONArray("content")
            val promptText540 = content540.getJSONObject(0).getString("text")
            assertTrue("VLM 上下文必须保留真实屏幕尺寸 1080x1920: $promptText540", promptText540.contains("尺寸：1080x1920"))
            val b64 = content540.getJSONObject(1).getJSONObject("image_url").getString("url").removePrefix("data:image/jpeg;base64,")
            val rawJpeg540 = android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
            val decodedVlm540 = BitmapFactory.decodeByteArray(rawJpeg540, 0, rawJpeg540.size)
            assertEquals(540, decodedVlm540.width)
            assertEquals(960, decodedVlm540.height)
            decodedVlm540.recycle()
            assertTrue("BLE_ABS 应精准发送 (500,250) -> 16384 8192", writes540Abs.any { it.endsWith("in_mode ble_abs tap 16384 8192") })

            // 2) 对比 540px vs 720px 在真实 PointerExecutor BLE_REL 下计算的屏幕相对位移序列完全一致（零偏移）
            val relModeLine = "ok {\"mode\":\"ble_rel\",\"usb\":\"asleep\",\"ble\":\"ok\",\"ble_abs\":false,\"keyboard\":false,\"path_guard\":true}"
            val (_, writes540Rel, _) = runGoalWithCompactCapture(shortSidePx = 540, modeLine = relModeLine)
            val (req720Rel, writes720Rel, _) = runGoalWithCompactCapture(shortSidePx = 720, modeLine = relModeLine)

            val content720 = req720Rel.first().getJSONArray("messages").getJSONObject(1).getJSONArray("content")
            val promptText720 = content720.getJSONObject(0).getString("text")
            assertTrue(promptText720.contains("尺寸：1080x1920"))
            val rawJpeg720 = android.util.Base64.decode(
                content720.getJSONObject(1).getJSONObject("image_url").getString("url").removePrefix("data:image/jpeg;base64,"),
                android.util.Base64.DEFAULT,
            )
            val decodedVlm720 = BitmapFactory.decodeByteArray(rawJpeg720, 0, rawJpeg720.size)
            assertEquals(720, decodedVlm720.width)
            assertEquals(1280, decodedVlm720.height)
            decodedVlm720.recycle()

            val moveCmds540 = writes540Rel.filter { it.contains("in_mode ble_rel") }.map { it.substringAfter(' ') }
            val moveCmds720 = writes720Rel.filter { it.contains("in_mode ble_rel") }.map { it.substringAfter(' ') }
            assertTrue(moveCmds540.any { it.startsWith("in_mode ble_rel move ") })
            assertEquals("540px 与 720px 缩图经 PointerExecutor 映射后的 BLE_REL 位移必须完全一致", moveCmds540, moveCmds720)
        } finally {
            service.onDemandBitmapHook = null
            service.stopSharing()
            controller.destroy()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
}
