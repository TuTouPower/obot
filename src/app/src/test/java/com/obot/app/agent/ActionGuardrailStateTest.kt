package com.obot.app.agent

import org.junit.Assert.assertTrue
import org.junit.Test

class ActionGuardrailStateTest {
    @Test
    fun `unconfirmed input recovers on matching readback or a named list selection`() {
        val chooseStation = AgentAction.Tap(200, 450)
        val submit = AgentAction.Tap(850, 800)
        val stale = UiSnapshot(
            foregroundPackage = "com.obot.testapp",
            allowedPackage = true,
            editableFields = listOf(EditableFieldState("旧站点", focused = true)),
            clickableTargets = listOf(
                ClickableTarget("北京站", NormalizedRect(100, 400, 300, 500)),
                ClickableTarget("提交", NormalizedRect(800, 750, 900, 850)),
            ),
        )
        val missed = ExecutionResult(ok = true, reason = "回读未确认", textCommitted = false)
        val delayedGuard = ActionGuardrailState()
        delayedGuard.recordExecuted(AgentAction.Type("北京"), missed, stale)
        assertTrue(delayedGuard.evaluateBeforeExecute(submit, stale, originalGoal = "发送消息给对方") is GuardOutcome.BlockRecoverable)
        val landed = stale.copy(editableFields = listOf(EditableFieldState("北京", focused = true)))
        assertTrue(delayedGuard.evaluateBeforeExecute(submit, landed, originalGoal = "发送消息给对方") is GuardOutcome.Allow)

        val selectionGuard = ActionGuardrailState()
        selectionGuard.recordExecuted(AgentAction.Type("北京"), missed, stale)
        assertTrue(selectionGuard.evaluateBeforeExecute(chooseStation, stale) is GuardOutcome.Allow)
        selectionGuard.recordExecuted(chooseStation, ExecutionResult(ok = true), stale)
        assertTrue(selectionGuard.evaluateBeforeExecute(submit, stale.copy(editableFields = emptyList()), originalGoal = "发送消息给对方") is GuardOutcome.Allow)

        val focusShiftGuard = ActionGuardrailState()
        focusShiftGuard.recordExecuted(AgentAction.Type("北京"), missed, stale)
        val focusShifted = stale.copy(
            editableFields = listOf(
                EditableFieldState("北京", focused = false),
                EditableFieldState("", focused = true),
            ),
        )
        focusShiftGuard.recordExecuted(AgentAction.Tap(500, 150), ExecutionResult(ok = true), focusShifted)
        assertTrue(
            "目标文本已落在前序输入框、改点焦点后提交不得误拦",
            focusShiftGuard.evaluateBeforeExecute(submit, focusShifted, originalGoal = "发送消息给对方") is GuardOutcome.Allow,
        )
    }

    @Test
    fun `failed type landed then tapping a labeled non-submit target releases submit, unlanded tap reconciles stale attempt`() {
        val chooseStation = AgentAction.Tap(200, 450)
        val submit = AgentAction.Tap(850, 800)
        val targets = listOf(
            ClickableTarget("北京站", NormalizedRect(100, 400, 300, 500)),
            ClickableTarget("提交", NormalizedRect(800, 750, 900, 850)),
        )
        val missed = ExecutionResult(ok = true, reason = "回读未确认", textCommitted = false)

        // 已落地：失败 Type 的文本已落在非聚焦框「北京」，焦点随后切到空白框；改点带标签的「北京站」
        // 后 lastSubmittedTarget 保持为空，reconcile 不得因切换非提交路径而核销已落地状态，
        // 发送前必须凭 typeTextLanded 放行；若删去 !typeTextLanded 门槛，本例将误拦为空框。
        val landedGuard = ActionGuardrailState()
        val landedSnap = UiSnapshot(
            foregroundPackage = "com.obot.testapp",
            allowedPackage = true,
            editableFields = listOf(
                EditableFieldState("北京", focused = false),
                EditableFieldState("", focused = true),
            ),
            clickableTargets = targets,
        )
        landedGuard.recordExecuted(AgentAction.Type("北京"), missed, landedSnap)
        assertTrue(landedGuard.evaluateBeforeExecute(chooseStation, landedSnap) is GuardOutcome.Allow)
        landedGuard.recordExecuted(chooseStation, ExecutionResult(ok = true), landedSnap)
        assertTrue(
            "失败 Type 已落地且改点带标签非提交控件后提交不得触发 STATUS_BLOCKED_DECISION",
            landedGuard.evaluateBeforeExecute(submit, landedSnap, originalGoal = "发送消息给对方") is GuardOutcome.Allow,
        )

        // 未落地：框内只有与目标无关的「旧站点」，改点带标签列表项放弃打字路径后，
        // reconcile 凭 switchedToNonSubmitPath && !typeTextLanded 核销陈旧 attempt，提交放行。
        val unlandedGuard = ActionGuardrailState()
        val unlandedSnap = UiSnapshot(
            foregroundPackage = "com.obot.testapp",
            allowedPackage = true,
            editableFields = listOf(EditableFieldState("旧站点", focused = true)),
            clickableTargets = targets,
        )
        unlandedGuard.recordExecuted(AgentAction.Type("北京"), missed, unlandedSnap)
        assertTrue(unlandedGuard.evaluateBeforeExecute(chooseStation, unlandedSnap) is GuardOutcome.Allow)
        unlandedGuard.recordExecuted(chooseStation, ExecutionResult(ok = true), unlandedSnap)
        assertTrue(
            "失败 Type 未落地且改点带标签非提交控件后提交不得被陈旧 attempt 死锁",
            unlandedGuard.evaluateBeforeExecute(submit, unlandedSnap, originalGoal = "发送消息给对方") is GuardOutcome.Allow,
        )
    }

