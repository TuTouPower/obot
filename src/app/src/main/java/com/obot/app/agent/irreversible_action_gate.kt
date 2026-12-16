package com.obot.app.agent

/** 不可逆动作类别（t0112）：执行前二次把关的对象集合。 */
internal enum class IrreversibleCategory(val label: String, val goalKeywords: List<String>) {
    DELETE("删除", listOf("删除", "清空", "清除", "移除", "删掉")),
    UNBIND("解绑", listOf("解绑", "解除绑定", "取消绑定", "退出登录", "退出账号")),
    PERMISSION_GRANT("授予敏感权限", listOf("允许定位", "允许通知", "允许相机", "允许相册", "允许通讯录", "允许麦克风", "授予权限", "授权访问", "开启定位", "开启通知", "允许访问")),
    SEND_MESSAGE("对外发送消息", listOf("发送", "提交", "发消息", "发给", "发一条", "回复他", "回复她", "回复TA")),
    PUBLISH("发布", listOf("发布", "发帖", "发表", "发评论", "发一条评论")),
}

internal enum class IrreversibleAuth { AUTHORIZED, UNAUTHORIZED, DECLINED }

/**
 * 不可逆动作分类与授权判定（t0112）：
 * 分类只认确定性信号（短标签语境 + 动作语义），授权只认用户原始指令中的
 * 类别关键词（否定表述不计授权）；续跑组合目标以「用户补充回答」段为准，
 * 回答含取消语义直接拒绝、含确认且问题段指明类别或回答含类别词即授权。
 */
internal object IrreversibleActionGate {

    private val DELETE_LABELS = listOf("删除", "清空", "清除", "移除", "删掉")
    private val UNBIND_LABELS = listOf("解绑", "解除绑定", "取消绑定", "退出登录", "退出账号")
    private val PUBLISH_LABELS = listOf("发布", "发表", "发帖")
    private val GRANT_LABELS = listOf("允许", "授权", "授予", "同意")
    private val PERMISSION_CONTROLLERS = setOf(
        "com.android.permissioncontroller", "com.google.android.permissioncontroller",
    )
    private val CANCEL_WORDS = listOf("取消", "不确认", "不用了", "不要了", "停止", "不必了")
    private val NEGATION_PREFIXES = listOf(
        "不要", "不能", "不得", "不会", "没有", "不用", "尚未", "不曾", "不予",
        "不", "没", "别", "勿", "禁止", "严禁", "不准", "无需",
    )
    private const val ANSWER_MARKER = "用户补充回答："
    private const val QUESTION_MARKER = "上一步向用户确认："

    fun classify(
        action: AgentAction,
        snapshot: UiSnapshot,
        matchedLabel: String?,
        sendLike: Boolean,
    ): IrreversibleCategory? {
        val label = matchedLabel?.trim().orEmpty()
        val shortLabel = label.isNotEmpty() && label.length <= RiskGuard.SHORT_LABEL_MAX_CHARS
        return when {
            shortLabel && DELETE_LABELS.any { label.contains(it) } -> IrreversibleCategory.DELETE
            shortLabel && UNBIND_LABELS.any { label.contains(it) } -> IrreversibleCategory.UNBIND
            isPermissionGrant(snapshot, label) -> IrreversibleCategory.PERMISSION_GRANT
            shortLabel && PUBLISH_LABELS.any { label.contains(it) } -> IrreversibleCategory.PUBLISH
            sendLike -> IrreversibleCategory.SEND_MESSAGE
            action is AgentAction.Type && action.submit -> IrreversibleCategory.SEND_MESSAGE
            else -> null
        }
    }

    private fun isPermissionGrant(snapshot: UiSnapshot, label: String): Boolean {
        if (label.isBlank() || GRANT_LABELS.none { label.contains(it) }) return false
        return snapshot.foregroundPackage in PERMISSION_CONTROLLERS ||
            snapshot.clickableTargets.any { it.label.contains("权限") }
    }

    fun authorizationState(goal: String, category: IrreversibleCategory): IrreversibleAuth {
        val answerIndex = goal.lastIndexOf(ANSWER_MARKER)
        if (answerIndex < 0) {
            return if (goalAuthorized(goal, category)) IrreversibleAuth.AUTHORIZED else IrreversibleAuth.UNAUTHORIZED
        }
        // 多轮累积只认最后一轮问答（t0112 f0002）：更早问题段文本不得计入回答。
        // 回答段按其收尾括号截断（t0112 f0009）：恢复后缀文本不入回答判定。
        val answer = goal.substring(answerIndex + ANSWER_MARKER.length)
            .substringBefore('）').trim()
        if (CANCEL_WORDS.any { containsNonNegated(answer, it) }) return IrreversibleAuth.DECLINED
        val questionStart = goal.lastIndexOf(QUESTION_MARKER, answerIndex)
        val question = if (questionStart >= 0) {
            goal.substring(questionStart + QUESTION_MARKER.length, answerIndex).trim().trimEnd('；')
        } else {
            ""
        }
        val keywordHit = category.goalKeywords.any { containsNonNegated(answer, it) }
        val confirmed = keywordHit || (answer.contains("确认") && question.contains(category.label))
        return if (confirmed) IrreversibleAuth.AUTHORIZED else IrreversibleAuth.UNAUTHORIZED
    }

