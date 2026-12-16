package com.obot.app.agent

internal data class UiSnapshot(
    val foregroundPackage: String,
    val locked: Boolean = false,
    val secureFrame: Boolean = false,
    val passwordField: Boolean = false,
    val suspiciousText: String = "",
    val allowedPackage: Boolean = true,
    /** suspiciousText 来自 Type 输入内容而非点击标签时为 true：纯输入内容不按按钮标签语境判定。 */
    val suspiciousTextIsTypedInput: Boolean = false,
    val incomingCall: Boolean = false,
    val callBannerRegions: List<NormalizedRect> = emptyList(),
    val editableFields: List<EditableFieldState> = emptyList(),
    val clickableTargets: List<ClickableTarget> = emptyList(),
)

internal enum class RiskVerdict { ALLOW, PAUSE }

/** 停手接管的用户语义：常规待本人确认、真实安全风险，以及自身界面防自噬停手。 */
internal enum class RiskHandoffKind {
    CONFIRM,
    SAFETY,
    SELF_APP;

    companion object {
        fun fromWire(raw: String?): RiskHandoffKind? = when (raw?.trim()?.lowercase()) {
            null, "" -> null
            "confirm", "handoff", "payment", "checkout", "确认", "待确认", "交接", "待支付" -> CONFIRM
            "safety", "risk", "danger", "secure", "安全", "高危", "风险" -> SAFETY
            "self_app", "self", "self_guard", "自身界面", "防自噬" -> SELF_APP
            else -> null
        }

        private val SAFETY_TOKENS = listOf(
            "密码", "受保护", "系统保护", "支付限额", "黑屏", "防截屏", "删除", "来电", "锁定", "隐私", "安全风险", "高危",
        )
        private val CONFIRM_TOKENS = listOf(
            "支付", "付款", "转账", "下单", "订单", "收银台", "结算", "确认",
        )

        fun inferFromText(text: String): RiskHandoffKind {
            if (SAFETY_TOKENS.any { text.contains(it) }) return SAFETY
            if (CONFIRM_TOKENS.any { text.contains(it) }) return CONFIRM
            return SAFETY
        }
    }
}

/** 一次停手接管的完整用户呈现：分级、简短原因与可直接播报的自然文案。 */
internal data class RiskHandoffNotice(
    val kind: RiskHandoffKind,
    val reason: String,
    val message: String,
)

/** Hard safety gate: never emit an input action when any protected condition holds. */
internal object RiskGuard {

    /**
     * 效应动作：会驱动外设或改变系统状态的动作。
     * 采用 fail-safe 白名单：只有明确列出的非效应动作（等待/读屏/请求图像/记忆/终态/回桌面）
     * 放行，其余（含将来新增而未归类的动作）一律按效应动作处理，避免新动作默认绕过护栏。
     */
    fun isEffectfulAction(action: AgentAction): Boolean = when (action) {
        is AgentAction.Wait,
        is AgentAction.ListApps,
        AgentAction.ReadScreen,
        AgentAction.RequestImage,
        is AgentAction.Remember,
        AgentAction.Home,
        is AgentAction.Finish,
        -> false
        else -> true
    }

    fun reason(snapshot: UiSnapshot, riskGuardEnabled: Boolean = true): String? =
        notice(snapshot, riskGuardEnabled)?.reason

