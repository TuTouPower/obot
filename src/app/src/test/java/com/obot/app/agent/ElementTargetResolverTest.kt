package com.obot.app.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * t0143 主根因三：无障碍状态词缀剥离与有界唯一前缀匹配。
 * 这些规则由 `ElementTargetResolver` 统一承载，任务级与开放 API 原子点击共用同一实现。
 */
class ElementTargetResolverTest {
    private var nextIndex = 1

    private fun element(label: String, clickable: Boolean = true): IndexedElement {
        val index = nextIndex++
        return IndexedElement(
            ref = "@$index",
            index = index,
            zone = ScreenZone.CONTENT,
            role = "可点",
            label = label,
            centerX = 100 + index,
            centerY = 200 + index,
            bounds = NormalizedRect(0, 0, 500, 500),
            clickable = clickable,
            editable = false,
            password = false,
        )
    }

    private fun resolve(query: String, vararg labels: String): TargetResolution {
        nextIndex = 1
        return ElementTargetResolver.resolve(query, labels.map { element(it) })
    }

    @Test
    fun `exact and folded equality still win before the new layers`() {
        assertEquals("exact", (resolve("提交", "提交", "提交订单") as TargetResolution.Matched).matchedBy)
        assertEquals("folded", (resolve("abc", "ABC") as TargetResolution.Matched).matchedBy)
    }

    @Test
    fun `state suffix stripped equality matches a single candidate`() {
        val matched = resolve("价格最低", "价格最低，未选中") as TargetResolution.Matched
        assertEquals("suffix", matched.matchedBy)
        assertEquals("价格最低，未选中", matched.element.label)

        val checked = resolve("全选", "全选，已勾选") as TargetResolution.Matched
        assertEquals("suffix", checked.matchedBy)
    }

    @Test
    fun `two state suffix candidates are ambiguous instead of silently picking the first`() {
        val ambiguous = resolve("价格最低", "价格最低，未选中", "价格最低，已选中")
        assertTrue(ambiguous is TargetResolution.Ambiguous)
        assertEquals(2, (ambiguous as TargetResolution.Ambiguous).candidates.size)
    }

    @Test
    fun `unique prefix match requires at least two characters`() {
        val matched = resolve("消息", "消息(3)") as TargetResolution.Matched
        assertEquals("prefix", matched.matchedBy)

        // 单字查询不做前缀扩张，避免误命中过多。
        assertTrue(resolve("消", "消息(3)") !is TargetResolution.Matched)
    }

    @Test
    fun `two prefix candidates are ambiguous`() {
        val ambiguous = resolve("消息", "消息(3)", "消息(5)")
        assertTrue(ambiguous is TargetResolution.Ambiguous)
        assertEquals(2, (ambiguous as TargetResolution.Ambiguous).candidates.size)
    }

    @Test
    fun `negation prefix labels are excluded from prefix matching`() {
        // 查询「选中」绝不能命中「未选中」，且不能因此降级成误点。
        assertTrue(resolve("选中", "未选中") !is TargetResolution.Matched)
        assertTrue(resolve("支付", "未支付") !is TargetResolution.Matched)
        assertTrue(resolve("打开", "不打开") !is TargetResolution.Matched)
        // 查询本身带否定前缀时允许命中同名否定标签。
        val matched = resolve("未选中", "未选中，已勾选")
        assertTrue(matched is TargetResolution.Matched)
    }

    @Test
    fun `partial state suffix is stripped without touching normal trailing text`() {
        assertEquals("价格最低", ElementTargetResolver.stripStateSuffix("价格最低,未选中"))
        assertEquals("价格最低", ElementTargetResolver.stripStateSuffix("价格最低,按钮"))
        assertEquals("未选中", ElementTargetResolver.stripStateSuffix("未选中"))
        assertEquals("消息", ElementTargetResolver.stripStateSuffix("消息,第3项,已选中"))
    }

    @Test
    fun `content signature changes when the visible tree changes in the same package`() {
        nextIndex = 1
        val first = IndexedObservation(
            foregroundPackage = "com.sankuai.meituan",
            elements = listOf(element("价格最低，未选中")),
        )
        nextIndex = 1
        val same = IndexedObservation(
            foregroundPackage = "com.sankuai.meituan",
            elements = listOf(element("价格最低，未选中")),
        )
        nextIndex = 1
        val changed = IndexedObservation(
            foregroundPackage = "com.sankuai.meituan",
            elements = listOf(element("已下单")),
        )
        assertEquals(first.contentSignature(), same.contentSignature())
        assertTrue(first.contentSignature() != changed.contentSignature())
    }

    @Test
    fun `stale reference guard only rejects refs whose expected signature changed`() {
        assertTrue(ElementRefSignature.isStale("@2", "pkg|@1 a", "pkg|@1 b"))
        assertFalse(ElementRefSignature.isStale("@2", "pkg|@1 a", "pkg|@1 a"))
        // 文本目标不受位置签名约束。
        assertFalse(ElementRefSignature.isStale("搜索", "pkg|@1 a", "pkg|@1 b"))
    }

    @Test
    fun `numbered API targets require a signature and validate the full index`() {
        assertTrue(ElementRefSignature.isStale("@2", null, "signature"))
        val elements = (1..55).map { index -> element("按钮$index").copy(index = index, ref = "@$index") }
        val first = IndexedObservation(foregroundPackage = AgentPackages.TEST_APP, elements = elements)
        val changed = first.copy(elements = elements.dropLast(1) + elements.last().copy(centerX = 123))
        assertTrue(ElementRefSignature.isStale("@55", first.referenceSignature(), changed.referenceSignature()))
    }

    @Test
    fun `API resolution refuses matches across modes and repeated view IDs`() {
        val exactAndSuffix = listOf(element("价格最低"), element("价格最低，未选中"))
        assertTrue(ElementTargetResolver.resolve("价格最低", exactAndSuffix, requireInteractive = true) is TargetResolution.Ambiguous)
        val views = listOf(element("第一项").copy(viewId = "app:id/item"), element("第二项").copy(viewId = "app:id/item"))
        assertTrue(ElementTargetResolver.resolve("item", views, requireInteractive = true) is TargetResolution.Ambiguous)
    }
}
