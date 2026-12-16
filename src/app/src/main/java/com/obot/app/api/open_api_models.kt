package com.obot.app.api

import java.io.InputStream
import org.json.JSONObject

/**
 * 一次开放 API 请求解析结果；普通端点 body 已按上限读入内存，
 * 媒体上传路由改走 [bodyStream] 流式直写存储（不整包进堆）。
 */
internal data class ApiHttpRequest(
    val method: String,
    val path: String,
    val query: Map<String, String>,
    val headers: Map<String, String>,
    val body: ByteArray,
    val remoteAddress: String,
    val bodyStream: InputStream? = null,
    val declaredBodyBytes: Long = 0L,
) {
    fun bodyJson(): JSONObject = if (body.isEmpty()) JSONObject() else JSONObject(String(body, Charsets.UTF_8))
}

/** 统一响应；二进制用于截图下载，其余一律 JSON。 */
internal data class ApiHttpResponse(
    val status: Int,
    val json: JSONObject? = null,
    val bytes: ByteArray? = null,
    val contentType: String = JSON_CONTENT_TYPE,
    val afterSend: (() -> Unit)? = null,
    /** 流式响应体（媒体下载）：服务端分块拷贝直写 socket，不整包进堆；消费后由服务端关闭。 */
    val stream: java.io.InputStream? = null,
    val streamSize: Long = -1L,
) {
    fun reason(): String = when (status) {
        200 -> "OK"
        201 -> "Created"
        202 -> "Accepted"
        204 -> "No Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        409 -> "Conflict"
        408 -> "Request Timeout"
        413 -> "Payload Too Large"
        429 -> "Too Many Requests"
        500 -> "Internal Server Error"
        501 -> "Not Implemented"
        503 -> "Service Unavailable"
        else -> "Error"
    }

    companion object {
        const val JSON_CONTENT_TYPE = "application/json; charset=utf-8"

        fun json(status: Int, body: JSONObject): ApiHttpResponse = ApiHttpResponse(status, json = body)

        fun ok(body: JSONObject = JSONObject().put("ok", true)): ApiHttpResponse = json(200, body)

        fun error(status: Int, message: String): ApiHttpResponse =
            json(status, JSONObject().put("ok", false).put("error", message))

        fun jpeg(bytes: ByteArray): ApiHttpResponse =
            ApiHttpResponse(200, bytes = bytes, contentType = "image/jpeg")
    }
}