    fun notice(snapshot: UiSnapshot, riskGuardEnabled: Boolean = true): RiskHandoffNotice? {
        // 动作标签按提交场景判定：品牌子串（如「支付宝」的「支付」）与输入内容不构成支付确认场景。
        val actionNotice = noticeForText(
            text = snapshot.suspiciousText,
            isTypedInput = snapshot.suspiciousTextIsTypedInput,
        )
        return when {
            snapshot.incomingCall && riskGuardEnabled -> handoff(
                RiskHandoffKind.SAFETY,
                reason = "全屏来电界面",
                message = "检测到全屏来电界面，已暂停以免误触，请本人操作接听或处理后我再继续",
            )
            snapshot.locked -> handoff(
                RiskHandoffKind.SAFETY,
                reason = "设备已锁定",
                message = "手机已锁定，请本人操作解锁后我再继续",
            )
            !riskGuardEnabled -> null
            snapshot.secureFrame -> handoff(
                RiskHandoffKind.SAFETY,
                reason = "受保护黑屏帧（FLAG_SECURE）",
                message = "当前应用开启了防截屏保护，我无法读取画面，请本人操作后我再继续",
            )
            snapshot.passwordField -> handoff(
                RiskHandoffKind.SAFETY,
                reason = "检测到密码输入框",
                message = "检测到密码输入框，为保护隐私请本人操作，输入密码后我再继续",
            )
            !snapshot.allowedPackage -> handoff(
                RiskHandoffKind.SAFETY,
                reason = "前台不在允许清单：${snapshot.foregroundPackage}",
                message = "当前应用不在允许操作范围，已暂停，请本人操作确认后我再继续",
            )
            actionNotice != null -> actionNotice
            else -> null
        }
    }

