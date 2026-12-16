package com.obot.app.device

// 系统能力原语服务（t0198 自 StandaloneAgentHost 拆出）：相册媒体、受控文件、
// 通讯录/短信、Camera2 拍照、单次定位、直接拨号与屏幕常亮唤醒锁。
// 本服务不依赖 VLM/BLE 外设会话状态；宿主仅保留门面委托。
import android.Manifest
import android.app.KeyguardManager
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Telephony
import android.util.Log
import android.webkit.MimeTypeMap
import com.obot.app.agent.AndroidKeystoreSecretStore
import com.obot.app.agent.LocalAgentStore
import com.obot.app.api.ApiCameraCaptureResult
import com.obot.app.api.ApiFileDeleteResult
import com.obot.app.api.ApiFileUploadResult
import com.obot.app.api.ApiLocationResult
import com.obot.app.api.ApiMediaListResult
import com.obot.app.api.ApiMediaUploadResult
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

internal object DeviceCapabilityService {

    private const val TAG = "ObotDeviceCapability"

    @Volatile
    internal var externalStorageManagerChecker: () -> Boolean = { Environment.isExternalStorageManager() }

    @Volatile
    internal var cameraPhotoCapture: (Context) -> ByteArray? = { context ->
        Camera2Capture.capture(context)
    }

    @Volatile
    internal var currentLocationFetcher: (Context, Boolean) -> ApiLocationResult =
        { context, fine -> fetchCurrentLocationOnce(context, fine) }

    // ---- t0151 相册媒体推拉（MediaStore 受控面） ----

    private const val MEDIA_MAX_BYTES = 50L * 1024 * 1024
    private val mediaUploadSlot = AtomicBoolean(false)

    private data class MediaKind(
        val mime: String,
        val collection: android.net.Uri,
        val relativePath: String,
        val extension: String,
        val isVideo: Boolean,
    )

    private fun mediaKindFor(mime: String): MediaKind? = when (mime) {
        "image/jpeg" -> MediaKind(mime, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "Pictures/Obot", "jpg", false)
        "image/png" -> MediaKind(mime, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "Pictures/Obot", "png", false)
        "image/webp" -> MediaKind(mime, MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "Pictures/Obot", "webp", false)
        "video/mp4" -> MediaKind(mime, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "Movies/Obot", "mp4", true)
        else -> null
    }

    private fun sanitizeMediaDisplayName(raw: String?, extension: String): String {
        val base = raw?.substringAfterLast('/')?.substringAfterLast('\\')?.trim().orEmpty()
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .trim('.', '_')
        return if (base.isNotEmpty()) base else "obot_${System.currentTimeMillis()}.$extension"
    }

