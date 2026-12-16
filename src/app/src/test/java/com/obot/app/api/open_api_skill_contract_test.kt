package com.obot.app.api

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenApiSkillContractTest {
    private fun skillDoc(): String {
        // t0194：唯一真相源为 assets/user_skill/obot/SKILL.md（仓内 .agents/.claude 仅 Stub）
        var dir = File(System.getProperty("user.dir") ?: error("缺少工作目录")).absoluteFile
        while (!File(dir, "assets/user_skill/obot/SKILL.md").isFile) {
            dir = dir.parentFile ?: error("无法定位仓库根目录")
        }
        return File(dir, "assets/user_skill/obot/SKILL.md").readText(Charsets.UTF_8)
    }

    /**
     * 契约从服务端路由表 ROUTE_SPECS 派生且与具体路由绑定：
     * 每种许可方法须出现在含该模板的行上；参数须以独立词形（非子串）出现在与该路由
     * 相邻的文档片段中（片段 = 模板某次出现起到下一个不同模板首次出现为止，取参数覆盖最全者），
     * 非 200 成功状态须出现在同一片段中。
     */
    @Test
    fun `skill document covers every registered route with methods params and success statuses`() {
        val doc = skillDoc()
        val lines = doc.lines()
        val firstIndexByTemplate = OpenApiController.ROUTE_SPECS
            .map { it.template }
            .distinct()
            .mapNotNull { template -> doc.indexOf(template).takeIf { it >= 0 }?.let { template to it } }
            .toMap()

        fun sliceFrom(start: Int): String {
            val end = firstIndexByTemplate.values.filter { it > start }.minOrNull() ?: doc.length
            return doc.substring(start, end)
        }

        fun occurrencesOf(template: String): List<Int> {
            val out = mutableListOf<Int>()
            var from = doc.indexOf(template)
            while (from >= 0) {
                out += from
                from = doc.indexOf(template, from + template.length)
            }
            return out
        }

        fun boundaryContains(slice: String, param: String): Boolean =
            Regex("""(?<![A-Za-z0-9_])${Regex.escape(param)}(?![A-Za-z0-9_])""").containsMatchIn(slice)

        OpenApiController.ROUTE_SPECS.forEach { spec ->
            val matching = lines.filter { it.contains(spec.template) }
            assertTrue("Skill 缺少路由模板：${spec.template}", matching.isNotEmpty())
            spec.methods.forEach { method ->
                assertTrue(
                    "Skill 路由 ${spec.template} 未在模板行记载方法 $method",
                    matching.any { line -> line.contains(method) },
                )
            }
            val slices = occurrencesOf(spec.template).map { sliceFrom(it) }
            val best = slices.maxByOrNull { slice -> spec.params.count { param -> boundaryContains(slice, param) } }
                ?: error("Skill 缺少路由模板：${spec.template}")
            spec.params.forEach { param ->
                assertTrue("Skill 路由 ${spec.template} 相邻片段缺少参数 $param", boundaryContains(best, param))
            }
            if (spec.successStatus != 200) {
                assertTrue(
                    "Skill 路由 ${spec.template} 相邻片段未记载成功状态码 ${spec.successStatus}",
                    best.contains(spec.successStatus.toString()),
                )
            }
        }
        // 共享语义状态码必须齐全（含类型化 403 与方法不符 405）。
        listOf("403", "404", "405", "409", "413", "429", "零鉴权", "无需 Authorization", "device_name", "ask_user", "任务级 vs 原子级")
            .forEach { fragment ->
                assertTrue("Skill 缺少契约片段：$fragment", doc.contains(fragment))
            }
        // 零鉴权后不得再出现 Bearer Token 前置要求与 401 语义。
        assertFalse(doc.contains("Authorization: Bearer <token>"))
        assertFalse(doc.contains("Bearer Token 鉴权"))
        assertFalse(doc.contains("/v1/runtime-logs/clear"))
    }

    @Test
    fun `skill documents the DELETE method for clearing runtime logs`() {
        val doc = skillDoc()
        assertTrue(doc.contains("DELETE /v1/runtime-logs"))
    }

    @Test
    fun `skill documents zero auth discovery and never embeds a credential`() {
        val doc = skillDoc()
        val literal = Regex("""Bearer\s+([A-Za-z0-9_-]{32,})""")
        assertTrue(literal.find(doc) == null)
        assertTrue(doc.contains("零鉴权"))
        assertTrue(doc.contains("_obot._tcp"))
        assertTrue(doc.contains("/v1/device"))
    }
}