    /**
     * 模型主动 risk=true 时的接管语义：
     * - 附带有效 reply 时原样透传，并按显式 risk_kind 或文案语义分级；
     * - 缺 reply 时优先按当屏硬门禁原因，其次按 thought 语义，最后用安全兜底文案。
     */
    fun noticeForModelRisk(
        reply: String?,
        riskKind: RiskHandoffKind?,
        thought: String,
        snapshot: UiSnapshot,
    ): RiskHandoffNotice {
        val cleanReply = reply?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanReply != null) {
            val kind = riskKind ?: RiskHandoffKind.inferFromText(cleanReply)
            val reason = noticeForText(cleanReply)?.reason
                ?: if (kind == RiskHandoffKind.CONFIRM) "等待本人确认" else "模型判断存在安全风险"
            return handoff(kind, reason, clampMessage(cleanReply))
        }
        notice(snapshot)?.let { return it }
        noticeForText(thought)?.let { return it }
        return handoff(
            RiskHandoffKind.SAFETY,
            reason = "模型判断存在安全风险",
            message = "这一步需要谨慎处理，已暂停，请本人操作确认后我再继续",
        )
    }

    private fun noticeForText(text: String, isTypedInput: Boolean = false): RiskHandoffNotice? {
        val clean = cleanForCommitCheck(text)
        if (clean.isEmpty()) return null
        // 删除/密码/收银台/提交订单仅在短标签语境下拦截：长描述文本（如「删除说明…」「密码提示…」）
        // 不是待执行的按钮标签，不再靠全文子串误停；真实短标签（删除订单/支付密码确认）仍拦截。
        val isShortLabel = clean.length <= SHORT_LABEL_MAX_CHARS
        return when {
            isShortLabel && clean.contains("删除") -> handoff(
                RiskHandoffKind.SAFETY,
                reason = "动作涉及删除操作",
                message = "动作涉及删除，为避免数据丢失，请本人操作核对后我再继续",
            )
            isShortLabel && clean.contains("密码") -> handoff(
                RiskHandoffKind.SAFETY,
                reason = "动作涉及密码输入",
                message = "操作涉及密码，请本人操作输入或核对后我再继续",
            )
            text.contains("系统保护") -> handoff(
                RiskHandoffKind.SAFETY,
                reason = "界面受系统保护",
                message = "当前界面受系统保护，我无法继续操作，请本人操作后我再继续",
            )
            text.contains("防截屏") || text.contains("受保护") || text.contains("黑屏") -> handoff(
                RiskHandoffKind.SAFETY,
                reason = "受保护黑屏帧（FLAG_SECURE）",
                message = "当前应用开启了防截屏保护，我无法读取画面，请本人操作后我再继续",
            )
            text.contains("来电") -> handoff(
                RiskHandoffKind.SAFETY,
                reason = "全屏来电界面",
                message = "检测到来电界面，已暂停以免误触，请本人操作接听或处理后我再继续",
            )
            // Type 恰输单个支付/转账关键词只是待填内容，不是收银台提交动作，不判提交。
            isTypedInput && clean in TYPED_EXACT_EXEMPT_KEYWORDS -> null
            isTransferCommit(clean) -> handoff(
                RiskHandoffKind.CONFIRM,
                reason = "涉及转账操作",
                message = "涉及转账操作，请本人操作核对收款方与金额后我再继续",
            )
            isPaymentCommit(clean, isShortLabel) -> handoff(
                RiskHandoffKind.CONFIRM,
                reason = "等待本人确认支付",
                message = "已到支付确认环节，请本人操作核对金额并完成支付后我再继续",
            )
            else -> null
        }
    }

    private val PAYMENT_COMMIT_KEYWORDS = listOf("支付", "付款", "结算", "下单")
    private val TYPED_EXACT_EXEMPT_KEYWORDS = PAYMENT_COMMIT_KEYWORDS + "转账"
    private val COMMIT_EXACT_PHRASES = listOf("提交订单", "确认订单")
    private val COMMIT_SUFFIX_FIRST_CHARS = setOf(
        '页', '面', '确', '成', '完', '订', '环', '界', '流', '台', '给', '到', '向', '购',
        // 真实收款按钮/标签续接：付款码、转账至银行卡、转账汇款、支付方式、支付金额、付款人
        '码', '至', '汇', '方', '金', '人', '户',
        // 「详/单/账/中」续接为非提交中间页（支付详情/付款单/支付账户/结算中），有意不纳入：
        // 它们本身不执行付款，下游「确认支付/确认转账」入口仍会被拦截。
    )
    private val COMMIT_NEGATION_PREFIXES = listOf("取消", "放弃")
    private val WHITESPACE_REGEX = Regex("\\s+")

    private fun cleanForCommitCheck(text: String): String = text.trim().replace(WHITESPACE_REGEX, "")

    /**
     * 提交场景词边界：关键词位于串尾（确认支付/去付款）或其后首字为场景后缀（支付页/付款成功/转账给…）才算提交。
     * 「支付宝」中「支付」后接「宝」既非串尾也非场景后缀，不构成支付确认；「付款后联系我」中「付款」后接「后」同理。
     * 关键词紧前为「取消/放弃」时是取消动作（取消支付/放弃付款），不算提交。
     */
    private fun containsCommitKeyword(clean: String, keyword: String): Boolean {
        var index = clean.indexOf(keyword)
        while (index >= 0) {
            val negated = index >= 2 && clean.substring(index - 2, index) in COMMIT_NEGATION_PREFIXES
            if (!negated) {
                val afterIndex = index + keyword.length
                if (afterIndex >= clean.length) return true
                val next = clean[afterIndex]
                // 场景后缀、金额数字或标点紧随关键词表明提交语境（转账100元/付款：100元）；「宝」「后」等汉字续接不算。
                if (next in COMMIT_SUFFIX_FIRST_CHARS || !next.isLetter()) return true
            }
            index = clean.indexOf(keyword, index + 1)
        }
        return false
    }

    private fun isTransferCommit(clean: String): Boolean =
        containsCommitKeyword(clean, "转账")

    private fun isPaymentCommit(clean: String, isShortLabel: Boolean): Boolean {
        if (clean.isEmpty()) return false
        if (isShortLabel && clean.contains("收银台")) return true
        if (isShortLabel && COMMIT_EXACT_PHRASES.any { clean.contains(it) }) return true
        return PAYMENT_COMMIT_KEYWORDS.any { containsCommitKeyword(clean, it) }
    }

    private fun handoff(kind: RiskHandoffKind, reason: String, message: String): RiskHandoffNotice =
        RiskHandoffNotice(kind = kind, reason = reason, message = clampMessage(message))

    fun clampMessage(message: String): String {
        val clean = message.trim()
        if (clean.length <= MAX_HANDOFF_MESSAGE_CHARS) return clean
        return clean.take(MAX_HANDOFF_MESSAGE_CHARS - 1).trimEnd() + "…"
    }

    const val MAX_HANDOFF_MESSAGE_CHARS = 80

    /** 短标签语境上限：按钮/标签文案通常在此长度内，长描述句不按标签子串判定。 */
    const val SHORT_LABEL_MAX_CHARS = 12

    /** 非锁屏状态下允许用于逃离风险页/空包名/自身界面的无坐标安全系统键（与 Key 动作契约对齐）。 */
    val SAFE_ESCAPE_KEY_COMBOS = setOf("back", "home", "homescreen", "recents")

    fun evaluate(snapshot: UiSnapshot, riskGuardEnabled: Boolean = true): RiskVerdict =
        if (reason(snapshot, riskGuardEnabled) == null) RiskVerdict.ALLOW else RiskVerdict.PAUSE
}