    @Test
    fun `self-app allows home while blocking long press, swipe, key and self-launch`() {
        val selfGuard = ActionGuardrailState()
        val selfSnap = UiSnapshot(AgentPackages.SELF_APP, allowedPackage = true)
        assertTrue(selfGuard.evaluateBeforeExecute(AgentAction.Home, selfSnap) is GuardOutcome.Allow)
        assertTrue(selfGuard.evaluateBeforeExecute(AgentAction.LongPress(100, 200), selfSnap) is GuardOutcome.BlockRecoverable)
        assertTrue(selfGuard.evaluateBeforeExecute(AgentAction.Swipe(100, 500, 100, 200, 300), selfSnap) is GuardOutcome.BlockRecoverable)
        assertTrue(selfGuard.evaluateBeforeExecute(AgentAction.Key("enter"), selfSnap) is GuardOutcome.BlockRecoverable)
        assertTrue(selfGuard.evaluateBeforeExecute(AgentAction.Launch(AgentPackages.SELF_APP), selfSnap) is GuardOutcome.BlockRecoverable)
        assertTrue(selfGuard.evaluateBeforeExecute(AgentAction.Launch("obot://wake"), selfSnap) is GuardOutcome.BlockRecoverable)
    }

    @Test
    fun `pre-send gate blocks multi-field empty target, enter key, shifted send label, uncommitted text and viewId send while allowing normal labeled buttons`() {
        val guard = ActionGuardrailState()
        val multiFieldSnap = UiSnapshot(
            foregroundPackage = "com.sankuai.meituan",
            allowedPackage = true,
            editableFields = listOf(
                EditableFieldState("张三", focused = false, bounds = NormalizedRect(60, 200, 800, 280)),
                EditableFieldState("", focused = true, bounds = NormalizedRect(60, 320, 800, 400)),
            ),
            clickableTargets = listOf(ClickableTarget("提交", NormalizedRect(700, 800, 950, 900))),
        )
        guard.recordExecuted(AgentAction.Type("备注少辣"), ExecutionResult(true), multiFieldSnap)
        val multiBlocked = guard.evaluateBeforeExecute(AgentAction.Tap(800, 850), multiFieldSnap, originalGoal = "发送消息给对方")
        assertTrue(multiBlocked is GuardOutcome.BlockRecoverable)
        assertTrue((multiBlocked as GuardOutcome.BlockRecoverable).reason.contains("未上屏"))

        val keyBlocked = guard.evaluateBeforeExecute(AgentAction.Key("enter"), multiFieldSnap, originalGoal = "发送消息给对方")
        assertTrue(keyBlocked is GuardOutcome.BlockRecoverable)
        assertTrue((keyBlocked as GuardOutcome.BlockRecoverable).reason.contains("未上屏"))

        val mixedGuard = ActionGuardrailState()
        val cityButton = ClickableTarget("选择城市", NormalizedRect(100, 400, 350, 480))
        val citySnap = UiSnapshot(
            foregroundPackage = "com.sankuai.meituan",
            allowedPackage = true,
            clickableTargets = listOf(cityButton),
        )
        mixedGuard.recordExecuted(AgentAction.Type("奶茶"), ExecutionResult(true), citySnap)
        assertTrue(mixedGuard.evaluateBeforeExecute(AgentAction.Tap(200, 440), citySnap) is GuardOutcome.Allow)
        mixedGuard.recordExecuted(AgentAction.Tap(200, 440), ExecutionResult(true), citySnap)
        assertTrue(
            "Type 后普通带文字按钮二次点击不得误判为重复发送",
            mixedGuard.evaluateBeforeExecute(AgentAction.Tap(200, 440), citySnap) is GuardOutcome.Allow,
        )

        val shiftedGuard = ActionGuardrailState()
        val sendBeforeImeClose = ClickableTarget("发送", NormalizedRect(820, 500, 960, 570))
        val sendAfterImeClose = ClickableTarget("发送", NormalizedRect(820, 880, 960, 950))
        val snapBefore = UiSnapshot(
            foregroundPackage = "com.tencent.mm",
            allowedPackage = true,
            editableFields = listOf(EditableFieldState("你好", focused = true)),
            clickableTargets = listOf(sendBeforeImeClose),
        )
        val snapAfter = snapBefore.copy(
            editableFields = listOf(EditableFieldState("", focused = true)),
            clickableTargets = listOf(sendAfterImeClose),
        )
        shiftedGuard.recordExecuted(AgentAction.Tap(890, 535), ExecutionResult(true), snapBefore)
        val shiftedOutcome = shiftedGuard.evaluateBeforeExecute(AgentAction.Tap(890, 915), snapAfter, originalGoal = "发送消息给对方")
        assertTrue(
            "发送按钮因键盘收起纵坐标位移后仍须凭同一发送标签拦截重复点击",
            shiftedOutcome is GuardOutcome.BlockRecoverable,
        )
        assertTrue((shiftedOutcome as GuardOutcome.BlockRecoverable).reason.contains("重复"))

        // 输入框非空或 editableFields 为空时，键盘收起位移后的同一发送按钮仍须拦截重复点击
        val snapAfterNonEmptyField = snapAfter.copy(
            editableFields = listOf(EditableFieldState("残留草稿", focused = true)),
        )
        val shiftedNonEmpty = shiftedGuard.evaluateBeforeExecute(AgentAction.Tap(890, 915), snapAfterNonEmptyField, originalGoal = "发送消息给对方")
        assertTrue(shiftedNonEmpty is GuardOutcome.BlockRecoverable)
        assertTrue((shiftedNonEmpty as GuardOutcome.BlockRecoverable).reason.contains("重复"))

        val snapAfterNoEditable = snapAfter.copy(editableFields = emptyList())
        val shiftedNoEditable = shiftedGuard.evaluateBeforeExecute(AgentAction.Tap(890, 915), snapAfterNoEditable, originalGoal = "发送消息给对方")
        assertTrue(shiftedNoEditable is GuardOutcome.BlockRecoverable)
        assertTrue((shiftedNoEditable as GuardOutcome.BlockRecoverable).reason.contains("重复"))

        val iconViewIdGuard = ActionGuardrailState()
        val iconSendTarget = ClickableTarget("", NormalizedRect(840, 880, 960, 950), viewId = "com.tencent.mm:id/btn_send")
        val iconSnap = UiSnapshot(
            foregroundPackage = "com.tencent.mm",
            allowedPackage = true,
            clickableTargets = listOf(iconSendTarget),
        )
        iconViewIdGuard.recordExecuted(
            AgentAction.Type("你好"),
            ExecutionResult(ok = true, reason = "写入未确认", textCommitted = false),
            iconSnap,
        )
        val uncommittedOutcome = iconViewIdGuard.evaluateBeforeExecute(AgentAction.Tap(900, 915), iconSnap, originalGoal = "发送消息给对方")
        assertTrue(uncommittedOutcome is GuardOutcome.BlockRecoverable)
        assertTrue((uncommittedOutcome as GuardOutcome.BlockRecoverable).reason.contains("未上屏"))

        // 非发送语义 viewId（如 sender_name）不得被误判为发送按钮而拦截二次点击
        val nonSendViewIdGuard = ActionGuardrailState()
        val senderNameTarget = ClickableTarget("张三", NormalizedRect(120, 220, 420, 290), viewId = "com.tencent.mm:id/sender_name")
        val senderSnap = UiSnapshot(
            foregroundPackage = "com.tencent.mm",
            allowedPackage = true,
            clickableTargets = listOf(senderNameTarget),
        )
        nonSendViewIdGuard.recordExecuted(AgentAction.Type("你好"), ExecutionResult(true), senderSnap)
        nonSendViewIdGuard.recordExecuted(AgentAction.Tap(250, 255), ExecutionResult(true), senderSnap)
        assertTrue(nonSendViewIdGuard.evaluateBeforeExecute(AgentAction.Tap(250, 255), senderSnap) is GuardOutcome.Allow)

        // 连续提交回车动作（Key("enter")）防重复发送
        val enterDupGuard = ActionGuardrailState()
        val readySnap = UiSnapshot(
            foregroundPackage = "com.tencent.mm",
            allowedPackage = true,
            editableFields = listOf(EditableFieldState("你好", focused = true)),
        )
        enterDupGuard.recordExecuted(AgentAction.Type("你好"), ExecutionResult(true), readySnap)
        assertTrue(enterDupGuard.evaluateBeforeExecute(AgentAction.Key("enter"), readySnap, originalGoal = "发送消息给对方") is GuardOutcome.Allow)
        enterDupGuard.recordExecuted(AgentAction.Key("enter"), ExecutionResult(true), readySnap)
        val duplicateEnter = enterDupGuard.evaluateBeforeExecute(AgentAction.Key("enter"), readySnap, originalGoal = "发送消息给对方")
        assertTrue(duplicateEnter is GuardOutcome.BlockRecoverable)
        assertTrue((duplicateEnter as GuardOutcome.BlockRecoverable).reason.contains("重复"))
    }

