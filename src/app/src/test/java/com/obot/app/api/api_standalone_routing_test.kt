package com.obot.app.api

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** bridge 变体删除后（t0182）与单变体拍平后（t0198）：唯一构建无 flavor 维度，端侧端点族不再因变体被 501。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32])
class ApiStandaloneRoutingTest {
    private fun request(method: String, path: String, body: String = "") = ApiHttpRequest(
        method = method,
        path = path,
        query = emptyMap(),
        headers = emptyMap(),
        body = body.toByteArray(),
        remoteAddress = "192.168.1.20",
    )

    private fun controller() = OpenApiController(
        runtime = EditionTestRuntime(),
    )

    @Test
    fun `single variant build config has no flavor`() {
        // 无 flavor 时 AGP 不生成 FLAVOR 字段；重引入 flavor 维度会使该断言变红。
        org.junit.Assert.assertThrows(NoSuchFieldException::class.java) {
            com.obot.app.BuildConfig::class.java.getField("FLAVOR")
        }
        assertEquals("debug", com.obot.app.BuildConfig.BUILD_TYPE)
    }

    @Test
    fun `health reports standalone edition`() {
        val response = controller().handle(request("GET", "/v1/health"))
        assertEquals(200, response.status)
        assertEquals("standalone", response.json!!.getString("edition"))
    }

    @Test
    fun `standalone keeps vlm task voice and wake routes available`() {
        val controller = controller()
        assertEquals(202, controller.handle(request("POST", "/v1/tasks", """{"goal":"打开测试应用"}""")).status)
        assertEquals(200, controller.handle(request("GET", "/v1/vlm-profiles")).status)
        assertEquals(200, controller.handle(request("GET", "/v1/wake-words")).status)
        assertEquals(200, controller.handle(request("POST", "/v1/voice/listen")).status)
    }

    @Test
    fun `no route family returns the removed bridge unsupported error`() {
        val controller = controller()
        listOf(
            "POST" to "/v1/tasks",
            "GET" to "/v1/vlm-profiles",
            "GET" to "/v1/wake-words",
            "POST" to "/v1/voice/listen",
            "GET" to "/v1/voice/transcript",
        ).forEach { (method, path) ->
            val response = controller.handle(request(method, path, """{"goal":"打开测试应用"}"""))
            assertFalse("$method $path", response.json?.optString("error_code") == "UNSUPPORTED_IN_BRIDGE")
        }
    }

    @Test
    fun `registered standalone transcript route rejects POST`() {
        val response = controller().handle(request("POST", "/v1/voice/transcript"))
        assertEquals(405, response.status)
    }
}