/**
 * 原子操作护栏决策（`review_20261209_231201` A1）。
 * 返回 null 表示放行，否则为停手原因。
 *
 * - 观察快照为空（无障碍服务未就绪/无法读取）时只放行非效应动作，绝不跳过护栏直发外设；
 * - 锁屏禁触控是系统级底线，与 `riskGuardEnabled` 解耦：关闭风险拦截后锁屏态依然硬拒绝；
 * - 风险拦截开启时继续叠加密码框、支付、来电、受保护帧与允许清单等软件层拦截。
 */
internal object AtomicGuardPolicy {
    const val SNAPSHOT_UNAVAILABLE = "无障碍观察快照不可用，已拒绝效应动作"
    const val LOCKED = "设备已锁定"

    /**
     * 安全逃逸动作：仅限在非锁屏下帮助退出现场或切离风险页面的无坐标动作（Home/Back/Wait/
     * back·home·homescreen·recents 系统键，以及不带 URI 深链且切离当前与自身界面的纯应用 Launch）。
     */
    fun isSafeEscapeAction(
        action: AgentAction,
        snapshot: UiSnapshot,
        resolveLaunchPackage: (String) -> String? = { it },
    ): Boolean = when (action) {
        is AgentAction.Wait,
        AgentAction.Home,
        AgentAction.ReadScreen,
        AgentAction.RequestImage,
        is AgentAction.ListApps,
        is AgentAction.Remember,
        is AgentAction.Finish,
        -> true
        AgentAction.Back -> true
        is AgentAction.Key -> action.combo.trim().lowercase() in RiskGuard.SAFE_ESCAPE_KEY_COMBOS
        is AgentAction.Launch -> {
            val raw = action.packageName.trim()
            if (raw.isEmpty() || raw.contains("://") || raw.contains(':') || AgentPackages.isSelfLaunchTarget(raw)) {
                false
            } else {
                val resolved = (resolveLaunchPackage(raw) ?: raw).trim()
                val fg = snapshot.foregroundPackage.trim()
                !AgentPackages.isSelfLaunchTarget(resolved) &&
                    !raw.equals(fg, ignoreCase = true) &&
                    (fg.isEmpty() || !resolved.equals(fg, ignoreCase = true))
            }
        }
        else -> false
    }

    fun evaluate(
        action: AgentAction,
        riskGuardEnabled: Boolean,
        snapshot: UiSnapshot?,
        resolveLaunchPackage: (String) -> String? = { it },
    ): String? {
        val effectful = RiskGuard.isEffectfulAction(action)
        if (snapshot == null) return if (effectful) SNAPSHOT_UNAVAILABLE else null
        // 锁屏禁触控是系统级底线，与 riskGuardEnabled 解耦：关闭风险拦截或逃逸动作在锁屏态均硬拒绝。
        if (snapshot.locked) return if (effectful) LOCKED else null
        // 关闭风险拦截后软件层拦截全部放开。
        if (!riskGuardEnabled) return null
        // 非锁屏下始终放行安全逃逸动作，避免空包名/系统弹窗/受保护页触发死锁。
        if (isSafeEscapeAction(action, snapshot, resolveLaunchPackage)) return null
        return RiskGuard.reason(snapshot, riskGuardEnabled = true)
    }
}