    @Test
    fun `self-app allows back escape keys and pure external launch while rejecting deep links`() {
        val selfGuard = ActionGuardrailState(enforceRiskZones = true)
        val selfSnap = UiSnapshot(AgentPackages.SELF_APP, allowedPackage = true)
        assertTrue(selfGuard.evaluateBeforeExecute(AgentAction.Back, selfSnap) is GuardOutcome.Allow)
        assertTrue(selfGuard.evaluateBeforeExecute(AgentAction.Key("back"), selfSnap) is GuardOutcome.Allow)
        assertTrue(selfGuard.evaluateBeforeExecute(AgentAction.Key("home"), selfSnap) is GuardOutcome.Allow)
        assertTrue(selfGuard.evaluateBeforeExecute(AgentAction.Key("homescreen"), selfSnap) is GuardOutcome.Allow)
        assertTrue(selfGuard.evaluateBeforeExecute(AgentAction.Key("recents"), selfSnap) is GuardOutcome.Allow)
        assertTrue(selfGuard.evaluateBeforeExecute(AgentAction.Launch(AgentPackages.TEST_APP), selfSnap) is GuardOutcome.Allow)
        assertTrue(selfGuard.evaluateBeforeExecute(AgentAction.Launch("https://example.com"), selfSnap) is GuardOutcome.BlockRecoverable)
        assertTrue(selfGuard.evaluateBeforeExecute(AgentAction.Launch("alipays://pay"), selfSnap) is GuardOutcome.BlockRecoverable)

        val resolvedGuard = ActionGuardrailState(
            enforceRiskZones = true,
            resolveLaunchPackage = { target ->
                when (target.trim()) {
                    "欧宝" -> AgentPackages.SELF_APP
                    "设置" -> AgentPackages.SETTINGS
                    else -> target
                }
            },
        )
        assertTrue(
            "应用中文名解析为自身包名时必须拦截自启",
            resolvedGuard.evaluateBeforeExecute(AgentAction.Launch("欧宝"), selfSnap) is GuardOutcome.BlockRecoverable,
        )
        assertTrue(
            "大小写变体自包名也必须拦截自启",
            resolvedGuard.evaluateBeforeExecute(AgentAction.Launch("COM.OBOT.APP"), selfSnap) is GuardOutcome.BlockRecoverable,
        )
        assertTrue(
            "解析为外部允许包名时放行切离",
            resolvedGuard.evaluateBeforeExecute(AgentAction.Launch("设置"), selfSnap) is GuardOutcome.Allow,
        )
    }
}
