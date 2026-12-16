package com.obot.app.input

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Rect
import android.net.Uri
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.obot.app.service.ObotAccessibilityService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.Duration
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class AndroidTextSinksTest {

    @Test
    fun `boundsToNormalizedCenter converts screen rect and rejects empty or offscreen rects`() {
        val center = boundsToNormalizedCenter(Rect(71, 582, 226, 706), 1080, 2400)
        assertEquals(NormalizedPoint(138, 268), center)

        assertNull(boundsToNormalizedCenter(Rect(0, 0, 0, 0), 1080, 2400))
        assertNull(boundsToNormalizedCenter(Rect(1200, 100, 1300, 200), 1080, 2400))
        assertNull(boundsToNormalizedCenter(Rect(10, 10, 100, 100), 0, 2400))
    }

    @Test
    fun `paste menu node matcher locates clickable popup paste button and rejects active or non-clickable nodes`() {
        val snapshots = listOf(
            WindowSnapshot(
                type = AccessibilityWindowInfo.TYPE_APPLICATION,
                isActive = true,
                bounds = Rect(0, 0, 1080, 2400),
                nodes = listOf(
                    NodeSnapshot(label = "粘贴", bounds = Rect(300, 500, 450, 600), clickable = true),
                    NodeSnapshot(label = "剪贴板", bounds = Rect(600, 500, 760, 600), clickable = true),
                ),
            ),
            WindowSnapshot(
                type = AccessibilityWindowInfo.TYPE_APPLICATION,
                isActive = false,
                bounds = Rect(26, 423, 403, 729),
                nodes = listOf(
                    NodeSnapshot(label = "粘贴", bounds = Rect(71, 582, 226, 706), clickable = true),
                ),
            ),
        )
        assertEquals(NormalizedPoint(138, 268), findPasteMenuPoint(snapshots, 1080, 2400))

        // 活跃页面内普通「粘贴/剪贴板」按钮、不可点击文本或可编辑框绝不得误判为浮窗粘贴菜单
        val falsePositives = listOf(
            WindowSnapshot(
                type = AccessibilityWindowInfo.TYPE_APPLICATION,
                isActive = true,
                bounds = Rect(0, 0, 1080, 2400),
                nodes = listOf(
                    NodeSnapshot(label = "粘贴", bounds = Rect(100, 500, 220, 600), clickable = true),
                    NodeSnapshot(label = "剪贴板", bounds = Rect(250, 500, 370, 600), clickable = true),
                ),
            ),
            WindowSnapshot(
                type = AccessibilityWindowInfo.TYPE_APPLICATION,
                isActive = false,
                bounds = Rect(26, 423, 403, 729),
                nodes = listOf(
                    NodeSnapshot(label = "粘贴", bounds = Rect(71, 582, 226, 706), clickable = false),
                    NodeSnapshot(label = "粘贴", bounds = Rect(71, 582, 226, 706), clickable = true, editable = true),
                ),
            ),
        )
        assertNull(findPasteMenuPoint(falsePositives, 1080, 2400))
    }

    @Test
    fun `page keypad detector requires numeric keypad signature and maps ordered coordinates`() {
        val digitNodes = (0..9).map { digit ->
            val col = digit % 3
            val row = digit / 3
            NodeSnapshot(
                label = digit.toString(),
                bounds = Rect(100 + col * 300, 1400 + row * 200, 300 + col * 300, 1560 + row * 200),
                clickable = true,
            )
        }
        val activeWindow = WindowSnapshot(
            type = AccessibilityWindowInfo.TYPE_APPLICATION,
            isActive = true,
            bounds = Rect(0, 0, 1080, 2400),
            nodes = digitNodes,
        )

        val coords = findPageKeypadPoints(listOf(activeWindow), "109", 1080, 2400)
        assertNotNull(coords)
        assertEquals(3, coords!!.size)
        assertEquals(boundsToNormalizedCenter(digitNodes[1].bounds, 1080, 2400), coords[0])
        assertEquals(boundsToNormalizedCenter(digitNodes[0].bounds, 1080, 2400), coords[1])
        assertEquals(boundsToNormalizedCenter(digitNodes[9].bounds, 1080, 2400), coords[2])

        assertNull(findPageKeypadPoints(listOf(activeWindow), "1a9", 1080, 2400))

        val sparseWindow = activeWindow.copy(nodes = digitNodes.take(3))
        assertNull(findPageKeypadPoints(listOf(sparseWindow), "12", 1080, 2400))
    }

    @Test
    fun `soft keyboard key matcher supports exact case and spacebar without silent uppercase folding`() {
        val imeWindow = WindowSnapshot(
            type = AccessibilityWindowInfo.TYPE_INPUT_METHOD,
            isActive = false,
            bounds = Rect(0, 1562, 1080, 2330),
            nodes = listOf(
                NodeSnapshot(label = "a", bounds = Rect(40, 1800, 140, 1920), clickable = true),
                NodeSnapshot(label = "1", bounds = Rect(40, 1620, 140, 1740), clickable = true),
                NodeSnapshot(label = "空格", bounds = Rect(300, 2140, 780, 2280), clickable = true),
            ),
        )

        val matched = findSoftKeyboardKeyPoints(listOf(imeWindow), "a 1", 1080, 2400)
        assertNotNull(matched)
        assertEquals(3, matched!!.size)
        assertEquals(boundsToNormalizedCenter(Rect(40, 1800, 140, 1920), 1080, 2400), matched[0])
        assertEquals(boundsToNormalizedCenter(Rect(300, 2140, 780, 2280), 1080, 2400), matched[1])
        assertEquals(boundsToNormalizedCenter(Rect(40, 1620, 140, 1740), 1080, 2400), matched[2])

        // 未暴露大写键时不得静默折叠为小写键
        assertNull(findSoftKeyboardKeyPoints(listOf(imeWindow), "A1", 1080, 2400))
    }

    @Test
    fun `submit locator finds page button, explicit ime action node, or visible ime geometry fallback`() {
        val pageWindow = WindowSnapshot(
            type = AccessibilityWindowInfo.TYPE_APPLICATION,
            isActive = true,
            bounds = Rect(0, 0, 1080, 2400),
            nodes = listOf(
                NodeSnapshot(label = "提交网页表单", bounds = Rect(177, 845, 900, 980), clickable = true),
            ),
        )
        assertEquals(
            boundsToNormalizedCenter(Rect(177, 845, 900, 980), 1080, 2400),
            findPageSubmitButtonPoint(listOf(pageWindow), 1080, 2400),
        )

        val imeExplicitNode = WindowSnapshot(
            type = AccessibilityWindowInfo.TYPE_INPUT_METHOD,
            isActive = false,
            bounds = Rect(0, 1562, 1080, 2330),
            nodes = listOf(
                NodeSnapshot(label = "搜索", bounds = Rect(860, 2100, 1040, 2260), clickable = true),
            ),
        )
        assertEquals(
            boundsToNormalizedCenter(Rect(860, 2100, 1040, 2260), 1080, 2400),
            findSoftKeyboardActionKeyPoint(listOf(imeExplicitNode), 1080, 2400),
        )

        val imeSelfDrawn = imeExplicitNode.copy(nodes = emptyList())
        val imeAction = findSoftKeyboardActionKeyPoint(listOf(imeSelfDrawn), 1080, 2400)
        assertNotNull(imeAction)
        assertTrue("动作键应在右下角区域 x>=800", imeAction!!.x >= 800)
        assertTrue("动作键应在软键盘底部区域 y>=850", imeAction.y >= 850)

        assertNull(findSoftKeyboardActionKeyPoint(listOf(pageWindow), 1080, 2400))
    }

    @Test
    fun `node writer scans focused edit text inside a webview container fallback`() {
        val controller = Robolectric.buildService(ObotAccessibilityService::class.java).create()
        val service = controller.get()
        try {
            val container = AccessibilityNodeInfo.obtain().apply {
                packageName = "com.obot.testapp"
                isFocused = true
                setBoundsInScreen(Rect(40, 120, 1040, 1500))
            }
            val input = AccessibilityNodeInfo.obtain().apply {
                packageName = "com.obot.testapp"
                className = "android.widget.EditText"
                isEditable = true
                isFocused = true
                isEnabled = true
                setBoundsInScreen(Rect(100, 600, 900, 720))
            }
            shadowOf(container).addChild(input)
            val window = AccessibilityWindowInfo.obtain()
            shadowOf(window).apply {
                setType(AccessibilityWindowInfo.TYPE_APPLICATION)
                setActive(true)
                setRoot(container)
            }
            shadowOf(service).setWindows(listOf(window))

            val writer = AccessibilityNodeTextWriter(
                serviceProvider = { service },
                screenSizeProvider = { 1000 to 1000 },
            )
            assertTrue("外层 WebView 容器不可编辑时应回退扫描到聚焦 EditText", writer.available())
            assertEquals(NormalizedPoint(500, 660), writer.focusedInputCenter())

            // 负例：仅有不可编辑聚焦容器时不得把容器当成输入框
            val bareContainer = AccessibilityNodeInfo.obtain().apply {
                packageName = "com.obot.testapp"
                isFocused = true
                setBoundsInScreen(Rect(40, 120, 1040, 1500))
            }
            val containerOnlyWindow = AccessibilityWindowInfo.obtain()
            shadowOf(containerOnlyWindow).apply {
                setType(AccessibilityWindowInfo.TYPE_APPLICATION)
                setActive(true)
                setRoot(bareContainer)
            }
            shadowOf(service).setWindows(listOf(containerOnlyWindow))
            val containerOnlyWriter = AccessibilityNodeTextWriter(
                serviceProvider = { service },
                screenSizeProvider = { 1000 to 1000 },
            )
            assertFalse("仅有不可编辑聚焦容器时 writer 必须不可用", containerOnlyWriter.available())
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `field inspector reads edit text inside a webview container fallback`() {
        val controller = Robolectric.buildService(ObotAccessibilityService::class.java).create()
        val service = controller.get()
        try {
            val container = AccessibilityNodeInfo.obtain().apply {
                packageName = "com.obot.testapp"
                isFocused = true
                setBoundsInScreen(Rect(40, 120, 1040, 1500))
            }
            val input = AccessibilityNodeInfo.obtain().apply {
                packageName = "com.obot.testapp"
                className = "android.widget.EditText"
                text = "北京"
                isEditable = true
                isFocused = true
                isEnabled = true
                setBoundsInScreen(Rect(100, 600, 900, 720))
            }
            shadowOf(container).addChild(input)
            val window = AccessibilityWindowInfo.obtain()
            shadowOf(window).apply {
                setType(AccessibilityWindowInfo.TYPE_APPLICATION)
                setActive(true)
                setRoot(container)
            }
            shadowOf(service).setWindows(listOf(window))

            val inspector = AccessibilityNodeFieldInspector(serviceProvider = { service })
            val snapshot = inspector.inspectTargetField()
            assertEquals("北京", snapshot?.text)
            assertTrue(snapshot?.focused == true)
            assertEquals("北京", inspector.refreshAndReadback()?.text)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun `field inspector gates password readback and clearing on the runtime policy`() {
        val controller = Robolectric.buildService(ObotAccessibilityService::class.java).create()
        val service = controller.get()
        try {
            val container = AccessibilityNodeInfo.obtain().apply {
                packageName = "com.obot.testapp"
                isFocused = true
                setBoundsInScreen(Rect(40, 120, 1040, 1500))
            }
            val input = AccessibilityNodeInfo.obtain().apply {
                packageName = "com.obot.testapp"
                className = "android.widget.EditText"
                text = "••••••"
                isEditable = true
                isFocused = true
                isEnabled = true
                setBoundsInScreen(Rect(100, 600, 900, 720))
            }
            markAsPasswordNode(input)
            shadowOf(container).addChild(input)
            val window = AccessibilityWindowInfo.obtain()
            shadowOf(window).apply {
                setType(AccessibilityWindowInfo.TYPE_APPLICATION)
                setActive(true)
                setRoot(container)
            }
            shadowOf(service).setWindows(listOf(window))

            var clearedText: CharSequence? = "未派发"
            shadowOf(input).setOnPerformActionListener { action, arguments ->
                if (action == AccessibilityNodeInfo.ACTION_SET_TEXT) {
                    clearedText = arguments.getCharSequence(
                        AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    )
                    true
                } else {
                    false
                }
            }

            // 风险拦截开启（默认 false 策略）：禁止明文回读，也禁止清空密码框。
            val guarded = AccessibilityNodeFieldInspector(serviceProvider = { service })
            val guardedSnapshot = requireNotNull(guarded.inspectTargetField())
            assertTrue(guardedSnapshot.isPassword)
            assertNull("风险拦截开启时密码框不得明文回读", guardedSnapshot.text)
            assertFalse("风险拦截开启时密码框不得被清空", guarded.clearFocusedField())
            assertEquals("未派发", clearedText)

            // 风险拦截关闭：允许回读掩码原文，允许派发 ACTION_SET_TEXT 清空。
            val opened = AccessibilityNodeFieldInspector(
                serviceProvider = { service },
                passwordFieldsAllowed = { true },
            )
            assertEquals("••••••", opened.refreshAndReadback()?.text)
            assertTrue(opened.clearFocusedField())
            assertEquals("", clearedText?.toString())
        } finally {
            controller.destroy()
        }
    }

    /** 真实 `AccessibilityNodeInfo.isPassword` 由 framework 位属性驱动，Robolectric 无 setter。 */
    private fun markAsPasswordNode(node: AccessibilityNodeInfo) {
        val field = AccessibilityNodeInfo::class.java.getDeclaredField("mBooleanProperties")
        field.isAccessible = true
        field.setInt(node, field.getInt(node) or 0x00000100)
    }

    @Test
    fun `transient clipboard activity writes clip on focus and writer cleans up on timeout`() {
        val app = RuntimeEnvironment.getApplication()
        var callbackFired = false
        val requestId = PasteCallbackRegistry.register { callbackFired = true }
        TransientClipboardActivity.stageText(requestId, "剪贴板测试123")

        val intent = Intent(app, TransientClipboardActivity::class.java)
            .putExtra(TransientClipboardActivity.EXTRA_REQUEST_ID, requestId)
        val controller = Robolectric.buildActivity(TransientClipboardActivity::class.java, intent)
            .create()
            .resume()
        controller.get().onWindowFocusChanged(true)
        assertTrue(controller.get().isFinishing)
        controller.destroy()

        assertTrue(callbackFired)
        assertTrue(TransientClipboardActivity.consumeResult(requestId))
        val clipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        assertEquals("剪贴板测试123", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        assertEquals(0, TransientClipboardActivity.pendingStagedCount())
        assertEquals(0, TransientClipboardActivity.pendingResultCount())

        // 超时路径应清理回调与暂存表，不留泄漏
        val executor = Executors.newSingleThreadExecutor()
        try {
            val writer = AndroidClipboardWriter(app, timeoutMs = 20L)
            val result = executor.submit(Callable { writer.writeAndReturnFocus("timeout-test") }).get()
            assertFalse(result)
            assertEquals(0, PasteCallbackRegistry.pendingCount())
            assertEquals(0, TransientClipboardActivity.pendingStagedCount())
            assertEquals(0, TransientClipboardActivity.pendingResultCount())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `transient clipboard activity commits via unfocused fallback after delay`() {
        // t0160：仅 create/resume 不触发窗口焦点，推进 looper 时钟越过 150ms fallback 后提交落盘
        val app = RuntimeEnvironment.getApplication()
        var callbackFired = false
        val requestId = PasteCallbackRegistry.register { callbackFired = true }
        TransientClipboardActivity.stageText(requestId, "fallback落盘文本")

        val intent = Intent(app, TransientClipboardActivity::class.java)
            .putExtra(TransientClipboardActivity.EXTRA_REQUEST_ID, requestId)
        val controller = Robolectric.buildActivity(TransientClipboardActivity::class.java, intent)
            .create()
            .start()
            .visible()
            .resume()
        assertFalse("未聚焦前不应已提交（区分焦点路径与 fallback 路径）", controller.get().isFinishing)
        // 钉住 150ms 时窗：未达延迟不提交，越过后 fallback 提交（防焦点路径假绿）
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(149))
        assertFalse("fallback 延迟未达不应提交", controller.get().isFinishing)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2))
        assertTrue(controller.get().isFinishing)
        controller.destroy()

        assertTrue(callbackFired)
        assertTrue(TransientClipboardActivity.consumeResult(requestId))
        val clipboard = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        assertEquals("fallback落盘文本", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
        assertEquals(0, TransientClipboardActivity.pendingStagedCount())
        assertEquals(0, TransientClipboardActivity.pendingResultCount())
    }

    @Test
    fun `focused clipboard read returns text empty and non text honestly`() {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val executor = Executors.newSingleThreadExecutor()
        try {
            manager.setPrimaryClip(ClipData.newPlainText("seed", "后台剪贴板内容"))
            val textFuture = executor.submit(Callable {
                AndroidClipboardReader(app, timeoutMs = 2_000L).readWithFocus()
            })
            val textIntent = awaitStartedClipboardActivity(app)
            val textController = Robolectric.buildActivity(TransientClipboardActivity::class.java, textIntent)
                .create()
                .resume()
            textController.get().onWindowFocusChanged(true)
            assertTrue("获焦读取完成后应无动画关闭交还焦点", textController.get().isFinishing)
            textController.destroy()
            assertEquals(ClipboardFocusReadResult.Read("后台剪贴板内容"), textFuture.get(2, TimeUnit.SECONDS))
            assertEquals(0, PasteCallbackRegistry.pendingCount())
            assertEquals(0, TransientClipboardActivity.pendingReadCount())
            assertEquals(0, TransientClipboardActivity.pendingResultCount())

            // 真为空：获焦读取必须如实返回 Read(null)，不是超时/失败。
            manager.clearPrimaryClip()
            val emptyFuture = executor.submit(Callable {
                AndroidClipboardReader(app, timeoutMs = 2_000L).readWithFocus()
            })
            val emptyIntent = awaitStartedClipboardActivity(app)
            val emptyController = Robolectric.buildActivity(TransientClipboardActivity::class.java, emptyIntent)
                .create()
                .resume()
            emptyController.get().onWindowFocusChanged(true)
            emptyController.destroy()
            assertEquals(ClipboardFocusReadResult.Read(null), emptyFuture.get(2, TimeUnit.SECONDS))

            // 非纯文本同样只能表示为 Read(null)，且不能伪装成读取失败。
            manager.setPrimaryClip(
                ClipData.newUri(app.contentResolver, "image", Uri.parse("content://obot.test/image/1")),
            )
            val nonTextFuture = executor.submit(Callable {
                AndroidClipboardReader(app, timeoutMs = 2_000L).readWithFocus()
            })
            val nonTextIntent = awaitStartedClipboardActivity(app)
            val nonTextController = Robolectric.buildActivity(TransientClipboardActivity::class.java, nonTextIntent)
                .create()
                .resume()
            nonTextController.get().onWindowFocusChanged(true)
            nonTextController.destroy()
            assertEquals(ClipboardFocusReadResult.Read(null), nonTextFuture.get(2, TimeUnit.SECONDS))
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `clipboard read without focus never falls back and timeout cleans late windows`() {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        manager.setPrimaryClip(ClipData.newPlainText("seed", "未获焦不得读取"))
        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit(Callable {
                AndroidClipboardReader(app, timeoutMs = 300L).readWithFocus()
            })
            val intent = awaitStartedClipboardActivity(app)
            val controller = Robolectric.buildActivity(TransientClipboardActivity::class.java, intent)
                .create()
                .resume()
            // 读取绝不允许像写入那样在未获焦时 fallback 提交：超过旧 150ms 延迟仍未结束。
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200))
            assertFalse("读取未获焦不得 fallback 结束", controller.get().isFinishing)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (!controller.get().isFinishing && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            assertTrue("超时清理后已拉起窗口必须关闭", controller.get().isFinishing)
            assertFalse("清理须等待窗口 onDestroy 交还焦点才返回", future.isDone)
            controller.destroy()
            assertEquals(ClipboardFocusReadResult.TimedOut, future.get(2, TimeUnit.SECONDS))
            assertEquals(0, PasteCallbackRegistry.pendingCount())
            assertEquals(0, TransientClipboardActivity.pendingReadCount())
            assertEquals(0, TransientClipboardActivity.pendingResultCount())

            // 迟到窗口（超时后才启动）须立即静默关闭，不读取不残留状态。
            val lateController = Robolectric.buildActivity(TransientClipboardActivity::class.java, intent)
                .create()
                .resume()
            assertTrue("迟到读取窗口必须立即关闭", lateController.get().isFinishing)
            lateController.get().onWindowFocusChanged(true)
            lateController.destroy()
            assertEquals(0, PasteCallbackRegistry.pendingCount())
            assertEquals(0, TransientClipboardActivity.pendingReadCount())
            assertEquals(0, TransientClipboardActivity.pendingResultCount())
            assertNull(TransientClipboardActivity.consumeReadResult(intent.getIntExtra(TransientClipboardActivity.EXTRA_REQUEST_ID, 0)))
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `interrupted clipboard read restores interrupt and cleans pending state`() {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        manager.setPrimaryClip(ClipData.newPlainText("seed", "中断不得泄漏明文"))
        val result = AtomicReference<ClipboardFocusReadResult?>()
        val interruptPreserved = AtomicBoolean(false)
        val worker = Thread {
            try {
                result.set(AndroidClipboardReader(app, timeoutMs = 5_000L).readWithFocus())
            } finally {
                interruptPreserved.set(Thread.currentThread().isInterrupted)
            }
        }
        worker.start()
        try {
            val intent = awaitStartedClipboardActivity(app)
            val controller = Robolectric.buildActivity(TransientClipboardActivity::class.java, intent)
                .create()
                .resume()
            worker.interrupt()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (!controller.get().isFinishing && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            assertTrue("中断清理应调度关闭瞬态窗口", controller.get().isFinishing)
            assertTrue("中断清理也须等待窗口 onDestroy 才退出", worker.isAlive)
            controller.destroy()
            worker.join(2_000)
            assertFalse("读取线程应响应中断退出", worker.isAlive)
            assertTrue("中断标志必须在返回前恢复", interruptPreserved.get())
            assertEquals(ClipboardFocusReadResult.Failed("读取已中断"), result.get())
            assertEquals(0, PasteCallbackRegistry.pendingCount())
            assertEquals(0, TransientClipboardActivity.pendingReadCount())
            assertEquals(0, TransientClipboardActivity.pendingResultCount())

            // 迟到窗口获焦也不得读取明文或残留结果。
            val lateController = Robolectric.buildActivity(TransientClipboardActivity::class.java, intent)
                .create()
                .resume()
            assertTrue("中断清理后迟到窗口必须立即关闭", lateController.get().isFinishing)
            lateController.get().onWindowFocusChanged(true)
            lateController.destroy()
            assertEquals(0, PasteCallbackRegistry.pendingCount())
            assertEquals(0, TransientClipboardActivity.pendingReadCount())
            assertEquals(0, TransientClipboardActivity.pendingResultCount())
            assertNull(TransientClipboardActivity.consumeReadResult(intent.getIntExtra(TransientClipboardActivity.EXTRA_REQUEST_ID, 0)))
        } finally {
            worker.interrupt()
        }
    }

    @Test
    fun `focused clipboard read reports failure when text uri cannot open`() {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val badClip = ClipData(
            android.content.ClipDescription("text", arrayOf(android.content.ClipDescription.MIMETYPE_TEXT_PLAIN)),
            ClipData.Item(Uri.parse("content://obot.test/unreadable-text")),
        )
        manager.setPrimaryClip(badClip)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit(Callable {
                AndroidClipboardReader(app, timeoutMs = 2_000L).readWithFocus()
            })
            val intent = awaitStartedClipboardActivity(app)
            val controller = Robolectric.buildActivity(TransientClipboardActivity::class.java, intent)
                .create()
                .resume()
            controller.get().onWindowFocusChanged(true)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (!controller.get().isFinishing && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            assertTrue("URI 读取完成后应关闭瞬态窗口", controller.get().isFinishing)
            controller.destroy()
            val result = future.get(2, TimeUnit.SECONDS)
            assertTrue("URI 读取失败不得伪装为空剪贴板", result is ClipboardFocusReadResult.Failed)
            assertTrue((result as ClipboardFocusReadResult.Failed).reason.contains("读取剪贴板失败"))
            assertEquals(0, PasteCallbackRegistry.pendingCount())
            assertEquals(0, TransientClipboardActivity.pendingReadCount())
            assertEquals(0, TransientClipboardActivity.pendingResultCount())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `hard stop aborts real clipboard reader and waits for transient window destroy`() {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        manager.setPrimaryClip(ClipData.newPlainText("seed", "急停不得残留读取"))
        val stop = com.obot.app.agent.HardStopController()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit(Callable {
                AndroidClipboardReader(app, timeoutMs = 5_000L).readWithFocus(stop)
            })
            val intent = awaitStartedClipboardActivity(app)
            val controller = Robolectric.buildActivity(TransientClipboardActivity::class.java, intent)
                .create()
                .resume()
            stop.trigger()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (!controller.get().isFinishing && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            assertTrue("急停取消应调度关闭瞬态窗口", controller.get().isFinishing)
            assertFalse("急停中止须等待窗口 onDestroy 交还焦点", future.isDone)
            controller.destroy()
            assertEquals(ClipboardFocusReadResult.Failed("已停止"), future.get(2, TimeUnit.SECONDS))
            assertEquals(0, PasteCallbackRegistry.pendingCount())
            assertEquals(0, TransientClipboardActivity.pendingReadCount())
            assertEquals(0, TransientClipboardActivity.pendingResultCount())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `clipboard uri read canceled by timeout closes blocking stream and discards result`() {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val uri = Uri.parse("content://obot.test/slow-text")
        val blocking = BlockingClipboardInputStream()
        shadowOf(app.contentResolver).registerInputStream(uri, blocking)
        val clip = ClipData(
            android.content.ClipDescription("text", arrayOf(android.content.ClipDescription.MIMETYPE_TEXT_PLAIN)),
            ClipData.Item(uri),
        )
        manager.setPrimaryClip(clip)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit(Callable {
                AndroidClipboardReader(app, timeoutMs = 500L).readWithFocus()
            })
            val intent = awaitStartedClipboardActivity(app)
            val controller = Robolectric.buildActivity(TransientClipboardActivity::class.java, intent)
                .create()
                .resume()
            controller.get().onWindowFocusChanged(true)
            assertTrue("URI 后台读取应已打开输入流", blocking.opened.await(2, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (!controller.get().isFinishing && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            assertTrue("超时应取消关闭瞬态窗口", controller.get().isFinishing)
            assertTrue("超时取消必须关闭阻塞中的 URI 输入流", blocking.closed.get())
            controller.destroy()
            assertEquals(ClipboardFocusReadResult.TimedOut, future.get(2, TimeUnit.SECONDS))
            assertEquals(0, PasteCallbackRegistry.pendingCount())
            assertEquals(0, TransientClipboardActivity.pendingReadCount())
            assertEquals(0, TransientClipboardActivity.pendingResultCount())
            assertNull(
                TransientClipboardActivity.consumeReadResult(
                    intent.getIntExtra(TransientClipboardActivity.EXTRA_REQUEST_ID, 0),
                ),
            )
        } finally {
            executor.shutdownNow()
        }
    }

    private class BlockingClipboardInputStream : java.io.InputStream() {
        val opened = CountDownLatch(1)
        private val closedLatch = CountDownLatch(1)
        val closed = AtomicBoolean(false)

        override fun read(): Int {
            opened.countDown()
            closedLatch.await(5, TimeUnit.SECONDS)
            throw java.io.IOException("stream closed")
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int = read()

        override fun close() {
            closed.set(true)
            closedLatch.countDown()
        }
    }

    @Test
    fun `clipboard read reports failure when system blocks transient launch`() {
        val app = RuntimeEnvironment.getApplication()
        val blocked = object : ContextWrapper(app) {
            override fun startActivity(intent: Intent) {
                throw SecurityException("background activity launch blocked")
            }
        }
        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit(Callable {
                AndroidClipboardReader(blocked, timeoutMs = 200L).readWithFocus()
            })
            val result = future.get(2, TimeUnit.SECONDS)
            assertTrue("系统拦截不得伪装为空剪贴板", result is ClipboardFocusReadResult.Failed)
            assertTrue((result as ClipboardFocusReadResult.Failed).reason.contains("无法拉起"))
            assertEquals(0, PasteCallbackRegistry.pendingCount())
            assertEquals(0, TransientClipboardActivity.pendingReadCount())
            assertEquals(0, TransientClipboardActivity.pendingResultCount())
        } finally {
            executor.shutdownNow()
        }
    }

    private fun awaitStartedClipboardActivity(app: Application): Intent {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < deadline) {
            shadowOf(app).nextStartedActivity?.let { intent ->
                assertEquals(
                    "瞬态读取页必须以 FLAG_ACTIVITY_NO_ANIMATION 拉起",
                    Intent.FLAG_ACTIVITY_NO_ANIMATION,
                    intent.flags and Intent.FLAG_ACTIVITY_NO_ANIMATION,
                )
                return intent
            }
            Thread.sleep(5)
        }
        throw AssertionError("未发起瞬态剪贴板读取 Intent")
    }

    @Test
    fun `accessibility config enables interactive windows while strictly forbidding gestures`() {
        val configFile = File("src/main/res/xml/accessibility_service_config.xml")
        assertTrue("应存在无障碍配置文件", configFile.exists())
        val xml = configFile.readText()
        assertTrue("需启用窗口内容读取以定位粘贴浮窗", xml.contains("android:canRetrieveWindowContent=\"true\""))
        assertTrue("需启用跨交互窗口读取标志", xml.contains("flagRetrieveInteractiveWindows"))
        assertFalse("严禁声明无障碍手势权限", xml.contains("canPerformGestures"))
    }

    @Test
    fun `transient clipboard activity isolates task stack and disables window animation`() {
        val app = RuntimeEnvironment.getApplication()
        val info = app.packageManager.getActivityInfo(
            ComponentName(app, TransientClipboardActivity::class.java),
            0,
        )
        assertEquals("瞬态剪贴板页不得复用主任务栈", "", info.taskAffinity.orEmpty())
        assertEquals(
            "瞬态剪贴板页须以 singleInstance 独占任务栈，避免拉起 MainActivity/AgentSettingsActivity",
            ActivityInfo.LAUNCH_SINGLE_INSTANCE,
            info.launchMode,
        )
        assertTrue(
            "瞬态剪贴板页须声明 excludeFromRecents",
            (info.flags and ActivityInfo.FLAG_EXCLUDE_FROM_RECENTS) != 0,
        )
        assertTrue(
            "瞬态剪贴板页须声明 noHistory",
            (info.flags and ActivityInfo.FLAG_NO_HISTORY) != 0,
        )

        val executor = Executors.newSingleThreadExecutor()
        try {
            val writer = AndroidClipboardWriter(app, timeoutMs = 20L)
            executor.submit(Callable { writer.writeAndReturnFocus("isolate-check") }).get()
            val started = Shadows.shadowOf(app).nextStartedActivity
            assertNotNull("应发起 TransientClipboardActivity 启动 Intent", started)
            assertTrue(
                "应携带 FLAG_ACTIVITY_NEW_TASK",
                (started.flags and Intent.FLAG_ACTIVITY_NEW_TASK) != 0,
            )
            assertTrue(
                "应携带 FLAG_ACTIVITY_NO_ANIMATION 避免闪烁切换",
                (started.flags and Intent.FLAG_ACTIVITY_NO_ANIMATION) != 0,
            )
        } finally {
            executor.shutdownNow()
        }
    }
}