    /** 流式拷贝并计数；超出上限抛 IllegalStateException("TOO_LARGE")，供上传完整性校验与单测复用。 */
    internal fun copyMediaBounded(input: InputStream, out: java.io.OutputStream, maxBytes: Long): Long {
        val buffer = ByteArray(8 * 1024)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > maxBytes) throw IllegalStateException("TOO_LARGE")
            out.write(buffer, 0, read)
        }
        return total
    }

    internal fun uploadMedia(
        context: Context,
        input: InputStream,
        declaredBytes: Long,
        contentType: String?,
        fileName: String?,
    ): com.obot.app.api.ApiMediaUploadResult {
        val mime = contentType?.trim()?.lowercase().orEmpty()
        val kind = mediaKindFor(mime) ?: return com.obot.app.api.ApiMediaUploadResult(
            ok = false, errorCode = "UNSUPPORTED_MEDIA_TYPE", error = "不支持的媒体类型：${mime.ifBlank { "（缺失）" }}",
        )
        if (declaredBytes > MEDIA_MAX_BYTES) {
            return com.obot.app.api.ApiMediaUploadResult(
                ok = false, errorCode = "TOO_LARGE", error = "媒体超过 50 MiB 上限",
            )
        }
        if (!mediaUploadSlot.compareAndSet(false, true)) {
            return com.obot.app.api.ApiMediaUploadResult(
                ok = false, errorCode = "BUSY", error = "已有媒体上传在执行",
            )
        }
        val resolver = context.contentResolver
        var uri: android.net.Uri? = null
        try {
            val displayName = sanitizeMediaDisplayName(fileName, kind.extension)
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, kind.mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, kind.relativePath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            uri = resolver.insert(kind.collection, values) ?: return com.obot.app.api.ApiMediaUploadResult(
                ok = false, errorCode = "MEDIA_WRITE_FAILED", error = "相册写入创建失败",
            )
            val targetUri = uri
            val output = resolver.openOutputStream(targetUri, "w") ?: throw IllegalStateException("openOutputStream null")
            val written = output.use { out -> copyMediaBounded(input, out, MEDIA_MAX_BYTES) }
            if (written == 0L) {
                runCatching { resolver.delete(targetUri, null, null) }
                return com.obot.app.api.ApiMediaUploadResult(
                    ok = false, errorCode = "EMPTY_MEDIA", error = "上传内容为空",
                )
            }
            if (declaredBytes > 0 && written != declaredBytes) {
                runCatching { resolver.delete(targetUri, null, null) }
                return com.obot.app.api.ApiMediaUploadResult(
                    ok = false, errorCode = "MEDIA_WRITE_FAILED",
                    error = "上传不完整：声明 $declaredBytes 字节，实际 $written 字节",
                )
            }
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            if (resolver.update(targetUri, done, null, null) != 1) {
                runCatching { resolver.delete(targetUri, null, null) }
                return com.obot.app.api.ApiMediaUploadResult(
                    ok = false, errorCode = "MEDIA_WRITE_FAILED", error = "相册写入确认失败",
                )
            }
            return com.obot.app.api.ApiMediaUploadResult(
                ok = true,
                mediaId = ContentUris.parseId(targetUri),
                mimeType = kind.mime,
                sizeBytes = written,
                displayName = displayName,
                contentUri = targetUri.toString(),
            )
        } catch (error: IllegalStateException) {
            uri?.let { runCatching { resolver.delete(it, null, null) } }
            val code = if (error.message == "TOO_LARGE") "TOO_LARGE" else "MEDIA_WRITE_FAILED"
            val msg = if (code == "TOO_LARGE") "媒体超过 50 MiB 上限" else "媒体写入失败：${error.message}"
            return com.obot.app.api.ApiMediaUploadResult(ok = false, errorCode = code, error = msg)
        } catch (error: Exception) {
            uri?.let { runCatching { resolver.delete(it, null, null) } }
            return com.obot.app.api.ApiMediaUploadResult(
                ok = false, errorCode = "MEDIA_WRITE_FAILED", error = "媒体写入失败：${error.message ?: error.javaClass.simpleName}",
            )
        } finally {
            mediaUploadSlot.set(false)
        }
    }

    private fun mediaPermissionGranted(context: Context): (String) -> Boolean = { permission ->
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }

    private data class MediaRow(val id: Long, val name: String, val mime: String, val size: Long, val addedSec: Long, val kind: String)

    private fun queryMediaRows(
        resolver: android.content.ContentResolver,
        collection: android.net.Uri,
        kind: String,
        selection: String?,
        selectionArgs: Array<String>?,
        limit: Int,
    ): List<MediaRow> {
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_ADDED,
        )
        val rows = mutableListOf<MediaRow>()
        // minSdk=30 起使用 Bundle 查询参数传排序与条数上限，避免 Android 16 拒绝 sortOrder 中的 LIMIT token（t0226）。
        val queryArgs = Bundle().apply {
            putStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS, arrayOf(MediaStore.MediaColumns.DATE_ADDED))
            putInt(ContentResolver.QUERY_ARG_SORT_DIRECTION, ContentResolver.QUERY_SORT_DIRECTION_DESCENDING)
            putInt(ContentResolver.QUERY_ARG_LIMIT, limit)
            if (!selection.isNullOrBlank()) {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                if (selectionArgs != null) {
                    putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, selectionArgs)
                }
            }
        }
        resolver.query(collection, projection, queryArgs, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                rows += MediaRow(
                    id = cursor.getLong(0),
                    name = cursor.getString(1).orEmpty(),
                    mime = cursor.getString(2).orEmpty(),
                    size = cursor.getLong(3),
                    addedSec = cursor.getLong(4),
                    kind = kind,
                )
            }
        }
        return rows
    }

    internal fun listMedia(context: Context, limit: Int): com.obot.app.api.ApiMediaListResult {
        val capped = limit.coerceIn(1, 100)
        val granted = mediaPermissionGranted(context)
        // 无任何媒体权限时回 Missing，由控制层转统一缺权结构，禁止静默降级伪装（t0180）。
        val scope = com.obot.app.api.MediaPermissions.scope(granted, Build.VERSION.SDK_INT)
            ?: return com.obot.app.api.ApiMediaListResult.Missing("media_images")
        val resolver = context.contentResolver
        val rows = mutableListOf<MediaRow>()
        val degradedKinds = mutableSetOf<String>()
        val collections = listOf(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI to "image",
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI to "video",
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI to "audio",
        )
        for ((collection, kind) in collections) {
            try {
                rows += queryMediaRows(resolver, collection, kind, null, null, capped)
            } catch (_: SecurityException) {
                // 单集合无权只回退该集合为自有项，不清空其余已授权集合的条目；
                // 回退再失败则向上抛出，由控制层回 500，禁止吞错伪装空列表。
                degradedKinds += kind
                rows += queryMediaRows(
                    resolver, collection, kind,
                    "${MediaStore.MediaColumns.OWNER_PACKAGE_NAME} = ?",
                    arrayOf(context.packageName), capped,
                )
            }
        }
        // scope 据实标注：仅部分集合降级为 partial_visible，全集合降级才为 app_written_only。
        val effectiveScope = when {
            degradedKinds.size == collections.size -> "app_written_only"
            degradedKinds.isNotEmpty() && scope == "all_visible" -> "partial_visible"
            else -> scope
        }
        val items = org.json.JSONArray()
        rows.sortedByDescending { it.addedSec }.take(capped).forEach { row ->
            items.put(
                JSONObject()
                    .put("media_id", row.id)
                    .put("display_name", row.name)
                    .put("mime_type", row.mime)
                    .put("size_bytes", row.size)
                    .put("date_added_ms", row.addedSec * 1000L)
                    .put("kind", row.kind),
            )
        }
        return com.obot.app.api.ApiMediaListResult.Ready(
            JSONObject().put("ok", true).put("scope", effectiveScope).put("items", items)
        )
    }

    private fun mediaRow(
        context: Context,
        mediaId: Long,
    ): Triple<android.net.Uri, String, String>? {
        val resolver = context.contentResolver
        val projection = arrayOf(
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
            MediaStore.MediaColumns.SIZE,
        )
        for (collection in listOf(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, MediaStore.Video.Media.EXTERNAL_CONTENT_URI, MediaStore.Audio.Media.EXTERNAL_CONTENT_URI)) {
            val uri = ContentUris.withAppendedId(collection, mediaId)
            try {
                resolver.query(uri, projection, null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val size = cursor.getLong(3)
                        return Triple(
                            uri,
                            cursor.getString(0).orEmpty(),
                            (cursor.getString(2).orEmpty()) + "|" + cursor.getString(1).orEmpty() + "|" + size,
                        )
                    }
                }
            } catch (_: SecurityException) {
                return null
            }
        }
        return null
    }

    internal fun downloadMedia(
        context: Context,
        mediaId: Long,
    ): com.obot.app.api.ApiMediaDownloadResult {
        val granted = mediaPermissionGranted(context)
        val sdk = Build.VERSION.SDK_INT
        val resolver = context.contentResolver
        val projection = arrayOf(
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.OWNER_PACKAGE_NAME,
            MediaStore.MediaColumns.SIZE,
        )
        // 每集合结局：可见空游标（该类型权限齐备且无行）才可证明不存在；
        // 无权/部分授权/抛 SE 的集合记为不可见候选，全部无行时不得伪装 404。
        val invisibleCandidates = mutableListOf<String>()
        val collections = listOf(
            Triple(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                "media_images",
                "image/*",
            ),
            Triple(
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                "media_video",
                "video/*",
            ),
            Triple(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                "media_audio",
                "audio/*",
            ),
        )
        for ((collection, permissionId, fallbackMime) in collections) {
            val fullyVisible = granted(
                when (permissionId) {
                    "media_video" -> com.obot.app.api.MediaPermissions.videoPermission(sdk)
                    "media_audio" -> com.obot.app.api.MediaPermissions.audioPermission(sdk)
                    else -> com.obot.app.api.MediaPermissions.imagesPermission(sdk)
                }
            )
            val uri = ContentUris.withAppendedId(collection, mediaId)
            val row = try {
                resolver.query(uri, projection, null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        listOf(
                            cursor.getString(0).orEmpty(),
                            cursor.getString(1).orEmpty(),
                            cursor.getString(2).orEmpty(),
                            cursor.getLong(3).toString(),
                        )
                    } else {
                        null
                    }
                }
            } catch (_: SecurityException) {
                null
            }
            if (row == null) {
                if (!fullyVisible) invisibleCandidates += permissionId
                continue
            }
            val mime = row[0].ifBlank { fallbackMime }
            val selfWritten = row[2] == context.packageName
            if (!com.obot.app.api.MediaPermissions.canRead(granted, sdk, selfWritten, mime)) {
                return com.obot.app.api.ApiMediaDownloadResult.Missing(
                    com.obot.app.api.MediaPermissions.permissionIdForMime(mime)
                )
            }
            return try {
                val stream = resolver.openInputStream(uri)
                    ?: return com.obot.app.api.ApiMediaDownloadResult.NotFound
                com.obot.app.api.ApiMediaDownloadResult.Found(
                    com.obot.app.api.ApiMediaDownload(
                        stream = stream,
                        contentType = mime.ifBlank { "application/octet-stream" },
                        displayName = row[1],
                        sizeBytes = row[3].toLongOrNull() ?: -1L,
                    )
                )
            } catch (_: SecurityException) {
                com.obot.app.api.ApiMediaDownloadResult.Missing(
                    com.obot.app.api.MediaPermissions.permissionIdForMime(mime)
                )
            } catch (_: Exception) {
                com.obot.app.api.ApiMediaDownloadResult.NotFound
            }
        }
        val missing = invisibleCandidates.firstOrNull()
        return if (missing != null) {
            com.obot.app.api.ApiMediaDownloadResult.Missing(missing)
        } else {
            com.obot.app.api.ApiMediaDownloadResult.NotFound
        }
    }

    internal fun deleteMedia(context: Context, mediaId: Long): Boolean {
        val (uri, _, ownerAndRest) = mediaRow(context, mediaId) ?: return false
        if (ownerAndRest.substringBefore('|') != context.packageName) return false
        return runCatching { context.contentResolver.delete(uri, null, null) > 0 }.getOrDefault(false)
    }

    // ---- t0156 局域网文件上传（公共 Download 目录） ----

    const val FILE_MAX_BYTES: Long = 256L * 1024 * 1024
    private const val FILE_TOO_LARGE_MESSAGE = "文件超过 256 MiB 上限"
    const val FILE_IDLE_TIMEOUT_MS: Long = 15_000L
    const val FILE_TOTAL_TIMEOUT_MS: Long = 600_000L
    private val fileUploadSlot = AtomicBoolean(false)

    /**
     * 文件流拷贝：固定缓冲分块直写，执法单文件上限、空闲读超时与传输总时限；
     * 超限/超时以 IllegalStateException 携带稳定码（TOO_LARGE / IDLE_TIMEOUT / TOTAL_TIMEOUT）。
     */
    internal fun copyFileBounded(
        input: InputStream,
        out: java.io.OutputStream,
        maxBytes: Long,
        idleTimeoutMs: Long,
        totalTimeoutMs: Long,
        nanoTime: () -> Long = System::nanoTime,
    ): Long {
        val buffer = ByteArray(8 * 1024)
        var total = 0L
        val startedNs = nanoTime()
        var lastReadNs = startedNs
        while (true) {
            val read = try {
                input.read(buffer)
            } catch (timeout: java.net.SocketTimeoutException) {
                // 纯停顿先被 socket 读超时打断：按已流逝时间归类为总时限或空闲超时，而非笼统写失败。
                val nowNs = nanoTime()
                throw IllegalStateException(
                    if (nowNs - startedNs > totalTimeoutMs * 1_000_000L) "TOTAL_TIMEOUT" else "IDLE_TIMEOUT",
                )
            }
            val nowNs = nanoTime()
            if (nowNs - lastReadNs > idleTimeoutMs * 1_000_000L) throw IllegalStateException("IDLE_TIMEOUT")
            if (nowNs - startedNs > totalTimeoutMs * 1_000_000L) throw IllegalStateException("TOTAL_TIMEOUT")
            if (read < 0) break
            lastReadNs = nowNs
            total += read
            if (total > maxBytes) throw IllegalStateException("TOO_LARGE")
            out.write(buffer, 0, read)
        }
        return total
    }

    private fun fileUploadFailed(code: String, message: String) =
        com.obot.app.api.ApiFileUploadResult(ok = false, errorCode = code, error = message)

    private fun isValidUploadFileName(name: String): Boolean =
        name.isNotEmpty() && name != "." && name != ".." && !name.contains('/') &&
            !name.contains('\\') && name.none { it.code < 0x20 || it.code in 0x7F..0x9F }

    /** 两条上传路径共用的前置校验：长度与文件名，返失败结果或 null（通过）。 */
    private fun validateUploadRequest(
        declaredBytes: Long,
        fileName: String?,
    ): com.obot.app.api.ApiFileUploadResult? {
        if (declaredBytes <= 0L) {
            return fileUploadFailed("INVALID_CONTENT_LENGTH", "缺少或无效的 Content-Length")
        }
        if (declaredBytes > FILE_MAX_BYTES) {
            return fileUploadFailed("TOO_LARGE", FILE_TOO_LARGE_MESSAGE)
        }
        if (!isValidUploadFileName(fileName?.trim().orEmpty())) {
            return fileUploadFailed("INVALID_FILE_NAME", "无效文件名或文件名包含路径")
        }
        return null
    }

    /** 单槽位守卫：两条上传路径共用同一互斥与 BUSY 回执。 */
    private fun withFileUploadSlot(block: () -> com.obot.app.api.ApiFileUploadResult): com.obot.app.api.ApiFileUploadResult {
        if (!fileUploadSlot.compareAndSet(false, true)) {
            return fileUploadFailed("BUSY", "已有文件上传在执行")
        }
        try {
            return block()
        } finally {
            fileUploadSlot.set(false)
        }
    }

    /** 有界拷贝异常的统一错误映射（两条路径共用）。 */
    private fun mapFileCopyFailure(error: Exception): com.obot.app.api.ApiFileUploadResult =
        if (error is IllegalStateException) {
            when (error.message) {
                "TOO_LARGE" -> fileUploadFailed("TOO_LARGE", FILE_TOO_LARGE_MESSAGE)
                "IDLE_TIMEOUT" -> fileUploadFailed("FILE_IDLE_TIMEOUT", "文件传输空闲超时，已中止")
                "TOTAL_TIMEOUT" -> fileUploadFailed("FILE_TOTAL_TIMEOUT", "文件传输总时限已到，已中止")
                else -> fileUploadFailed("FILE_WRITE_FAILED", "文件写入失败：${error.message}")
            }
        } else {
            fileUploadFailed(
                "FILE_WRITE_FAILED",
                "文件写入失败：${error.message ?: error.javaClass.simpleName}",
            )
        }

    internal fun sanitizeFileMime(contentType: String?): String {
        val mime = contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        return if (Regex("^[a-z0-9!#$&^_.+-]+/[a-z0-9!#$&^_.+-]+$").matches(mime)) mime else "application/octet-stream"
    }

    internal fun uploadFile(
        context: Context,
        input: InputStream,
        declaredBytes: Long,
        contentType: String?,
        fileName: String?,
        idleTimeoutMs: Long = FILE_IDLE_TIMEOUT_MS,
        totalTimeoutMs: Long = FILE_TOTAL_TIMEOUT_MS,
    ): com.obot.app.api.ApiFileUploadResult {
        validateUploadRequest(declaredBytes, fileName)?.let { return it }
        val name = fileName?.trim().orEmpty()
        return withFileUploadSlot {
            val mime = sanitizeFileMime(contentType)
            val resolver = context.contentResolver
            var uri: android.net.Uri? = null
            try {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return@withFileUploadSlot fileUploadFailed("FILE_WRITE_FAILED", "下载目录写入创建失败")
                val targetUri = uri
                val output = resolver.openOutputStream(targetUri, "w") ?: throw IllegalStateException("openOutputStream null")
                val written = output.use { out ->
                    copyFileBounded(input, out, FILE_MAX_BYTES, idleTimeoutMs, totalTimeoutMs)
                }
                if (written == 0L) {
                    runCatching { resolver.delete(targetUri, null, null) }
                    return@withFileUploadSlot fileUploadFailed("EMPTY_FILE", "上传内容为空")
                }
                if (written != declaredBytes) {
                    runCatching { resolver.delete(targetUri, null, null) }
                    return@withFileUploadSlot fileUploadFailed("FILE_WRITE_FAILED", "上传不完整：声明 $declaredBytes 字节，实际 $written 字节")
                }
                val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                if (resolver.update(targetUri, done, null, null) != 1) {
                    runCatching { resolver.delete(targetUri, null, null) }
                    return@withFileUploadSlot fileUploadFailed("FILE_WRITE_FAILED", "下载目录写入确认失败")
                }
                // 同名文件由 MediaProvider 独立命名；回读实际显示名与磁盘路径并登记自有公共文件（t0226 读删分离）。
                var actualName = name
                var dataPath: String? = null
                runCatching {
                    resolver.query(
                        targetUri,
                        arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.DATA),
                        null, null, null,
                    )?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            actualName = cursor.getString(0).orEmpty().ifBlank { name }
                            dataPath = cursor.getString(1)?.trim()?.takeIf { it.isNotEmpty() }
                        }
                    }
                }
                val publicRoot = publicStorageRootDir()
                val publicDownloadDir = File(publicRoot, Environment.DIRECTORY_DOWNLOADS)
                val targetFile = dataPath?.let(::File) ?: File(publicDownloadDir, actualName)
                val relPath = relativePathUnderRoot("public", publicRoot, targetFile)
                    ?: "public/${Environment.DIRECTORY_DOWNLOADS}/$actualName"
                try {
                    recordOwnedPublicUpload(context, targetFile.canonicalPath, targetUri.toString())
                } catch (error: Exception) {
                    Log.w(TAG, "登记公共上传台账失败: ${error.javaClass.simpleName}")
                }
                com.obot.app.api.ApiFileUploadResult(
                    ok = true,
                    displayName = actualName,
                    mimeType = mime,
                    sizeBytes = written,
                    contentUri = targetUri.toString(),
                    path = relPath,
                )
            } catch (error: Exception) {
                uri?.let { runCatching { resolver.delete(it, null, null) } }
                mapFileCopyFailure(error)
            }
        }
    }

    // ---- t0183 / t0226 受控文件根目录（app 专属免权 / public 外部存储根须所有文件访问，读删分离） ----

    private val ownedUploadsLock = Any()

    private fun ownedPublicUploadsLedger(context: Context): File =
        File(context.filesDir, "managed_public_uploads.json")

    private fun readOwnedPublicUploadsLocked(context: Context): JSONObject {
        val file = ownedPublicUploadsLedger(context)
        if (!file.isFile) return JSONObject()
        return try {
            JSONObject(file.readText(Charsets.UTF_8))
        } catch (error: Exception) {
            Log.w(TAG, "读取公共上传台账失败，已按空台账处理: ${error.javaClass.simpleName}")
            JSONObject()
        }
    }

    private fun writeOwnedPublicUploadsLocked(context: Context, json: JSONObject) {
        val file = ownedPublicUploadsLedger(context)
        val dir = file.parentFile ?: throw IOException("公共上传台账目录不存在")
        dir.mkdirs()
        var temp: File? = null
        try {
            temp = File.createTempFile(".managed-public-uploads-", ".tmp", dir)
            java.io.FileOutputStream(temp).use { out ->
                out.write(json.toString().toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            temp = null
        } finally {
            temp?.delete()
        }
    }

    private fun recordOwnedPublicUpload(context: Context, canonicalPath: String, contentUri: String) {
        synchronized(ownedUploadsLock) {
            val ledger = readOwnedPublicUploadsLocked(context)
            ledger.put(canonicalPath, JSONObject().put("uri", contentUri))
            writeOwnedPublicUploadsLocked(context, ledger)
        }
    }

    private fun ownedPublicUploadUri(context: Context, canonicalPath: String): String? {
        synchronized(ownedUploadsLock) {
            val ledger = readOwnedPublicUploadsLocked(context)
            val entry = ledger.optJSONObject(canonicalPath) ?: return null
            return entry.optString("uri", "")
        }
    }

    private fun removeOwnedPublicUpload(context: Context, canonicalPath: String) {
        synchronized(ownedUploadsLock) {
            val ledger = readOwnedPublicUploadsLocked(context)
            if (ledger.has(canonicalPath)) {
                ledger.remove(canonicalPath)
                try {
                    writeOwnedPublicUploadsLocked(context, ledger)
                } catch (error: Exception) {
                    Log.w(TAG, "清理公共上传台账失败: ${error.javaClass.simpleName}")
                }
            }
        }
    }

    private fun appFilesDownloadDir(context: Context, createIfMissing: Boolean = false): File {
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: File(context.filesDir, "Download")
        if (createIfMissing) dir.mkdirs()
        return dir
    }

    private fun publicStorageRootDir(): File = Environment.getExternalStorageDirectory()

    private sealed interface ManagedPathResolution {
        data class Resolved(
            val root: String,
            val rootDir: File,
            val rawFile: File,
            val canonicalFile: File,
            val isRoot: Boolean,
        ) : ManagedPathResolution
        data class Missing(val permissionId: String) : ManagedPathResolution
        data class Invalid(val message: String) : ManagedPathResolution
    }

    private fun isPathWithinRoot(rootDir: File, rawTarget: File, rootCanon: String): Boolean = try {
        val rootNorm = rootDir.toPath().normalize()
        val resolving = HashSet<java.nio.file.Path>()

        fun verifyPath(start: java.nio.file.Path, depth: Int): Boolean {
            if (depth > 40) return false
            val normalized = start.normalize()
            if (!resolving.add(normalized)) return false
            try {
                val canon = normalized.toFile().canonicalPath
                if (canon != rootCanon && !canon.startsWith(rootCanon + File.separator)) {
                    return false
                }
                var cursor: java.nio.file.Path? = normalized
                while (cursor != null && cursor != rootNorm) {
                    if (Files.isSymbolicLink(cursor)) {
                        val linked = Files.readSymbolicLink(cursor)
                        val resolved = if (linked.isAbsolute) linked else cursor.parent.resolve(linked)
                        if (!verifyPath(resolved, depth + 1)) return false
                    }
                    cursor = cursor.parent
                }
                return true
            } finally {
                resolving.remove(normalized)
            }
        }

        verifyPath(rawTarget.toPath(), 0)
    } catch (_: InvalidPathException) {
        false
    } catch (_: IOException) {
        false
    }

    private fun canonicalPathOrNull(file: File): String? = try {
        file.canonicalPath
    } catch (_: IOException) {
        null
    } catch (_: InvalidPathException) {
        null
    }

    private fun relativePathUnderRoot(root: String, rootDir: File, target: File): String? {
        val rootCanon = rootDir.canonicalPath
        val targetCanon = target.canonicalPath
        if (targetCanon == rootCanon) return root
        if (!targetCanon.startsWith(rootCanon + File.separator)) return null
        val rel = targetCanon.removePrefix(rootCanon).trimStart(File.separatorChar)
        return if (rel.isEmpty()) root else "$root/$rel"
    }

    /** 路径须以 app/ 或 public/ 开头；public 根先验权零副作用；规范化与符号链接均不得出根目录。 */
    private fun resolveManagedPath(
        context: Context,
        path: String,
        createAppRootIfNeeded: Boolean = false,
    ): ManagedPathResolution {
        val trimmed = path.trim().trimStart('/')
        if (trimmed.contains('\u0000')) {
            return ManagedPathResolution.Invalid("路径包含非法字符")
        }
        val root: String
        val rest: String
        when {
            trimmed == "app" || trimmed.startsWith("app/") -> {
                root = "app"
                rest = trimmed.removePrefix("app").trimStart('/')
            }
            trimmed == "public" || trimmed.startsWith("public/") -> {
                root = "public"
                rest = trimmed.removePrefix("public").trimStart('/')
            }
            else -> return ManagedPathResolution.Invalid("路径必须以 app/ 或 public/ 开头")
        }
        if (root == "public" && !externalStorageManagerChecker()) {
            return ManagedPathResolution.Missing("files_all")
        }
        val rootDir = if (root == "app") {
            appFilesDownloadDir(context, createIfMissing = createAppRootIfNeeded && rest.isEmpty())
        } else {
            publicStorageRootDir()
        }
        val rootCanon = canonicalPathOrNull(rootDir)
            ?: return ManagedPathResolution.Invalid("路径不可解析")
        val rawTarget = if (rest.isEmpty()) rootDir else File(rootDir, rest)
        if (!isPathWithinRoot(rootDir, rawTarget, rootCanon)) {
            return ManagedPathResolution.Invalid("路径超出允许根目录")
        }
        val canonPath = canonicalPathOrNull(rawTarget)
            ?: return ManagedPathResolution.Invalid("路径不可解析")
        val canonFile = File(canonPath)
        val isRoot = rest.isEmpty() || canonPath == rootCanon
        return ManagedPathResolution.Resolved(root, rootDir, rawTarget, canonFile, isRoot)
    }

    internal fun listManagedFiles(
        context: Context,
        path: String,
        limit: Int,
    ): com.obot.app.api.ApiFilesListResult {
        val resolved = when (val r = resolveManagedPath(context, path, createAppRootIfNeeded = true)) {
            is ManagedPathResolution.Resolved -> r
            is ManagedPathResolution.Missing -> return com.obot.app.api.ApiFilesListResult.Missing(r.permissionId)
            is ManagedPathResolution.Invalid -> return com.obot.app.api.ApiFilesListResult.InvalidPath(r.message)
        }
        val dir = resolved.canonicalFile
        if (!dir.exists()) {
            return com.obot.app.api.ApiFilesListResult.NotFound
        }
        if (!dir.isDirectory) {
            return com.obot.app.api.ApiFilesListResult.InvalidPath("路径不是目录")
        }
        val rootCanon = resolved.rootDir.canonicalPath
        val children = dir.listFiles()
            ?: return com.obot.app.api.ApiFilesListResult.Failed("目录不可读")
        // 符号链接条目规范化或目标在根外者整条省略，不回显根外路径与元数据。
        val eligible = children.filter { child ->
            isPathWithinRoot(resolved.rootDir, child, rootCanon)
        }.sortedBy { it.name }
        val capped = limit.coerceIn(1, 500)
        val baseRel = relativePathUnderRoot(resolved.root, resolved.rootDir, dir) ?: resolved.root
        val entries = JSONArray()
        eligible.take(capped).forEach { child ->
            val entryPath = if (baseRel == resolved.root) {
                "${resolved.root}/${child.name}"
            } else {
                "$baseRel/${child.name}"
            }
            entries.put(
                JSONObject()
                    .put("name", child.name)
                    .put("path", entryPath)
                    .put("is_dir", child.isDirectory)
                    .put("size_bytes", if (child.isFile) child.length() else 0L)
                    .put("modified_ms", child.lastModified()),
            )
        }
        return com.obot.app.api.ApiFilesListResult.Ready(
            JSONObject()
                .put("ok", true)
                .put("root", resolved.root)
                .put("path", baseRel)
                .put("total", eligible.size)
                .put("truncated", eligible.size > capped)
                .put("entries", entries),
        )
    }

    internal fun readManagedFile(
        context: Context,
        path: String,
    ): com.obot.app.api.ApiFileReadResult {
        val resolved = when (val r = resolveManagedPath(context, path)) {
            is ManagedPathResolution.Resolved -> r
            is ManagedPathResolution.Missing -> return com.obot.app.api.ApiFileReadResult.Missing(r.permissionId)
            is ManagedPathResolution.Invalid -> return com.obot.app.api.ApiFileReadResult.InvalidPath(r.message)
        }
        val file = resolved.canonicalFile
        if (!file.exists()) return com.obot.app.api.ApiFileReadResult.NotFound
        if (!file.isFile) {
            return com.obot.app.api.ApiFileReadResult.InvalidPath("路径不是文件")
        }
        val ext = file.extension.lowercase()
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        val stream = try {
            java.io.FileInputStream(file)
        } catch (_: SecurityException) {
            // 免权 app 根不可读不回 files_all 误导授权流；仅公共根映射缺权。
            return if (resolved.root == "public") {
                com.obot.app.api.ApiFileReadResult.Missing("files_all")
            } else {
                com.obot.app.api.ApiFileReadResult.InvalidPath("文件不可读")
            }
        } catch (_: java.io.FileNotFoundException) {
            return com.obot.app.api.ApiFileReadResult.NotFound
        } catch (_: Exception) {
            return com.obot.app.api.ApiFileReadResult.NotFound
        }
        return com.obot.app.api.ApiFileReadResult.Found(stream, mime, file.length())
    }

    private data class DeletableTarget(
        val rawPath: java.nio.file.Path,
        val canonicalPath: String,
        val removeFromLedger: Boolean,
    )

    private sealed interface DeletePreparation {
        data class Ready(val target: DeletableTarget) : DeletePreparation
        data class Rejected(val result: ApiFileDeleteResult) : DeletePreparation
    }

    /** 删前校验并确认公共文件自有权；只读或记录缺失清理副作用均在此收口。 */
    private fun prepareManagedFileDelete(
        context: Context,
        resolved: ManagedPathResolution.Resolved,
    ): DeletePreparation {
        if (resolved.isRoot) {
            return DeletePreparation.Rejected(ApiFileDeleteResult.InvalidPath("不支持删除根目录"))
        }
        val rawPath = resolved.rawFile.toPath()
        val existsNoFollow = Files.exists(rawPath, LinkOption.NOFOLLOW_LINKS)
        if (!existsNoFollow && !resolved.canonicalFile.exists()) {
            if (resolved.root == "public") {
                removeOwnedPublicUpload(context, resolved.canonicalFile.canonicalPath)
            }
            return DeletePreparation.Rejected(ApiFileDeleteResult.NotFound)
        }
        if (Files.isDirectory(rawPath, LinkOption.NOFOLLOW_LINKS) || resolved.canonicalFile.isDirectory) {
            return DeletePreparation.Rejected(ApiFileDeleteResult.InvalidPath("不支持删除目录，仅允许删除单个文件"))
        }
        if (Files.isSymbolicLink(rawPath)) {
            return DeletePreparation.Rejected(ApiFileDeleteResult.InvalidPath("不支持删除符号链接"))
        }
        if (!resolved.canonicalFile.isFile) {
            return DeletePreparation.Rejected(ApiFileDeleteResult.InvalidPath("路径不是文件"))
        }
        val targetCanon = resolved.canonicalFile.canonicalPath
        if (resolved.root == "public") {
            val recordedUri = ownedPublicUploadUri(context, targetCanon)
                ?: return DeletePreparation.Rejected(
                    ApiFileDeleteResult.Forbidden("仅允许删除由欧宝上传的公共文件，禁止删除原有用户文件"),
                )
            if (recordedUri.isNotBlank()) {
                runCatching { context.contentResolver.delete(Uri.parse(recordedUri), null, null) }
            }
            return DeletePreparation.Ready(DeletableTarget(rawPath, targetCanon, removeFromLedger = true))
        }
        return DeletePreparation.Ready(DeletableTarget(rawPath, targetCanon, removeFromLedger = false))
    }

    internal fun deleteManagedFile(
        context: Context,
        path: String,
    ): ApiFileDeleteResult {
        val resolved = when (val r = resolveManagedPath(context, path)) {
            is ManagedPathResolution.Resolved -> r
            is ManagedPathResolution.Missing -> return ApiFileDeleteResult.Missing(r.permissionId)
            is ManagedPathResolution.Invalid -> return ApiFileDeleteResult.InvalidPath(r.message)
        }
        val target = when (val prepared = prepareManagedFileDelete(context, resolved)) {
            is DeletePreparation.Ready -> prepared.target
            is DeletePreparation.Rejected -> return prepared.result
        }
        return try {
            Files.deleteIfExists(target.rawPath)
            if (target.removeFromLedger) {
                removeOwnedPublicUpload(context, target.canonicalPath)
            }
            val relPath = relativePathUnderRoot(resolved.root, resolved.rootDir, resolved.canonicalFile)
                ?: path.trim().trimStart('/')
            ApiFileDeleteResult.Deleted(relPath)
        } catch (_: SecurityException) {
            if (resolved.root == "public") {
                ApiFileDeleteResult.Missing("files_all")
            } else {
                ApiFileDeleteResult.Failed("文件删除被拒绝")
            }
        } catch (error: Exception) {
            ApiFileDeleteResult.Failed("文件删除失败：${error.message ?: error.javaClass.simpleName}")
        }
    }

    /** 写 App 专属下载目录；同目录临时文件落盘校验后原子替换，失败不伤上一版好文件。 */
    internal fun writeAppFile(
        context: Context,
        input: java.io.InputStream,
        declaredBytes: Long,
        contentType: String?,
        fileName: String?,
    ): com.obot.app.api.ApiFileUploadResult {
        validateUploadRequest(declaredBytes, fileName)?.let { return it }
        val name = fileName?.trim().orEmpty()
        return withFileUploadSlot {
            val mime = sanitizeFileMime(contentType)
            val dir = appFilesDownloadDir(context, createIfMissing = true)
            val target = File(dir, name)
            var temp: File? = null
            var replaced = false
            try {
                temp = File.createTempFile(".upload-", ".tmp", dir)
                val written = temp.outputStream().use { out ->
                    copyFileBounded(input, out, FILE_MAX_BYTES, FILE_IDLE_TIMEOUT_MS, FILE_TOTAL_TIMEOUT_MS)
                }
                if (written == 0L) {
                    return@withFileUploadSlot fileUploadFailed("EMPTY_FILE", "上传内容为空")
                }
                if (written != declaredBytes) {
                    return@withFileUploadSlot fileUploadFailed(
                        "FILE_WRITE_FAILED",
                        "上传不完整：声明 $declaredBytes 字节，实际 $written 字节",
                    )
                }
                try {
                    Files.move(
                        temp.toPath(), target.toPath(),
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                    Files.move(
                        temp.toPath(), target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                    )
                }
                replaced = true
                com.obot.app.api.ApiFileUploadResult(
                    ok = true,
                    displayName = name,
                    mimeType = mime,
                    sizeBytes = written,
                    contentUri = "",
                    path = "app/$name",
                )
            } catch (error: Exception) {
                mapFileCopyFailure(error)
            } finally {
                if (!replaced) temp?.delete()
            }
        }
    }

    internal fun queryContacts(
        context: Context,
        query: String?,
        limit: Int,
        offset: Int,
    ): com.obot.app.api.ApiContactsResult {
        if (context.checkSelfPermission(Manifest.permission.READ_CONTACTS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return com.obot.app.api.ApiContactsResult.Missing("contacts_read")
        }
        val cappedLimit = limit.coerceIn(1, 200)
        val safeOffset = offset.coerceAtLeast(0)
        val term = query?.trim().orEmpty()
        val selection = if (term.isEmpty()) {
            null
        } else {
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} LIKE ? OR " +
                "${ContactsContract.CommonDataKinds.Phone.NUMBER} LIKE ?"
        }
        val args = if (term.isEmpty()) null else arrayOf("%$term%", "%$term%")
        val cursor = context.contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            arrayOf(
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER,
            ),
            selection, args,
            "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC",
        ) ?: return com.obot.app.api.ApiContactsResult.Failed("通讯录查询失败")
        val items = JSONArray()
        cursor.use {
            // 空号码行不计入 total 也不占分页名额；只保留窗口行，不全量驻留。
            var total = 0
            var taken = 0
            while (it.moveToNext()) {
                val name = it.getString(0).orEmpty()
                val number = it.getString(1).orEmpty()
                if (number.isBlank()) continue
                val index = total++
                if (index < safeOffset) continue
                if (taken++ >= cappedLimit) continue
                items.put(JSONObject().put("name", name).put("number", number))
            }
            return com.obot.app.api.ApiContactsResult.Ready(
                JSONObject()
                    .put("ok", true)
                    .put("total", total)
                    .put("limit", cappedLimit)
                    .put("offset", safeOffset)
                    .put("contacts", items),
            )
        }
    }

    internal fun querySms(
        context: Context,
        limit: Int,
        offset: Int,
    ): com.obot.app.api.ApiSmsResult {
        if (context.checkSelfPermission(Manifest.permission.READ_SMS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return com.obot.app.api.ApiSmsResult.Missing("sms_read")
        }
        val cappedLimit = limit.coerceIn(1, 200)
        val safeOffset = offset.coerceAtLeast(0)
        val cursor = context.contentResolver.query(
            Telephony.Sms.Inbox.CONTENT_URI,
            arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.DATE, Telephony.Sms.BODY),
            null, null,
            "${Telephony.Sms.DATE} DESC",
        ) ?: return com.obot.app.api.ApiSmsResult.Failed("短信查询失败")
        val items = JSONArray()
        cursor.use {
            val total = it.count
            var index = 0
            var taken = 0
            while (it.moveToNext()) {
                if (index++ < safeOffset) continue
                if (taken++ >= cappedLimit) break
                items.put(
                    JSONObject()
                        .put("address", it.getString(0).orEmpty())
                        .put("date_ms", it.getLong(1))
                        .put("body", it.getString(2).orEmpty()),
                )
            }
            return com.obot.app.api.ApiSmsResult.Ready(
                JSONObject()
                    .put("ok", true)
                    .put("total", total)
                    .put("limit", cappedLimit)
                    .put("offset", safeOffset)
                    .put("messages", items),
            )
        }
    }

    // ---- t0184 相机拍照 / 单次定位 / 直接拨号 ----

    /** 无预览静默拍照：Camera2 哑纹理会话 + ImageReader 单帧 JPEG，超时即失败。 */
    private object Camera2Capture {
        fun capture(context: Context): ByteArray? {
            val manager = context.getSystemService(CameraManager::class.java) ?: return null
            val cameraId = manager.cameraIdList.firstOrNull { id ->
                manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
            } ?: manager.cameraIdList.firstOrNull() ?: return null
            val thread = HandlerThread("obot-camera-capture").apply { start() }
            val handler = Handler(thread.looper)
            val latch = java.util.concurrent.CountDownLatch(1)
            val bytesRef = java.util.concurrent.atomic.AtomicReference<ByteArray?>()
            val deviceRef = java.util.concurrent.atomic.AtomicReference<CameraDevice?>()
            val sessionRef = java.util.concurrent.atomic.AtomicReference<CameraCaptureSession?>()
            val surfaceRef = java.util.concurrent.atomic.AtomicReference<Surface?>()
            val readerRef = java.util.concurrent.atomic.AtomicReference<ImageReader?>()
            val textureRef = java.util.concurrent.atomic.AtomicReference<SurfaceTexture?>()
            val closed = java.util.concurrent.atomic.AtomicBoolean(false)
            try {
                val charact = manager.getCameraCharacteristics(cameraId)
                val map = charact.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
                val sizes = map.getOutputSizes(android.graphics.ImageFormat.JPEG)
                val size = sizes?.filter { it.width <= 1920 && it.height <= 1920 }
                    ?.maxByOrNull { it.width * it.height } ?: sizes?.firstOrNull() ?: return null
                val imageReader = ImageReader.newInstance(size.width, size.height, android.graphics.ImageFormat.JPEG, 1)
                readerRef.set(imageReader)
                val surfaceTexture = SurfaceTexture(0).apply { setDefaultBufferSize(size.width, size.height) }
                textureRef.set(surfaceTexture)
                val previewSurface = Surface(surfaceTexture)
                surfaceRef.set(previewSurface)
                imageReader.setOnImageAvailableListener({ reader ->
                    val image = reader.acquireLatestImage() ?: return@setOnImageAvailableListener
                    try {
                        val buffer = image.planes[0].buffer
                        val bytes = ByteArray(buffer.remaining())
                        buffer.get(bytes)
                        bytesRef.set(bytes)
                    } finally {
                        image.close()
                        latch.countDown()
                    }
                }, handler)
                manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        deviceRef.set(camera)
                        if (closed.get()) {
                            // 超时已收尾后迟到的打开回调：立即关闭迟到设备，不泄漏相机。
                            runCatching { camera.close() }
                            latch.countDown()
                            return
                        }
                        runCatching {
                            camera.createCaptureSession(
                                listOf(previewSurface, imageReader.surface),
                                object : CameraCaptureSession.StateCallback() {
                                    override fun onConfigured(session: CameraCaptureSession) {
                                        sessionRef.set(session)
                                        if (closed.get()) {
                                            runCatching { session.close() }
                                            latch.countDown()
                                            return
                                        }
                                        runCatching {
                                            val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                                                addTarget(imageReader.surface)
                                                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                                                set(CaptureRequest.JPEG_ORIENTATION, 0)
                                            }.build()
                                            session.capture(request, null, handler)
                                        }.onFailure { latch.countDown() }
                                    }
                                    override fun onConfigureFailed(session: CameraCaptureSession) {
                                        latch.countDown()
                                    }
                                },
                                handler,
                            )
                        }.onFailure { latch.countDown() }
                    }
                    override fun onDisconnected(camera: CameraDevice) {
                        runCatching { camera.close() }
                        latch.countDown()
                    }
                    override fun onError(camera: CameraDevice, error: Int) {
                        runCatching { camera.close() }
                        latch.countDown()
                    }
                }, handler)
                latch.await(10, java.util.concurrent.TimeUnit.SECONDS)
                return bytesRef.get()
            } catch (_: Exception) {
                return null
            } finally {
                closed.set(true)
                runCatching { sessionRef.get()?.close() }
                runCatching { deviceRef.get()?.close() }
                runCatching { surfaceRef.get()?.release() }
                runCatching { readerRef.get()?.close() }
                runCatching { textureRef.get()?.release() }
                thread.quitSafely()
            }
        }
    }

    internal fun capturePhoto(context: Context): com.obot.app.api.ApiCameraCaptureResult {
        if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            return com.obot.app.api.ApiCameraCaptureResult.Missing("camera_capture")
        }
        val bytes = runCatching { cameraPhotoCapture(context) }.getOrNull()
            ?: return com.obot.app.api.ApiCameraCaptureResult.Failed("拍照失败：未取得图像帧")
        if (bytes.isEmpty()) {
            return com.obot.app.api.ApiCameraCaptureResult.Failed("拍照失败：图像为空")
        }
        val name = "capture-" + System.currentTimeMillis() + ".jpg"
        val target = File(appFilesDownloadDir(context), name)
        return try {
            target.writeBytes(bytes)
            com.obot.app.api.ApiCameraCaptureResult.Captured("app/$name", bytes.size.toLong())
        } catch (error: Exception) {
            target.delete()
            com.obot.app.api.ApiCameraCaptureResult.Failed(
                "拍照落盘失败：${error.message ?: error.javaClass.simpleName}"
            )
        }
    }

    /** 单次定位取数：融合优先（精确定位），超时无修复即 Unavailable。 */

    internal fun fetchCurrentLocationOnce(
        context: Context,
        fine: Boolean,
    ): com.obot.app.api.ApiLocationResult {
        val manager = context.getSystemService(LocationManager::class.java)
            ?: return com.obot.app.api.ApiLocationResult.Unavailable("定位服务不可用")
        val provider = when {
            fine && manager.allProviders.contains(LocationManager.FUSED_PROVIDER) ->
                LocationManager.FUSED_PROVIDER
            fine && manager.allProviders.contains(LocationManager.GPS_PROVIDER) ->
                LocationManager.GPS_PROVIDER
            else -> LocationManager.NETWORK_PROVIDER
        }
        val latch = java.util.concurrent.CountDownLatch(1)
        val resultRef = java.util.concurrent.atomic.AtomicReference<Location?>()
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        val cancellation = android.os.CancellationSignal()
        try {
            manager.getCurrentLocation(provider, cancellation, executor) { location ->
                resultRef.set(location)
                latch.countDown()
            }
            if (!latch.await(10, java.util.concurrent.TimeUnit.SECONDS)) {
                cancellation.cancel()
                return com.obot.app.api.ApiLocationResult.Unavailable("定位超时：未取得位置修复")
            }
        } catch (error: Exception) {
            cancellation.cancel()
            return com.obot.app.api.ApiLocationResult.Unavailable(
                "定位失败：${error.message ?: error.javaClass.simpleName}"
            )
        } finally {
            executor.shutdownNow()
        }
        val location = resultRef.get()
            ?: return com.obot.app.api.ApiLocationResult.Unavailable("定位超时：未取得位置修复")
        return com.obot.app.api.ApiLocationResult.Located(
            latitude = location.latitude,
            longitude = location.longitude,
            accuracyMeters = location.accuracy,
            timeMs = location.time,
        )
    }

    internal fun currentLocation(context: Context): com.obot.app.api.ApiLocationResult {
        val fine = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val coarse = context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) {
            return com.obot.app.api.ApiLocationResult.Missing("location_fine")
        }
        val manager = context.getSystemService(LocationManager::class.java)
            ?: return com.obot.app.api.ApiLocationResult.Unavailable("定位服务不可用")
        if (!manager.isLocationEnabled) {
            return com.obot.app.api.ApiLocationResult.Unavailable("系统定位服务未开启")
        }
        return currentLocationFetcher(context, fine)
    }

    internal fun dialPhone(
        context: Context,
        number: String,
    ): com.obot.app.api.ApiDialResult {
        val cleaned = number.trim()
        val valid = cleaned.isNotEmpty() && cleaned.length <= 32 &&
            cleaned.any { it.isDigit() } &&
            cleaned.all { it.isDigit() || it in "+*#;,.- " }
        if (!valid) return com.obot.app.api.ApiDialResult.InvalidNumber
        if (context.checkSelfPermission(Manifest.permission.CALL_PHONE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return com.obot.app.api.ApiDialResult.Missing("call_phone")
        }
        val launched = runCatching {
            context.startActivity(
                android.content.Intent(android.content.Intent.ACTION_CALL)
                    // fromParts 编码 # 等字符，避免 Uri.parse 在 fragment 处截断号码。
                    .setData(android.net.Uri.fromParts("tel", cleaned, null))
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
            )
            true
        }.getOrDefault(false)
        return if (launched) {
            com.obot.app.api.ApiDialResult.Launched
        } else {
            com.obot.app.api.ApiDialResult.LaunchFailed
        }
    }

    // ---- t0151 屏幕常亮与亮屏 ----

    private val keepAwakeLockState = Any()

    @Volatile
    private var keepAwakeWakeLock: PowerManager.WakeLock? = null

    internal fun screenJson(context: Context, keepAwakeEnabled: Boolean): JSONObject {
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        return JSONObject()
            .put("ok", true)
            .put("interactive", power?.isInteractive ?: false)
            .put("keyguard_locked", keyguard?.isKeyguardLocked ?: false)
            .put("keyguard_secure", keyguard?.isKeyguardSecure ?: false)
            .put("keep_awake_enabled", keepAwakeEnabled)
    }

    internal fun setKeepAwake(context: Context, enabled: Boolean): Boolean {
        val store = LocalAgentStore(context, AndroidKeystoreSecretStore(context))
        val saved = store.updateConfig { it.copy(keepAwakeEnabled = enabled) }
        if (saved == null) return false
        applyKeepAwake(context, enabled)
        return true
    }

    private fun applyKeepAwake(context: Context, enabled: Boolean) {
        synchronized(keepAwakeLockState) {
            val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            if (enabled) {
                if (keepAwakeWakeLock == null) {
                    @Suppress("DEPRECATION")
                    keepAwakeWakeLock = power.newWakeLock(
                        PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                        "obot:keep_screen_on",
                    ).apply { setReferenceCounted(false) }
                }
                runCatching { if (keepAwakeWakeLock?.isHeld != true) keepAwakeWakeLock?.acquire() }
            } else {
                runCatching { if (keepAwakeWakeLock?.isHeld == true) keepAwakeWakeLock?.release() }
                keepAwakeWakeLock = null
            }
        }
    }

    /** 服务销毁/停用时释放保活唤醒锁（t0151 f0004）。 */
    internal fun releaseKeepAwakeLock() {
        synchronized(keepAwakeLockState) {
            runCatching { if (keepAwakeWakeLock?.isHeld == true) keepAwakeWakeLock?.release() }
            keepAwakeWakeLock = null
        }
    }

    internal fun applyKeepAwakeFromConfig(context: Context) {
        val enabled = runCatching {
            LocalAgentStore(context, AndroidKeystoreSecretStore(context)).loadConfig().keepAwakeEnabled
        }.getOrDefault(false)
        if (enabled) applyKeepAwake(context, true)
    }

    /**
     * 亮屏决策纯函数（宿主可测）：仅当前真正锁定且配置安全锁时拒绝；
     * 未锁时无论是否设置安全锁均为 AWAKE；锁定但无安全锁时按 dismiss 决定是否上滑，
     * 否则唤醒后停在 WOKE_LOCKED（t0230）。
     */
    internal fun wakeDecision(
        @Suppress("UNUSED_PARAMETER") interactive: Boolean,
        locked: Boolean,
        secure: Boolean,
        dismissSwipe: Boolean,
    ): String = when {
        locked && secure -> "LOCKED_SECURITY_REQUIRED"
        locked && dismissSwipe -> "ATTEMPT_SWIPE"
        locked -> "WOKE_LOCKED"
        else -> "AWAKE"
    }

    internal fun capturePhotoBytes(context: Context): ByteArray? = Camera2Capture.capture(context)
}