    private fun goalAuthorized(goal: String, category: IrreversibleCategory): Boolean {
        if (category != IrreversibleCategory.SEND_MESSAGE) {
            return category.goalKeywords.any { containsNonNegated(goal, it) }
        }
        // 发送类方向约束（t0112 f0010）：「发给了我/提交给我」类阅读汇报方向不计授权。
        return category.goalKeywords.any { keyword -> containsSendAuthorized(goal, keyword) }
    }

    private fun containsSendAuthorized(text: String, keyword: String): Boolean {
        var index = text.indexOf(keyword)
        while (index >= 0) {
            val after = text.substring(index + keyword.length)
            val recipientIsMe = after.removePrefix("了").startsWith("我") ||
                after.removePrefix("了").startsWith("给我")
            val clauseStart = text.lastIndexOfAnyClauseDelimiter(index - 1)
            val clausePrefix = text.substring(clauseStart + 1, index)
            val negated = NEGATION_PREFIXES.any { marker ->
                val markerIndex = clausePrefix.lastIndexOf(marker)
                if (markerIndex < 0) {
                    false
                } else {
                    val intervening = clausePrefix.substring(markerIndex + marker.length)
                    intervening.isEmpty() ||
                        (intervening.length <= 12 && NEGATION_BRIDGE_VERBS.any { intervening.startsWith(it) })
                }
            }
            if (!recipientIsMe && !negated) return true
            index = text.indexOf(keyword, index + 1)
        }
        return false
    }

    private fun String.lastIndexOfAnyClauseDelimiter(beforeIndex: Int): Int {
        var i = minOf(beforeIndex, length - 1)
        while (i >= 0) {
            if (this[i] in CLAUSE_DELIMITERS) return i
            i--
        }
        return -1
    }

    private val CLAUSE_DELIMITERS = charArrayOf('。', '，', '；', '：', '、', '.', ',', ';', ':', '!', '?', '！', '？', '\n')

    /** 子句级否定判定（t0112 f0001/f0007）：关键词前同分句内出现任一否定成分即不计该次出现。 */
    private val NEGATION_BRIDGE_VERBS = listOf("把", "将", "轻信", "相信", "听信", "让", "叫", "使", "帮", "再", "轻易")

    /**
     * 子句级否定管辖（t0112 f0001）：否定标记须完整管辖关键词——同分句内标记之后
     * 仅允许紧邻或桥接动词短语间隔；无关动词（「不要香菜并提交」中不要管辖香菜）
     * 不构成对后续关键词的否定。
     */
    private fun containsNonNegated(text: String, keyword: String): Boolean {
        var index = text.indexOf(keyword)
        while (index >= 0) {
            var clauseStart = index - 1
            while (clauseStart >= 0 && text[clauseStart] !in CLAUSE_DELIMITERS) clauseStart--
            val clausePrefix = text.substring(clauseStart + 1, index)
            val negated = NEGATION_PREFIXES.any { marker ->
                val markerIndex = clausePrefix.lastIndexOf(marker)
                if (markerIndex < 0) {
                    false
                } else {
                    val intervening = clausePrefix.substring(markerIndex + marker.length)
                    // 「把+长宾语」结构允许更长间隔（t0112 f0008），其余桥接动词短语上限 6 字。
                    intervening.isEmpty() ||
                        (intervening.startsWith("把") && intervening.length <= 12) ||
                        (intervening.length <= 6 && NEGATION_BRIDGE_VERBS.any { intervening.startsWith(it) })
                }
            }
            if (!negated) return true
            index = text.indexOf(keyword, index + 1)
        }
        return false
    }

    /** 不可逆确认存活上限（t0112 f0006）：打字通道迟到回答过期不再授权；语音通道由追问超时窗兜底。 */
    const val CONFIRMATION_TTL_MS: Long = 10 * 60 * 1000L

    fun isIrreversibleConfirmationQuestion(question: String?): Boolean =
        !question.isNullOrBlank() && question.contains("尚未得到你的明确授权")

    fun isConfirmationExpired(askedAtMs: Long, nowMs: Long): Boolean =
        askedAtMs > 0 && nowMs - askedAtMs >= CONFIRMATION_TTL_MS

    fun confirmationQuestion(category: IrreversibleCategory): String =
        "下一步涉及${category.label}操作，尚未得到你的明确授权。" +
            "请确认是否继续执行该${category.label}操作？" +
            "请回复「确认${category.label}」后我再继续，或回复「取消」终止任务。"
}
