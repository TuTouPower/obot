package com.obot.app.agent

import android.graphics.Rect
import com.obot.app.service.ObservedNode
import com.obot.app.service.ObservedWindow
import com.obot.app.service.ObservationIndexer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], qualifiers = "w1080dp-h2400dp-mdpi")
class HarnessStepMemoryTest {

    private fun pageObservation(
        pkg: String,
        title: String,
        items: List<String>,
    ): IndexedObservation {
        val nodes = mutableListOf(
            ObservedNode(
                label = title,
                bounds = Rect(100, 50, 700, 140),
                clickable = false,
                editable = false,
                password = false,
            ),
        )
        items.forEachIndexed { idx, label ->
            val top = 420 + idx * 240
            nodes += ObservedNode(
                label = label,
                bounds = Rect(80, top, 980, top + 160),
                clickable = true,
                editable = false,
                password = false,
            )
        }
        val win = ObservedWindow(
            type = android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION,
            isActive = true,
            packageName = pkg,
            bounds = Rect(0, 0, 1080, 2400),
            nodes = nodes,
        )
        return ObservationIndexer.buildIndexedObservation(
            windows = listOf(win),
            screenWidth = 1080,
            screenHeight = 2400,
        )
    }

    @Test
    fun `AC-001 step memory recent 5 and objective capsule`() {
        val badSubjective = StepCapsuleValidator.validate(
            capsule = "[早期历史摘要 步1..步3] 步1(美团)：启动应用成功；步2(美团)：点击条目已完成；步3(美团)：返回失败。",
            expectedStartStep = 1,
            expectedEndStep = 3,
        )
        assertFalse("含主观成功/已完成/失败词的摘要必须被机器校验拒绝", badSubjective.valid)
        assertTrue(badSubjective.violations.any { it.contains("主观") })

        val badCoords = StepCapsuleValidator.validate(
            capsule = "[早期历史摘要 步1..步2] 步1(美团)：tap(420, 680) 切入详情；步2(美团)：back 回到列表。",
            expectedStartStep = 1,
            expectedEndStep = 2,
        )
        assertFalse("残留旧坐标的摘要必须被机器校验拒绝", badCoords.valid)
        assertTrue(badCoords.violations.any { it.contains("坐标") })

        val badRange = StepCapsuleValidator.validate(
            capsule = "[早期历史摘要 步1..步2] 步1(美团)：切入详情；步3(美团)：回到列表。",
            expectedStartStep = 1,
            expectedEndStep = 3,
        )
        assertFalse("步号区间不完整的摘要必须被机器校验拒绝", badRange.valid)

        var currentPage = pageObservation("com.sankuai.meituan", "店铺列表", listOf("茶百道", "古茗", "喜茶", "霸王茶姬", "沪上阿姨"))
        var frameSeq = 0L
        val requestUserTextsByStep = mutableMapOf<Int, String>()
        val imageCountsByStep = mutableMapOf<Int, Int>()
        val observedViewsByStep = mutableMapOf<Int, ObservationView>()

        val cfg = AgentConfig(scopeMode = AgentScopeMode.DAILY, maxSteps = 12, stuckThreshold = 4)
        val toolbox = object : HarnessToolbox {
            override fun resolveTarget(target: String): TargetResolution =
                ElementTargetResolver.resolve(target, currentPage.elements)

            override fun resolveForegroundAppLabel(packageName: String): String = "美团"
        }

        val shops = listOf("茶百道", "古茗", "喜茶", "霸王茶姬", "沪上阿姨")
        val runtime = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 12, stuckThreshold = 4),
            frames = object : FrameSource {
                override fun latest(): AgentFrame {
                    frameSeq++
                    return AgentFrame(frameSeq, "IMG_STEP_$frameSeq", "dig-$frameSeq", frameSeq * 400L)
                }

                override fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame = latest()
            },
            observer = object : UiObserver {
                override fun snapshot(): UiSnapshot = UiSnapshot(foregroundPackage = "com.sankuai.meituan", allowedPackage = true)
                override fun elements(): List<String> = currentPage.elements.map { it.label }
                override fun observeIndexed(): IndexedObservation = currentPage
                override fun contentSignature(): String = currentPage.elements.joinToString("|") { it.label }
            },
            decider = object : Decider {
                override fun decide(
                    goal: String,
                    frame: AgentFrame,
                    observation: ObservationView,
                    memory: List<String>,
                    step: Int,
                ): Decision {
                    observedViewsByStep[step] = observation
                    val builtJson = JSONObject(
                        VlmRequestBuilder.build(
                            config = cfg,
                            goal = goal,
                            frame = AgentFrameView(frame.jpegBase64, frame.width, frame.height),
                            observation = observation,
                            memory = memory,
                            step = step,
                            frameSeq = frame.seq,
                        ),
                    )
                    val contentArr = builtJson.getJSONArray("messages").getJSONObject(1).getJSONArray("content")
                    requestUserTextsByStep[step] = contentArr.getJSONObject(0).getString("text")
                    var imgCount = 0
                    for (i in 0 until contentArr.length()) {
                        val item = contentArr.getJSONObject(i)
                        if (item.optString("type") == "image_url") {
                            imgCount++
                            val url = item.getJSONObject("image_url").getString("url")
                            assertTrue("仅允许附带当前最新帧，严禁回放历史截图", url.endsWith(frame.jpegBase64))
                        }
                    }
                    imageCountsByStep[step] = imgCount

                    return when {
                        step <= 10 && step % 2 == 1 -> {
                            val shop = shops[(step - 1) / 2]
                            Decision(action = AgentAction.TapElement(shop), thought = "点进$shop", frameSeq = frame.seq)
                        }
                        step <= 10 -> {
                            val idx = (step / 2) - 1
                            val shop = shops[idx]
                            Decision(
                                action = AgentAction.Back,
                                thought = "记下$shop 价格并返回",
                                frameSeq = frame.seq,
                                notes = listOf("$shop 配送费 ${idx + 1}元"),
                                progress = "${idx + 1}/5",
                            )
                        }
                        else -> Decision(
                            action = AgentAction.Finish(FinishStatus.SUCCESS, "五家核对完毕，茶百道配送费最低 1 元"),
                            reply = "五家核对完毕，茶百道配送费最低 1 元",
                            frameSeq = frame.seq,
                        )
                    }
                }
            },
            actuator = object : Actuator {
                override fun execute(action: AgentAction): ExecutionResult {
                    currentPage = when (action) {
                        is AgentAction.Tap -> pageObservation("com.sankuai.meituan", "店铺详情", listOf("满20减5", "起送 ¥15", "加入购物车"))
                        AgentAction.Back -> pageObservation("com.sankuai.meituan", "店铺列表", shops)
                        else -> currentPage
                    }
                    return ExecutionResult(true)
                }

                override fun releaseAll() = Unit
            },
            feedback = object : AgentFeedback {
                override fun notify(message: String) = Unit
            },
            stop = HardStopController(),
            toolbox = toolbox,
        )

        val result = runtime.run("逐一查看五家奶茶店配送费并返回对比")
        assertEquals(LocalAgentRuntime.STATUS_FINISHED, result.status)
        assertEquals(10, result.stepsExecuted)

        val step6Obs = observedViewsByStep.getValue(6)
        assertEquals(5, step6Obs.recentSteps.size)
        for (s in 7..10) {
            val obs = observedViewsByStep.getValue(s)
            assertEquals("第 $s 步应固定携带最近 5 步轨迹", 5, obs.recentSteps.size)
            assertEquals(s - 5, obs.recentSteps.first().step)
            assertEquals(s - 1, obs.recentSteps.last().step)
            assertNotNull("第 $s 步必须包含早期步骤客观压缩段", obs.earlyHistoryCapsule)
            val validation = StepCapsuleValidator.validate(
                capsule = obs.earlyHistoryCapsule!!,
                expectedStartStep = 1,
                expectedEndStep = s - 6,
            )
            assertTrue("第 $s 步早期压缩段必须通过机器不变量校验: ${validation.violations}", validation.valid)
            assertTrue("单步最多仅含当步 1 张截图或 0 张截图", imageCountsByStep.getValue(s) <= 1)
            val promptText = requestUserTextsByStep.getValue(s)
            assertTrue(promptText.contains("最近 5 步轨迹"))
            assertTrue(promptText.contains("早期历史摘要"))
        }

        assertEquals(5, result.noteEntries.size)
        val firstEntry = result.noteEntries.first()
        assertEquals(2, firstEntry.step)
        assertTrue("小账本来源应包含应用与页面标签: ${firstEntry.source}", firstEntry.source.contains("美团") && firstEntry.source.contains("店铺详情"))

        val context = RuntimeEnvironment.getApplication()
        val aesKey = javax.crypto.KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val cipherMap = mutableMapOf<String, ByteArray>()
        val encryptedSecrets = object : SecretStore {
            override fun read(key: String): String? = cipherMap[key]?.let { AesGcmCodec.decrypt(aesKey, it) }
            override fun write(key: String, value: String) { cipherMap[key] = AesGcmCodec.encrypt(aesKey, value) }
        }
        val store = LocalAgentStore(context, encryptedSecrets)
        store.clearRecords()
        val record = TaskRecord("rec-t059-1", "对比配送费", result.status, result.reply, result.stepsExecuted, 1_700_000_000_000L, result.notes, result.noteProgress).withNoteEntries(result.noteEntries)
        store.append(record, nowMs = 1_700_000_000_100L)
        val rawCipher = String(cipherMap.getValue(LocalAgentStore.STATE), Charsets.ISO_8859_1)
        assertFalse(rawCipher.contains("茶百道") || rawCipher.contains("店铺详情"))
        val reloaded = store.loadRecords().single()
        assertEquals(5, reloaded.noteEntries.size)
        assertEquals(2, reloaded.noteEntries.first().step)
        assertEquals(firstEntry.source, reloaded.noteEntries.first().source)
        val encryptedBackup = AgentBackup.seal(store.loadSnapshot().encode(), "Passphrase#2026".toCharArray())
        assertFalse(encryptedBackup.contains("茶百道"))
        val restoredState = AgentState.decode(AgentBackup.open(encryptedBackup, "Passphrase#2026".toCharArray()))
        assertEquals(result.noteEntries, restoredState.records.single().noteEntries)

        var oscSeq = 0L
        val stagnationWarningsSeen = mutableListOf<String>()
        val stagnantPage = pageObservation("com.sankuai.meituan", "活动弹窗页", listOf("活动规则", "说明文字", "空白区域"))
        val stagnantRuntime = LocalAgentRuntime(
            config = AgentRunConfig(maxSteps = 15, stuckThreshold = 5),
            frames = object : FrameSource {
                override fun latest(): AgentFrame {
                    oscSeq++
                    return AgentFrame(oscSeq, "Q", "osc-$oscSeq", oscSeq * 300L)
                }

                override fun waitNewerThan(seq: Long, timeoutMs: Long): AgentFrame = latest()
            },
            observer = object : UiObserver {
                override fun snapshot(): UiSnapshot = UiSnapshot(foregroundPackage = "com.sankuai.meituan", allowedPackage = true)
                override fun elements(): List<String> = stagnantPage.elements.map { it.label }
                override fun observeIndexed(): IndexedObservation = stagnantPage
            },
            decider = object : Decider {
                override fun decide(goal: String, frame: AgentFrame, observation: ObservationView, memory: List<String>, step: Int): Decision {
                    observation.stagnationWarning?.let { stagnationWarningsSeen += it }
                    return Decision(action = AgentAction.Tap(150 + step * 70, 300 + step * 40), frameSeq = frame.seq)
                }
            },
            actuator = object : Actuator {
                override fun execute(action: AgentAction): ExecutionResult = ExecutionResult(true)
                override fun releaseAll() = Unit
            },
            feedback = object : AgentFeedback {
                override fun notify(message: String) = Unit
            },
            stop = HardStopController(),
        )
        val stagResult = stagnantRuntime.run("查找不存在的隐藏优惠入口")
        assertTrue("应在达到总步数 15 前独立触发无推进告警并提前干预中止: steps=${stagResult.stepsExecuted}", stagResult.stepsExecuted < 15)
        assertTrue("模型上下文应收到无推进且小账本无新增告警", stagnationWarningsSeen.any { it.contains("小账本无新增") })
    }
}
