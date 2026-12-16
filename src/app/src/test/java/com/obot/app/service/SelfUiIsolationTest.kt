package com.obot.app.service

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityWindowInfo
import com.obot.app.agent.AgentPackages
import com.obot.app.input.AndroidClipboardReader
import com.obot.app.input.AndroidClipboardWriter
import com.obot.app.input.ClipboardFocusReadResult
import com.obot.app.input.ClipboardWriter
import com.obot.app.input.MouseMenuClipboardPaster
import com.obot.app.input.NormalizedPoint
import com.obot.app.input.PasteAttemptResult
import com.obot.app.input.PasteMenuLocator
import com.obot.app.input.InputFieldSnapshot
import com.obot.app.input.NodeFieldInspector
import com.obot.app.input.PasteCallbackRegistry
import com.obot.app.input.PointerTapper
import com.obot.app.input.TextInputRouter
import com.obot.app.input.TextInputTarget
import com.obot.app.input.TransientClipboardActivity
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/** t0113：自身敏感界面脱敏、触控隔离既有护栏锁定、剪贴板敏感标记与残留清空。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SelfUiIsolationTest {

    private fun window(packageName: String, vararg nodes: ObservedNode) = ObservedWindow(
        type = AccessibilityWindowInfo.TYPE_APPLICATION,
        isActive = true,
        packageName = packageName,
        nodes = nodes.toList(),
        bounds = Rect(0, 0, 1080, 2400),
    )

    private fun editableNode(label: String, top: Int) = ObservedNode(
        label = label,
        bounds = Rect(10, top, 500, top + 100),
        clickable = false,
        editable = true,
        password = false,
    )

    private fun textNode(label: String, top: Int) = ObservedNode(
        label = label,
        bounds = Rect(10, top, 500, top + 100),
        clickable = false,
        editable = false,
        password = false,
    )

    @Test
    fun `self window editable values are masked in indexed observation`() {
        val secret = "sk-secret-value-123"
        val indexed = ObservationIndexer.buildIndexedObservation(
            windows = listOf(
                window(AgentPackages.SELF_APP, editableNode(secret, 10), textNode("API Key", 200)),
            ),
            screenWidth = 1080,
            screenHeight = 2400,
        )
        assertFalse("自身敏感页编辑值不得进入观察格式文本", indexed.formattedText.contains(secret))
        val editable = indexed.elements.single { it.editable }
        assertEquals("***", editable.label)
        assertTrue(indexed.elements.any { it.label == "API Key" })
    }

    @Test
    fun `self window editable values stay masked even when password targets allowed`() {
        val secret = "sk-secret-value-456"
        val indexed = ObservationIndexer.buildIndexedObservation(
            windows = listOf(window(AgentPackages.SELF_APP, editableNode(secret, 10))),
            screenWidth = 1080,
            screenHeight = 2400,
            allowPasswordTargets = true,
        )
        assertFalse(indexed.formattedText.contains(secret))
        assertEquals("***", indexed.elements.single { it.editable }.label)
    }

    @Test
    fun `other app editable values are not masked by self isolation`() {
        val visible = "hello world"
        val indexed = ObservationIndexer.buildIndexedObservation(
            windows = listOf(window("com.example.other", editableNode(visible, 10))),
            screenWidth = 1080,
            screenHeight = 2400,
        )
        assertEquals(visible, indexed.elements.single { it.editable }.label)
    }

    @Test
    fun `snapshot editable fields mask self window secrets`() {
        val secret = "backup-passphrase-789"
        val snapshot = buildUiSnapshot(
            windows = listOf(window(AgentPackages.SELF_APP, editableNode(secret, 10))),
            locked = false,
            secureFrame = false,
            screenWidth = 1080,
            screenHeight = 2400,
        )
        assertTrue(snapshot.editableFields.isNotEmpty())
        assertFalse(snapshot.editableFields.any { it.text.contains(secret) })
        assertEquals("***", snapshot.editableFields.single().text)
    }

    private class FakeClipboardWriter(
        private var clearResult: Boolean = true,
        private var writeSucceeds: Boolean = true,
    ) : ClipboardWriter {
        val written = mutableListOf<String>()
        var clearCalls = 0
        override fun writeAndReturnFocus(text: String): Boolean {
            written.add(text)
            return writeSucceeds
        }
        override fun clearSensitiveResidual(): Boolean {
            clearCalls++
            return clearResult
        }
    }

    private class FakePointer : PointerTapper {
        val taps = mutableListOf<Pair<Int, Int>>()
        override fun tap(x: Int, y: Int) {
            taps += x to y
        }
        override fun longPress(x: Int, y: Int, durationMs: Int) = Unit
    }

    private class FakeLocator(var point: NormalizedPoint?) : PasteMenuLocator {
        override fun findPasteButton(): NormalizedPoint? = point
    }

    private fun paster(writer: FakeClipboardWriter, locator: FakeLocator) = MouseMenuClipboardPaster(
        clipboardWriter = writer,
        pointer = FakePointer(),
        pasteMenuLocator = locator,
        inputAnchorProvider = { NormalizedPoint(500, 500) },
        sleeper = {},
        postFocusSettleMs = 0,
        imeSettleMs = 0,
        menuPollAttempts = 1,
        menuPollIntervalMs = 0,
    )

    private fun target() = TextInputTarget(point = NormalizedPoint(500, 500), ensureFocusTap = false)

    @Test
    fun `paste success clears sensitive residual`() {
        val writer = FakeClipboardWriter()
        val result = paster(writer, FakeLocator(NormalizedPoint(600, 300))).paste("paste-me", target())
        val pasted = result as PasteAttemptResult.Pasted
        assertTrue(pasted.residualCleared)
        assertEquals(1, writer.clearCalls)
    }

    @Test
    fun `paste success with clear failure reports uncleared residual`() {
        val writer = FakeClipboardWriter(clearResult = false)
        val result = paster(writer, FakeLocator(NormalizedPoint(600, 300))).paste("paste-me", target())
        val pasted = result as PasteAttemptResult.Pasted
        assertFalse(pasted.residualCleared)
        assertEquals(1, writer.clearCalls)
    }

    @Test
    fun `paste menu missing still clears sensitive residual`() {
        val writer = FakeClipboardWriter()
        val result = paster(writer, FakeLocator(null)).paste("paste-me", target())
        assertTrue(result is PasteAttemptResult.NotPasted)
        assertEquals(1, writer.clearCalls)
    }

    @Test
    fun `paste menu missing with clear failure appends residual reason`() {
        val writer = FakeClipboardWriter(clearResult = false)
        val result = paster(writer, FakeLocator(null)).paste("paste-me", target())
        val notPasted = result as PasteAttemptResult.NotPasted
        assertTrue(notPasted.reason.contains("剪贴板残留清空失败"))
        assertEquals(1, writer.clearCalls)
    }

    @Test
    fun `paste anchor disappearing after write still clears sensitive residual`() {
        val writer = FakeClipboardWriter()
        val calls = AtomicInteger(0)
        val statefulPaster = MouseMenuClipboardPaster(
            clipboardWriter = writer,
            pointer = FakePointer(),
            pasteMenuLocator = FakeLocator(NormalizedPoint(600, 300)),
            inputAnchorProvider = {
                if (calls.getAndIncrement() == 0) NormalizedPoint(500, 500) else null
            },
            sleeper = {},
            postFocusSettleMs = 0,
            imeSettleMs = 0,
            menuPollAttempts = 1,
            menuPollIntervalMs = 0,
        )
        val result = statefulPaster.paste(
            "paste-me",
            TextInputTarget(point = null, ensureFocusTap = false),
        )
        val notPasted = result as PasteAttemptResult.NotPasted
        assertEquals("无法定位目标输入框坐标", notPasted.reason)
        assertEquals(listOf("paste-me"), writer.written)
        assertEquals(1, writer.clearCalls)
    }

    @Test
    fun `write failure still attempts residual clear`() {
        val writer = FakeClipboardWriter(writeSucceeds = false)
        val result = paster(writer, FakeLocator(NormalizedPoint(600, 300))).paste("paste-me", target())
        val notPasted = result as PasteAttemptResult.NotPasted
        assertEquals("系统剪贴板写入或焦点交还失败", notPasted.reason)
        assertEquals(1, writer.clearCalls)
    }

    @Test
    fun `write failure with clear failure appends residual warning`() {
        val writer = FakeClipboardWriter(clearResult = false, writeSucceeds = false)
        val result = paster(writer, FakeLocator(NormalizedPoint(600, 300))).paste("paste-me", target())
        val notPasted = result as PasteAttemptResult.NotPasted
        assertTrue(notPasted.reason.contains("剪贴板残留清空失败"))
        assertEquals(1, writer.clearCalls)
    }

    private class FakeFieldInspector(var fieldText: String?) : NodeFieldInspector {
        override fun inspectTargetField(targetPoint: NormalizedPoint?): InputFieldSnapshot? = null
        override fun refreshAndReadback(targetPoint: NormalizedPoint?): InputFieldSnapshot? =
            fieldText?.let { InputFieldSnapshot(exists = true, text = it, isPassword = false) }
        override fun clearFocusedField(): Boolean = true
    }

    private fun routerWith(writer: FakeClipboardWriter, inspector: FakeFieldInspector) = TextInputRouter(
        pointer = FakePointer(),
        nodeWriter = null,
        imeCommitter = null,
        clipboardPaster = paster(writer, FakeLocator(NormalizedPoint(600, 300))),
        fieldInspector = inspector,
        sleeper = {},
    )

    @Test
    fun `router receipt warns when residual clear fails after paste`() {
        val writer = FakeClipboardWriter(clearResult = false)
        val router = routerWith(writer, FakeFieldInspector("paste-me"))
        val receipt = router.dispatchWithReceipt("paste-me", target())
        assertTrue(receipt.verified)
        assertTrue(
            "残留清空失败必须进回执诊断：${receipt.diagnosticNote}",
            receipt.diagnosticNote.contains("剪贴板残留清空失败"),
        )
        assertTrue(receipt.formatHonestSummary("paste-me").contains("剪贴板残留清空失败"))
    }

    @Test
    fun `router receipt has no residual warning when clear succeeds`() {
        val writer = FakeClipboardWriter(clearResult = true)
        val router = routerWith(writer, FakeFieldInspector("paste-me"))
        val receipt = router.dispatchWithReceipt("paste-me", target())
        assertTrue(receipt.verified)
        assertFalse(receipt.diagnosticNote.contains("剪贴板残留清空失败"))
        assertFalse(receipt.formatHonestSummary("paste-me").contains("剪贴板残留清空失败"))
    }

    @Test
    fun `snapshot self editable stays masked when protected fields allowed`() {
        val snapshot = buildUiSnapshot(
            windows = listOf(window(AgentPackages.SELF_APP, editableNode("sk-secret-allowed", 10))),
            locked = false,
            secureFrame = false,
            screenWidth = 1080,
            screenHeight = 2400,
            allowProtectedFields = true,
        )
        assertEquals("***", snapshot.editableFields.single().text)
    }

    @Test
    fun `android clipboard writer clears residual clip`() {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        manager.setPrimaryClip(ClipData.newPlainText("seed", "残留敏感文本"))
        val writer = AndroidClipboardWriter(app)
        assertTrue(writer.clearSensitiveResidual())
        val text = manager.primaryClip?.getItemAt(0)?.text?.toString()
        assertTrue("清空后剪贴板文本应为空，实际=$text", text.isNullOrEmpty())
    }

    @Test
    @Config(shadows = [NullReadbackClipboardShadow::class])
    fun `android clipboard writer main thread clear fails closed when readback is null`() {
        // t0160：主线程分支读回 null 按未验证 fail-closed（t0113 f0005），不得冒称已清空
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        manager.setPrimaryClip(ClipData.newPlainText("seed", "残留敏感文本"))
        assertNull(manager.primaryClip)
        val writer = AndroidClipboardWriter(app)
        assertFalse(writer.clearSensitiveResidual())
    }

    @Test
    fun `transient clipboard focused read returns existing text without mutating clip`() {
        val app = RuntimeEnvironment.getApplication()
        val manager = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        manager.setPrimaryClip(ClipData.newPlainText("seed", "已有剪贴板正文"))
        val baselineResults = TransientClipboardActivity.pendingResultCount()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit(Callable {
                AndroidClipboardReader(app, timeoutMs = 2_000L).readWithFocus()
            })
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            var started: Intent? = null
            while (started == null && System.nanoTime() < deadline) {
                started = shadowOf(app).nextStartedActivity
                if (started == null) Thread.sleep(5)
            }
            val intent = requireNotNull(started) { "应拉起瞬态剪贴板读取窗口" }
            assertEquals(
                "瞬态读取页必须以 FLAG_ACTIVITY_NO_ANIMATION 拉起",
                Intent.FLAG_ACTIVITY_NO_ANIMATION,
                intent.flags and Intent.FLAG_ACTIVITY_NO_ANIMATION,
            )
            val controller = Robolectric.buildActivity(TransientClipboardActivity::class.java, intent)
                .create()
                .resume()
            controller.get().onWindowFocusChanged(true)
            controller.destroy()
            assertEquals(
                ClipboardFocusReadResult.Read("已有剪贴板正文"),
                future.get(2, TimeUnit.SECONDS),
            )
            assertEquals("已有剪贴板正文", manager.primaryClip?.getItemAt(0)?.text?.toString())
            assertEquals(0, PasteCallbackRegistry.pendingCount())
            assertEquals(0, TransientClipboardActivity.pendingReadCount())
            assertEquals(baselineResults, TransientClipboardActivity.pendingResultCount())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `transient clipboard write marks clip sensitive on API33 plus`() {
        val app = RuntimeEnvironment.getApplication()
        val requestId = PasteCallbackRegistry.register {}
        TransientClipboardActivity.stageText(requestId, "敏感粘贴文本")
        val intent = Intent(app, TransientClipboardActivity::class.java)
            .putExtra(TransientClipboardActivity.EXTRA_REQUEST_ID, requestId)
        val controller = Robolectric.buildActivity(TransientClipboardActivity::class.java, intent)
            .create()
            .resume()
        controller.get().onWindowFocusChanged(true)
        controller.destroy()

        val manager = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = manager.primaryClip
        assertEquals("敏感粘贴文本", clip?.getItemAt(0)?.text?.toString())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val sensitive = clip?.description?.extras?.getBoolean("android.content.extra.IS_SENSITIVE", false)
            assertEquals("剪贴板写入须带敏感标记", true, sensitive)
        }
    }
}

/** t0160：读回恒 null 的 ClipboardManager 影子，构造主线程清空 fail-closed 场景。 */
@Implements(ClipboardManager::class)
class NullReadbackClipboardShadow {
    @Implementation
    fun getPrimaryClip(): ClipData? = null
}
