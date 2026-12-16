package com.obot.app.agent

import android.Manifest
import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.provider.MediaStore
import com.obot.app.api.ApiMediaDownloadResult
import com.obot.app.api.ApiMediaListResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

/**
 * 宿主媒体授权矩阵（t0180）：经假 MediaStore 系统提供者驱动生产
 * `StandaloneAgentHost.listMedia/downloadMedia` 全路径，模拟 scoped storage
 * 下无权只见自有项、部分授予只见授权集合、单集合抛 SecurityException 的系统行为。
 */
private class FakeMediaProvider : ContentProvider() {
    data class Row(
        val id: Long,
        val name: String,
        val mime: String,
        val size: Long,
        val addedSec: Long,
        val owner: String,
    )

    var rowsByKind: Map<String, List<Row>> = emptyMap()
    var visibleKinds: Set<String> = emptySet()
    var throwKinds: Set<String> = emptySet()
    var partialImageIds: Set<Long>? = null
    var ownPackage: String = ""
    var recordedBundleLimits: MutableList<Int> = mutableListOf()
    var recordedBundleSortDesc: MutableList<Boolean> = mutableListOf()

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        queryArgs: Bundle?,
        cancellationSignal: CancellationSignal?,
    ): Cursor {
        val selection = queryArgs?.getString(ContentResolver.QUERY_ARG_SQL_SELECTION)
        val selectionArgs = queryArgs?.getStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS)
        val sortColumns = queryArgs?.getStringArray(ContentResolver.QUERY_ARG_SORT_COLUMNS)
        val sortDirection = queryArgs?.getInt(ContentResolver.QUERY_ARG_SORT_DIRECTION, -1) ?: -1
        val limit = queryArgs?.takeIf { it.containsKey(ContentResolver.QUERY_ARG_LIMIT) }
            ?.getInt(ContentResolver.QUERY_ARG_LIMIT)
        if (limit != null) recordedBundleLimits += limit
        val desc = sortColumns?.contains(MediaStore.MediaColumns.DATE_ADDED) == true &&
            sortDirection == ContentResolver.QUERY_SORT_DIRECTION_DESCENDING
        recordedBundleSortDesc += desc
        return executeQuery(uri, projection, selection, selectionArgs, desc, limit)
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        // 镜像 Android 16 MediaProvider：禁止把 LIMIT 写进 sortOrder。
        if (sortOrder?.contains("LIMIT", ignoreCase = true) == true) {
            throw IllegalArgumentException("Invalid token LIMIT")
        }
        return executeQuery(uri, projection, selection, selectionArgs, sortOrder?.contains("DESC") == true, null)
    }

    private fun executeQuery(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        descByDateAdded: Boolean,
        limit: Int?,
    ): Cursor {
        val kind = when {
            uri.pathSegments.contains("images") -> "image"
            uri.pathSegments.contains("video") -> "video"
            else -> "audio"
        }
        val ownerFiltered = selection != null &&
            selection.contains(MediaStore.MediaColumns.OWNER_PACKAGE_NAME)
        if (kind in throwKinds && !ownerFiltered) {
            throw SecurityException("probe without permission: $kind")
        }
        var rows = rowsByKind[kind].orEmpty()
        if (kind == "image" && partialImageIds != null) {
            val selected = partialImageIds.orEmpty()
            rows = rows.filter { it.owner == ownPackage || it.id in selected }
        } else if (kind !in visibleKinds) {
            rows = rows.filter { it.owner == ownPackage }
        }
        if (selection != null && selection.contains(MediaStore.MediaColumns.OWNER_PACKAGE_NAME)) {
            val owner = selectionArgs?.firstOrNull()
            rows = rows.filter { it.owner == owner }
        }
        val itemId = uri.lastPathSegment?.toLongOrNull()
        if (itemId != null && uri.pathSegments.lastOrNull() != "media") {
            rows = rows.filter { it.id == itemId }
        }
        if (descByDateAdded) {
            rows = rows.sortedByDescending { it.addedSec }
        }
        if (limit != null) {
            rows = rows.take(limit)
        }
        val cols = projection?.toList() ?: listOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_ADDED,
        )
        val cursor = MatrixCursor(cols.toTypedArray())
        for (row in rows) {
            cursor.addRow(cols.map { col ->
                when (col) {
                    MediaStore.MediaColumns._ID -> row.id
                    MediaStore.MediaColumns.DISPLAY_NAME -> row.name
                    MediaStore.MediaColumns.MIME_TYPE -> row.mime
                    MediaStore.MediaColumns.SIZE -> row.size
                    MediaStore.MediaColumns.DATE_ADDED -> row.addedSec
                    MediaStore.MediaColumns.OWNER_PACKAGE_NAME -> row.owner
                    else -> null
                }
            })
        }
        return cursor
    }

    override fun openFile(uri: Uri, mode: String): android.os.ParcelFileDescriptor {
        val file = java.io.File.createTempFile("fake-media-", ".bin")
        file.writeBytes("fake-media-bytes".toByteArray())
        return android.os.ParcelFileDescriptor.open(file, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0
}

private fun mediaTestRows(ownPackage: String): Map<String, List<FakeMediaProvider.Row>> = mapOf(
    "image" to listOf(
        FakeMediaProvider.Row(1L, "others.jpg", "image/jpeg", 100L, 300L, "com.other.app"),
        FakeMediaProvider.Row(2L, "own.jpg", "image/jpeg", 100L, 400L, ownPackage),
    ),
    "video" to listOf(
        FakeMediaProvider.Row(10L, "others.mp4", "video/mp4", 100L, 350L, "com.other.app"),
        FakeMediaProvider.Row(11L, "own.mp4", "video/mp4", 100L, 450L, ownPackage),
    ),
    "audio" to listOf(
        FakeMediaProvider.Row(20L, "others.mp3", "audio/mpeg", 100L, 320L, "com.other.app"),
        FakeMediaProvider.Row(21L, "own.mp3", "audio/mpeg", 100L, 460L, ownPackage),
    ),
)

private fun installFakeMedia(
    provider: FakeMediaProvider,
    ownPackage: String,
): FakeMediaProvider {
    provider.rowsByKind = mediaTestRows(ownPackage)
    provider.ownPackage = ownPackage
    ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, provider)
    return provider
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class StandaloneAgentHostMediaTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var provider: FakeMediaProvider

    @Before
    fun setUp() {
        provider = installFakeMedia(FakeMediaProvider(), app.packageName)
    }

    private fun listJson(): org.json.JSONObject =
        (StandaloneAgentHost.listMedia(app, 20) as ApiMediaListResult.Ready).json

    private fun itemNames(json: org.json.JSONObject): List<String> {
        val items = json.getJSONArray("items")
        return (0 until items.length()).map { items.getJSONObject(it).getString("display_name") }
    }

    @Test
    fun `no media permission list is missing and downloads classify by visibility`() {
        val list = StandaloneAgentHost.listMedia(app, 20)
        assertEquals(ApiMediaListResult.Missing("media_images"), list)

        // 他方图片无权不可见 → Missing 而非伪装 404。
        assertEquals(
            ApiMediaDownloadResult.Missing("media_images"),
            StandaloneAgentHost.downloadMedia(app, 1L),
        )
        // 无行时权限标识契约：第一项缺失媒体权限（图片优先），下载他方音频同样回 media_images。
        assertEquals(
            ApiMediaDownloadResult.Missing("media_images"),
            StandaloneAgentHost.downloadMedia(app, 20L),
        )
        // 自有图片恒可读（开流经系统边界的输入流注册点模拟框架授予）。
        shadowOf(app.contentResolver).registerInputStream(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI.buildUpon().appendPath("2").build(),
            java.io.ByteArrayInputStream("fake-bytes".toByteArray()),
        )
        val own = StandaloneAgentHost.downloadMedia(app, 2L)
        assertTrue(own is ApiMediaDownloadResult.Found)
    }

    @Test
    fun `full grants list all visible including audio`() {
        shadowOf(app).grantPermissions(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_AUDIO,
        )
        provider.visibleKinds = setOf("image", "video", "audio")

        val json = listJson()
        assertEquals("all_visible", json.getString("scope"))
        val names = itemNames(json)
        assertEquals(6, names.size)
        assertTrue(names.contains("others.mp3"))
    }

    @Test
    fun `images only grant lists partial visible with scoped other kinds`() {
        shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        provider.visibleKinds = setOf("image")

        val json = listJson()
        assertEquals("partial_visible", json.getString("scope"))
        val names = itemNames(json)
        assertTrue(names.contains("others.jpg"))
        assertFalse(names.contains("others.mp4"))
        assertFalse(names.contains("others.mp3"))
        assertTrue(names.contains("own.mp4"))
    }

    @Test
    fun `video collection security exception falls back per collection and keeps authorized rows`() {
        shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        provider.visibleKinds = setOf("image")
        provider.throwKinds = setOf("video")

        val json = listJson()
        assertEquals("partial_visible", json.getString("scope"))
        val names = itemNames(json)
        assertTrue(names.contains("others.jpg"))
        assertTrue(names.contains("own.mp4"))
        assertFalse(names.contains("others.mp4"))
    }

    @Test
    fun `full grants with single collection failure degrade scope to partial`() {
        shadowOf(app).grantPermissions(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_AUDIO,
        )
        provider.visibleKinds = setOf("image", "video", "audio")
        provider.throwKinds = setOf("video")

        val json = listJson()
        assertEquals("partial_visible", json.getString("scope"))
        val names = itemNames(json)
        assertTrue(names.contains("others.jpg"))
        assertTrue(names.contains("own.mp4"))
        assertFalse(names.contains("others.mp4"))
    }

    @Test
    fun `download classification covers cross-kind missing and true not found`() {
        shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        provider.visibleKinds = setOf("image")

        // 他方视频：图片集合可见为空、音视频不可见 → Missing 指向视频权限。
        assertEquals(
            ApiMediaDownloadResult.Missing("media_video"),
            StandaloneAgentHost.downloadMedia(app, 10L),
        )
        // 全部授予下真不存在 → NotFound。
        shadowOf(app).grantPermissions(
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_AUDIO,
        )
        provider.visibleKinds = setOf("image", "video", "audio")
        assertEquals(
            ApiMediaDownloadResult.NotFound,
            StandaloneAgentHost.downloadMedia(app, 999L),
        )
    }

    @Test
    fun `listMedia passes limit via Bundle queryArgs and respects descending order without sortOrder LIMIT`() {
        shadowOf(app).grantPermissions(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.READ_MEDIA_AUDIO,
        )
        provider.visibleKinds = setOf("image", "video", "audio")
        provider.throwKinds = setOf("video")
        provider.rowsByKind = mapOf(
            "image" to listOf(
                FakeMediaProvider.Row(1L, "older.jpg", "image/jpeg", 100L, 300L, "com.other.app"),
                FakeMediaProvider.Row(2L, "own.jpg", "image/jpeg", 100L, 400L, app.packageName),
                FakeMediaProvider.Row(3L, "latest.jpg", "image/jpeg", 100L, 500L, "com.other.app"),
            ),
            "video" to listOf(
                FakeMediaProvider.Row(10L, "older.mp4", "video/mp4", 100L, 350L, "com.other.app"),
                FakeMediaProvider.Row(11L, "own.mp4", "video/mp4", 100L, 450L, app.packageName),
                FakeMediaProvider.Row(12L, "latest.mp4", "video/mp4", 100L, 550L, "com.other.app"),
            ),
            "audio" to listOf(
                FakeMediaProvider.Row(20L, "older.mp3", "audio/mpeg", 100L, 320L, "com.other.app"),
                FakeMediaProvider.Row(21L, "own.mp3", "audio/mpeg", 100L, 460L, app.packageName),
                FakeMediaProvider.Row(22L, "latest.mp3", "audio/mpeg", 100L, 600L, "com.other.app"),
            ),
        )
        provider.recordedBundleLimits.clear()
        provider.recordedBundleSortDesc.clear()

        val result = StandaloneAgentHost.listMedia(app, 1) as ApiMediaListResult.Ready
        assertEquals(listOf("latest.mp3"), itemNames(result.json))
        assertTrue(provider.recordedBundleLimits.isNotEmpty())
        assertTrue(provider.recordedBundleLimits.all { it == 1 })
        assertTrue(provider.recordedBundleSortDesc.isNotEmpty())
        assertTrue("Provider 必须收到 DATE_ADDED 降序 Bundle 参数", provider.recordedBundleSortDesc.all { it })
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StandaloneAgentHostMediaPartialTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private lateinit var provider: FakeMediaProvider

    @Before
    fun setUp() {
        provider = installFakeMedia(FakeMediaProvider(), app.packageName)
        shadowOf(app).grantPermissions(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        provider.visibleKinds = setOf("image")
        provider.partialImageIds = setOf(1L)
        provider.rowsByKind = provider.rowsByKind +
            ("image" to (provider.rowsByKind["image"].orEmpty() +
                FakeMediaProvider.Row(3L, "unselected.jpg", "image/jpeg", 100L, 310L, "com.other.app")))
    }

    @Test
    fun `visual selected only lists partial and downloads selected photo only`() {
        val json = (StandaloneAgentHost.listMedia(app, 20) as ApiMediaListResult.Ready).json
        assertEquals("partial_visible", json.getString("scope"))
        val items = json.getJSONArray("items")
        val names = (0 until items.length()).map { items.getJSONObject(it).getString("display_name") }
        assertTrue(names.contains("others.jpg"))
        assertFalse(names.contains("unselected.jpg"))

        // 未选照片不可见：回第一项缺失媒体权限 media_images，而非伪装 404。
        assertEquals(
            ApiMediaDownloadResult.Missing("media_images"),
            StandaloneAgentHost.downloadMedia(app, 3L),
        )

        shadowOf(app.contentResolver).registerInputStream(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI.buildUpon().appendPath("1").build(),
            java.io.ByteArrayInputStream("fake-bytes".toByteArray()),
        )
        val selected = StandaloneAgentHost.downloadMedia(app, 1L)
        assertTrue(selected is ApiMediaDownloadResult.Found)
        val bytes = (selected as ApiMediaDownloadResult.Found).download.stream.readBytes()
        assertEquals("fake-bytes", bytes.decodeToString())
    }
}
