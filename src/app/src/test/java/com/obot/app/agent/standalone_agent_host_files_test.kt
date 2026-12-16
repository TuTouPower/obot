package com.obot.app.agent

import android.Manifest
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import com.obot.app.api.ApiContactsResult
import com.obot.app.api.ApiFileDeleteResult
import com.obot.app.api.ApiFileReadResult
import com.obot.app.api.ApiFilesListResult
import com.obot.app.api.ApiSmsResult
import org.junit.After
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
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import org.json.JSONObject

/** t0183 宿主层：受控根目录与通讯录/短信经系统边界替身驱动生产查询。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class StandaloneAgentHostFilesTest {
    private val app get() = RuntimeEnvironment.getApplication()

    private class FakeContactsProvider(
        var rows: List<Pair<String, String>> = emptyList(),
        var returnNullCursor: Boolean = false,
    ) : ContentProvider() {
        override fun onCreate(): Boolean = true
        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor? {
            if (returnNullCursor) return null
            var result = rows
            if (selection != null && !selectionArgs.isNullOrEmpty()) {
                // 按 selection 声明的列逐条匹配参数，模拟系统选择语义。
                val clauses = selection.split(" OR ").map { it.trim() }
                result = result.filter { (name, number) ->
                    clauses.mapIndexedNotNull { index, clause ->
                        val arg = selectionArgs.getOrNull(index)?.trim('%') ?: return@mapIndexedNotNull null
                        when {
                            clause.contains("display_name") -> arg in name
                            // Phone.NUMBER 列实名 data1。
                            clause.contains("data1") -> arg in number
                            else -> null
                        }
                    }.any { it }
                }
            }
            val cursor = MatrixCursor(projection ?: arrayOf("display_name", "number"))
            result.forEach { (name, number) -> cursor.addRow(arrayOf(name, number)) }
            return cursor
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

    private class FakeSmsProvider(
        var rows: List<Triple<String, Long, String>> = emptyList(),
    ) : ContentProvider() {
        override fun onCreate(): Boolean = true
        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            val cursor = MatrixCursor(projection ?: arrayOf("address", "date", "body"))
            rows.forEach { (address, date, body) -> cursor.addRow(arrayOf(address, date, body)) }
            return cursor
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

    private val contactsProvider = FakeContactsProvider(
        rows = listOf(
            "张三" to "13800000000",
            "无号码联系人" to "",
            "李四" to "13900000000",
            "张五" to "13700000000",
        ),
    )
    private val smsProvider = FakeSmsProvider(
        rows = listOf(
            Triple("10086", 3000L, "验证码AAAA"),
            Triple("10010", 2000L, "验证码BBBB"),
            Triple("106901", 1000L, "验证码CCCC"),
        ),
    )

    @Before
    fun setUp() {
        ShadowContentResolver.registerProviderInternal(
            android.provider.ContactsContract.AUTHORITY,
            contactsProvider,
        )
        ShadowContentResolver.registerProviderInternal(
            "sms",
            smsProvider,
        )
        StandaloneAgentHost.externalStorageManagerChecker = { true }
    }

    @After
    fun tearDown() {
        StandaloneAgentHost.externalStorageManagerChecker = { Environment.isExternalStorageManager() }
        File(app.filesDir, "managed_public_uploads.json").delete()
    }

    private fun appDownloadDir(): File {
        val dir = app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)!!
        dir.mkdirs()
        return dir
    }

    private fun publicRootDir(): File {
        val dir = Environment.getExternalStorageDirectory()
        dir.mkdirs()
        return dir
    }

    private val deletedDownloadUris = mutableListOf<Uri>()

    private fun installFakeDownloadsProvider() {
        deletedDownloadUris.clear()
        val dlProvider = object : ContentProvider() {
            private var seq = 10L
            private val files = linkedMapOf<Uri, File>()
            override fun onCreate(): Boolean = true
            override fun query(
                uri: Uri,
                projection: Array<out String>?,
                selection: String?,
                selectionArgs: Array<out String>?,
                sortOrder: String?,
            ): Cursor {
                val target = files[uri]
                val cols = projection ?: arrayOf(
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.DATA,
                )
                val cursor = MatrixCursor(cols)
                if (target != null && target.exists()) {
                    cursor.addRow(
                        cols.map { col ->
                            when (col) {
                                MediaStore.MediaColumns.DISPLAY_NAME -> target.name
                                MediaStore.MediaColumns.DATA -> target.absolutePath
                                else -> null
                            }
                        }.toTypedArray(),
                    )
                }
                return cursor
            }
            override fun getType(uri: Uri): String? = null
            override fun insert(uri: Uri, values: ContentValues?): Uri {
                val name = values?.getAsString(MediaStore.MediaColumns.DISPLAY_NAME) ?: "upload.bin"
                val dlDir = File(publicRootDir(), Environment.DIRECTORY_DOWNLOADS).apply { mkdirs() }
                val file = File(dlDir, name)
                val rowUri = Uri.withAppendedPath(MediaStore.Downloads.EXTERNAL_CONTENT_URI, (seq++).toString())
                files[rowUri] = file
                return rowUri
            }
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
                val target = files[uri] ?: return null
                target.parentFile?.mkdirs()
                return ParcelFileDescriptor.open(
                    target,
                    ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_TRUNCATE,
                )
            }
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
                deletedDownloadUris += uri
                val removed = files.remove(uri) ?: return 0
                return if (removed.delete()) 1 else 0
            }
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int =
                if (files.containsKey(uri)) 1 else 0
        }
        val providerInfo = android.content.pm.ProviderInfo().apply { authority = MediaStore.AUTHORITY }
        dlProvider.attachInfo(app, providerInfo)
        ShadowContentResolver.registerProviderInternal(MediaStore.AUTHORITY, dlProvider)
    }



    @Test
    fun `app root list and read expose files and reject traversal`() {
        val dir = appDownloadDir()
        File(dir, "hello.txt").writeText("hello-app")
        File(dir, "sub").mkdirs()
        File(dir, "sub/nested.txt").writeText("nested")

        val list = StandaloneAgentHost.listManagedFiles(app, "app", 100)
        assertTrue(list is ApiFilesListResult.Ready)
        val json = (list as ApiFilesListResult.Ready).json
        assertEquals("app", json.getString("root"))
        val entries = json.getJSONArray("entries")
        val names = (0 until entries.length()).map { entries.getJSONObject(it).getString("name") }
        assertTrue(names.contains("hello.txt"))
        assertTrue(names.contains("sub"))

        val read = StandaloneAgentHost.readManagedFile(app, "app/hello.txt")
        assertTrue(read is ApiFileReadResult.Found)
        val found = (read as ApiFileReadResult.Found)
        assertEquals("hello-app", found.stream.readBytes().decodeToString())

        assertTrue(
            StandaloneAgentHost.listManagedFiles(app, "app/../secret", 100)
                is ApiFilesListResult.InvalidPath,
        )
        assertTrue(
            StandaloneAgentHost.readManagedFile(app, "public/../../etc/passwd")
                is ApiFileReadResult.InvalidPath,
        )
        assertTrue(
            StandaloneAgentHost.listManagedFiles(app, "other/x", 100)
                is ApiFilesListResult.InvalidPath,
        )
    }

    // 说明：t0226 将 public/ 从公共 Download 目录扩展至外部存储根目录（Environment.getExternalStorageDirectory），
    // 原 `public root requires all files access for list and read` 假定 public/pub.txt 直落 Download/，语义已废止，
    // 由下方 `public root covers external storage subdirs and never creates dirs when denied` 完整替代。

    @Test
    fun `write app file lands in app download dir and rejects bad names`() {
        val ok = StandaloneAgentHost.writeAppFile(
            app,
            java.io.ByteArrayInputStream("written".toByteArray()),
            7L,
            "text/plain",
            "written.txt",
        )
        assertTrue(ok.ok)
        assertEquals("written", File(appDownloadDir(), "written.txt").readText())

        val bad = StandaloneAgentHost.writeAppFile(
            app,
            java.io.ByteArrayInputStream("x".toByteArray()),
            1L,
            "text/plain",
            "../evil.txt",
        )
        assertFalse(bad.ok)
        assertEquals("INVALID_FILE_NAME", bad.errorCode)
    }

    @Test
    fun `contacts query gates search and pagination`() {
        assertEquals(
            ApiContactsResult.Missing("contacts_read"),
            StandaloneAgentHost.queryContacts(app, null, 50, 0),
        )

        shadowOf(app).grantPermissions(Manifest.permission.READ_CONTACTS)
        val all = StandaloneAgentHost.queryContacts(app, null, 50, 0)
        assertTrue(all is ApiContactsResult.Ready)
        val allJson = (all as ApiContactsResult.Ready).json
        // 空号码行不计入 total。
        assertEquals(3, allJson.getInt("total"))
        assertEquals(3, allJson.getJSONArray("contacts").length())

        // 空号码行不占分页名额：limit=2 首页仍返回两条真实条目。
        val firstPage = StandaloneAgentHost.queryContacts(app, null, 2, 0)
        val firstPageJson = (firstPage as ApiContactsResult.Ready).json
        val firstPageItems = firstPageJson.getJSONArray("contacts")
        assertEquals(2, firstPageItems.length())
        assertEquals("李四", firstPageItems.getJSONObject(1).getString("name"))

        val first = allJson.getJSONArray("contacts").getJSONObject(0)
        assertEquals("张三", first.getString("name"))
        assertEquals("13800000000", first.getString("number"))

        val filtered = StandaloneAgentHost.queryContacts(app, "张", 50, 0)
        val filteredJson = (filtered as ApiContactsResult.Ready).json
        assertEquals(2, filteredJson.getInt("total"))

        val byNumber = StandaloneAgentHost.queryContacts(app, "39000", 50, 0)
        val byNumberJson = (byNumber as ApiContactsResult.Ready).json
        assertEquals(1, byNumberJson.getInt("total"))
        assertEquals(
            "李四",
            byNumberJson.getJSONArray("contacts").getJSONObject(0).getString("name"),
        )
        assertEquals(
            "13900000000",
            byNumberJson.getJSONArray("contacts").getJSONObject(0).getString("number"),
        )

        val page = StandaloneAgentHost.queryContacts(app, null, 2, 2)
        val pageJson = (page as ApiContactsResult.Ready).json
        assertEquals(1, pageJson.getJSONArray("contacts").length())
    }

    @Test
    fun `sms query gates and paginates in provider order`() {
        assertEquals(
            ApiSmsResult.Missing("sms_read"),
            StandaloneAgentHost.querySms(app, 50, 0),
        )

        shadowOf(app).grantPermissions(Manifest.permission.READ_SMS)
        val firstPage = StandaloneAgentHost.querySms(app, 2, 0)
        assertTrue(firstPage is ApiSmsResult.Ready)
        val firstJson = (firstPage as ApiSmsResult.Ready).json
        assertEquals(3, firstJson.getInt("total"))
        val firstMessages = firstJson.getJSONArray("messages")
        assertEquals(2, firstMessages.length())
        assertEquals("10086", firstMessages.getJSONObject(0).getString("address"))
        assertEquals("验证码AAAA", firstMessages.getJSONObject(0).getString("body"))
        assertEquals(3000L, firstMessages.getJSONObject(0).getLong("date_ms"))

        val secondPage = StandaloneAgentHost.querySms(app, 2, 2)
        val secondJson = (secondPage as ApiSmsResult.Ready).json
        assertEquals(1, secondJson.getJSONArray("messages").length())
    }

    @Test
    fun `pagination clamps limit and files list reports total and truncation`() {
        shadowOf(app).grantPermissions(Manifest.permission.READ_CONTACTS)
        val clamped = StandaloneAgentHost.queryContacts(app, null, 999, -5)
        val clampedJson = (clamped as ApiContactsResult.Ready).json
        assertEquals(200, clampedJson.getInt("limit"))
        assertEquals(0, clampedJson.getInt("offset"))

        val dir = appDownloadDir()
        File(dir, "hello.txt").writeText("hello-app")
        File(dir, "sub").mkdirs()
        val listed = StandaloneAgentHost.listManagedFiles(app, "app", 1)
        val listedJson = (listed as ApiFilesListResult.Ready).json
        assertEquals(1, listedJson.getJSONArray("entries").length())
        assertEquals(2, listedJson.getInt("total"))
        assertTrue(listedJson.getBoolean("truncated"))
    }

    // 说明：t0226 扩展 public/ 至外部存储根目录后，原 `app root is permission free while public root follows checker`
    // 假定 public/pub.txt 位于 Download 根下的旧断言已失效，由 t0226 新语义用例覆盖。

    @Test
    fun `write then read back through managed paths`() {
        val written = StandaloneAgentHost.writeAppFile(
            app,
            java.io.ByteArrayInputStream("combo-bytes".toByteArray()),
            11L,
            "text/plain",
            "combo.txt",
        )
        assertTrue(written.ok)
        val read = StandaloneAgentHost.readManagedFile(app, "app/combo.txt")
        assertTrue(read is ApiFileReadResult.Found)
        assertEquals(
            "combo-bytes",
            (read as ApiFileReadResult.Found).stream.readBytes().decodeToString(),
        )
    }

    @Test
    fun `symlink entries pointing outside root are omitted from listing`() {
        val dir = appDownloadDir()
        val outside = File(dir.parentFile, "outside_secret_t0183.txt")
        outside.writeText("secret-outside")
        val link = File(dir, "link_out")
        if (!link.exists()) {
            java.nio.file.Files.createSymbolicLink(link.toPath(), outside.toPath())
        }
        File(dir, "visible.txt").writeText("visible")

        val listed = StandaloneAgentHost.listManagedFiles(app, "app", 100)
        val json = (listed as ApiFilesListResult.Ready).json
        val entries = json.getJSONArray("entries")
        val names = (0 until entries.length()).map { entries.getJSONObject(it).getString("name") }
        val paths = (0 until entries.length()).map { entries.getJSONObject(it).getString("path") }
        assertFalse(names.contains("link_out"))
        assertTrue(paths.none { it.contains("outside_secret") })
        assertTrue(names.contains("visible.txt"))
    }

    @Test
    fun `write app file replaces symlink itself and preserves previous on failure`() {
        val dir = appDownloadDir()
        val victim = File(dir.parentFile, "victim_t0183.txt")
        victim.writeText("victim-original")
        val link = File(dir, "link.txt")
        if (!link.exists()) {
            java.nio.file.Files.createSymbolicLink(link.toPath(), victim.toPath())
        }

        val written = StandaloneAgentHost.writeAppFile(
            app,
            java.io.ByteArrayInputStream("new-data".toByteArray()),
            8L,
            "text/plain",
            "link.txt",
        )
        assertTrue(written.ok)
        assertEquals("victim-original", victim.readText())
        assertFalse(java.nio.file.Files.isSymbolicLink(link.toPath()))
        assertEquals("new-data", link.readText())

        val good = StandaloneAgentHost.writeAppFile(
            app,
            java.io.ByteArrayInputStream("version1".toByteArray()),
            8L,
            "text/plain",
            "note.txt",
        )
        assertTrue(good.ok)
        val failedWrite = StandaloneAgentHost.writeAppFile(
            app,
            java.io.ByteArrayInputStream("abc".toByteArray()),
            99L,
            "text/plain",
            "note.txt",
        )
        assertFalse(failedWrite.ok)
        assertEquals("version1", File(dir, "note.txt").readText())
    }

    @Test
    fun `null contacts cursor surfaces failed instead of empty ready`() {
        shadowOf(app).grantPermissions(Manifest.permission.READ_CONTACTS)
        contactsProvider.returnNullCursor = true
        try {
            val result = StandaloneAgentHost.queryContacts(app, null, 50, 0)
            assertTrue(result is ApiContactsResult.Failed)
        } finally {
            contactsProvider.returnNullCursor = false
        }
    }

    @Test
    fun `unreadable directory surfaces failed instead of empty ready`() {
        val dir = appDownloadDir()
        val locked = File(dir, "noperm_t0183").apply { mkdirs() }
        val posix = java.nio.file.Files.getPosixFilePermissions(locked.toPath())
        try {
            java.nio.file.Files.setPosixFilePermissions(locked.toPath(), emptySet())
            val result = StandaloneAgentHost.listManagedFiles(app, "app/noperm_t0183", 100)
            assertTrue(result is ApiFilesListResult.Failed)
        } finally {
            runCatching { java.nio.file.Files.setPosixFilePermissions(locked.toPath(), posix) }
        }
    }

    @Test
    fun `public root covers external storage subdirs and never creates dirs when denied`() {
        val appDir = appDownloadDir()
        File(appDir, "hello-app.txt").writeText("hello-app")
        val pubRoot = publicRootDir()
        val dcimCamera = File(pubRoot, "DCIM/Camera").apply { mkdirs() }
        File(dcimCamera, "photo.jpg").writeText("jpeg-bytes")
        File(File(pubRoot, Environment.DIRECTORY_DOWNLOADS).apply { mkdirs() }, "pub.txt").writeText("download-bytes")
        val absentDir = File(pubRoot, "Uncreated_t0226").apply { deleteRecursively() }

        StandaloneAgentHost.externalStorageManagerChecker = { false }
        assertTrue(StandaloneAgentHost.listManagedFiles(app, "app", 100) is ApiFilesListResult.Ready)
        val appRead = StandaloneAgentHost.readManagedFile(app, "app/hello-app.txt")
        assertTrue(appRead is ApiFileReadResult.Found)
        assertEquals("hello-app", (appRead as ApiFileReadResult.Found).stream.readBytes().decodeToString())

        assertEquals(
            ApiFilesListResult.Missing("files_all"),
            StandaloneAgentHost.listManagedFiles(app, "public", 100),
        )
        assertEquals(
            ApiFilesListResult.Missing("files_all"),
            StandaloneAgentHost.listManagedFiles(app, "public/DCIM", 100),
        )
        assertEquals(
            ApiFilesListResult.Missing("files_all"),
            StandaloneAgentHost.listManagedFiles(app, "public/Uncreated_t0226", 100),
        )
        assertEquals(
            ApiFileReadResult.Missing("files_all"),
            StandaloneAgentHost.readManagedFile(app, "public/DCIM/Camera/photo.jpg"),
        )
        assertFalse("未授权查询不得创建目录副作用", absentDir.exists())

        StandaloneAgentHost.externalStorageManagerChecker = { true }
        val rootList = StandaloneAgentHost.listManagedFiles(app, "public", 100)
        assertTrue(rootList is ApiFilesListResult.Ready)
        val rootNames = (rootList as ApiFilesListResult.Ready).json.getJSONArray("entries")
            .let { arr -> (0 until arr.length()).map { arr.getJSONObject(it).getString("name") } }
        assertTrue(rootNames.contains("DCIM"))
        assertTrue(rootNames.contains("Download"))

        val dcimList = StandaloneAgentHost.listManagedFiles(app, "public/DCIM/Camera", 100)
        assertTrue(dcimList is ApiFilesListResult.Ready)
        val cameraNames = (dcimList as ApiFilesListResult.Ready).json.getJSONArray("entries")
            .let { arr -> (0 until arr.length()).map { arr.getJSONObject(it).getString("name") } }
        assertTrue(cameraNames.contains("photo.jpg"))

        val dcimRead = StandaloneAgentHost.readManagedFile(app, "public/DCIM/Camera/photo.jpg")
        assertTrue(dcimRead is ApiFileReadResult.Found)
        assertEquals("jpeg-bytes", (dcimRead as ApiFileReadResult.Found).stream.readBytes().decodeToString())

        val dlRead = StandaloneAgentHost.readManagedFile(app, "public/Download/pub.txt")
        assertTrue(dlRead is ApiFileReadResult.Found)
        assertEquals("download-bytes", (dlRead as ApiFileReadResult.Found).stream.readBytes().decodeToString())
    }

    @Test
    fun `missing paths return NotFound and symlink escapes return InvalidPath`() {
        val pubRoot = publicRootDir()
        val appDir = appDownloadDir()
        val outsideDir = File(app.cacheDir, "outside_t0226").apply {
            deleteRecursively()
            mkdirs()
        }
        val outsideFile = File(outsideDir, "secret.txt").apply { writeText("top-secret") }
        val pubLinkDir = File(pubRoot, "escape_dir_t0226").apply { delete() }
        val pubDanglingLink = File(pubRoot, "dangling_link_t0226").apply { delete() }
        val appLinkFile = File(appDir, "escape_file_t0226").apply { delete() }

        try {
            java.nio.file.Files.createSymbolicLink(pubLinkDir.toPath(), outsideDir.toPath())
            java.nio.file.Files.createSymbolicLink(
                pubDanglingLink.toPath(),
                File(outsideDir, "missing_target.txt").toPath(),
            )
            java.nio.file.Files.createSymbolicLink(appLinkFile.toPath(), outsideFile.toPath())

            assertEquals(ApiFilesListResult.NotFound, StandaloneAgentHost.listManagedFiles(app, "app/no_such_dir", 100))
            assertEquals(ApiFilesListResult.NotFound, StandaloneAgentHost.listManagedFiles(app, "public/NoSuchDir", 100))
            assertEquals(ApiFileReadResult.NotFound, StandaloneAgentHost.readManagedFile(app, "public/NoSuchDir/a.txt"))
            assertEquals(ApiFileDeleteResult.NotFound, StandaloneAgentHost.deleteManagedFile(app, "app/no_such_file.txt"))

            assertTrue(StandaloneAgentHost.listManagedFiles(app, "public/escape_dir_t0226", 100) is ApiFilesListResult.InvalidPath)
            assertTrue(StandaloneAgentHost.readManagedFile(app, "public/escape_dir_t0226/secret.txt") is ApiFileReadResult.InvalidPath)
            assertTrue(StandaloneAgentHost.readManagedFile(app, "public/dangling_link_t0226") is ApiFileReadResult.InvalidPath)
            assertTrue(StandaloneAgentHost.deleteManagedFile(app, "public/escape_dir_t0226") is ApiFileDeleteResult.InvalidPath)
            assertTrue(StandaloneAgentHost.deleteManagedFile(app, "public/dangling_link_t0226") is ApiFileDeleteResult.InvalidPath)
            assertTrue(StandaloneAgentHost.deleteManagedFile(app, "app/escape_file_t0226") is ApiFileDeleteResult.InvalidPath)
            assertTrue("根外目标文件不得被删除", outsideFile.exists())
        } finally {
            pubLinkDir.delete()
            pubDanglingLink.delete()
            appLinkFile.delete()
            outsideDir.deleteRecursively()
        }
    }

    @Test
    fun `deleteManagedFile permits app and uploaded public files while protecting existing user files`() {
        installFakeDownloadsProvider()

        val appSubdir = File(appDownloadDir(), "subdir_t0226").apply { mkdirs() }
        val appWrite = StandaloneAgentHost.writeAppFile(
            app,
            java.io.ByteArrayInputStream("app-owned".toByteArray()),
            9L,
            "text/plain",
            "app-owned.txt",
        )
        assertTrue(appWrite.ok)
        assertEquals("app/app-owned.txt", appWrite.path)
        assertEquals(ApiFileDeleteResult.Deleted("app/app-owned.txt"), StandaloneAgentHost.deleteManagedFile(app, appWrite.path))
        assertEquals(ApiFileReadResult.NotFound, StandaloneAgentHost.readManagedFile(app, appWrite.path))
        assertEquals(ApiFileDeleteResult.NotFound, StandaloneAgentHost.deleteManagedFile(app, appWrite.path))
        assertTrue(StandaloneAgentHost.deleteManagedFile(app, "app") is ApiFileDeleteResult.InvalidPath)
        assertTrue(StandaloneAgentHost.deleteManagedFile(app, "app/subdir_t0226") is ApiFileDeleteResult.InvalidPath)
        assertTrue(appSubdir.exists())

        val userPhoto = File(File(publicRootDir(), "DCIM/Camera").apply { mkdirs() }, "user_keep.jpg")
        userPhoto.writeText("important-photo")
        val preExistingDl = File(
            File(publicRootDir(), Environment.DIRECTORY_DOWNLOADS).apply { mkdirs() },
            "user_doc.txt",
        ).apply { writeText("keep-me") }

        val publicUpload = StandaloneAgentHost.uploadFile(
            app,
            java.io.ByteArrayInputStream("uploaded-payload".toByteArray()),
            16L,
            "text/plain",
            "uploaded_t0226.txt",
        )
        assertTrue(
            "upload failed: ${publicUpload.errorCode} ${publicUpload.error}",
            publicUpload.ok,
        )
        assertEquals("public/Download/uploaded_t0226.txt", publicUpload.path)

        val readBack = StandaloneAgentHost.readManagedFile(app, publicUpload.path)
        assertTrue(readBack is ApiFileReadResult.Found)
        assertEquals("uploaded-payload", (readBack as ApiFileReadResult.Found).stream.readBytes().decodeToString())

        StandaloneAgentHost.externalStorageManagerChecker = { false }
        assertEquals(
            ApiFileDeleteResult.Missing("files_all"),
            StandaloneAgentHost.deleteManagedFile(app, publicUpload.path),
        )
        StandaloneAgentHost.externalStorageManagerChecker = { true }

        assertTrue(
            "原有相册用户文件不得允许删除",
            StandaloneAgentHost.deleteManagedFile(app, "public/DCIM/Camera/user_keep.jpg") is ApiFileDeleteResult.Forbidden,
        )
        assertTrue(userPhoto.exists())
        assertTrue(
            "原有 Download 用户文件不得允许删除",
            StandaloneAgentHost.deleteManagedFile(app, "public/Download/user_doc.txt") is ApiFileDeleteResult.Forbidden,
        )
        assertTrue(preExistingDl.exists())
        assertTrue(StandaloneAgentHost.deleteManagedFile(app, "public") is ApiFileDeleteResult.InvalidPath)
        assertTrue(StandaloneAgentHost.deleteManagedFile(app, "public/DCIM") is ApiFileDeleteResult.InvalidPath)

        val deletedOwn = StandaloneAgentHost.deleteManagedFile(app, publicUpload.path)
        assertEquals(ApiFileDeleteResult.Deleted(publicUpload.path), deletedOwn)
        assertTrue(
            "删除自有公共文件必须联动清理 MediaStore 记录",
            deletedDownloadUris.contains(Uri.parse(publicUpload.contentUri)),
        )
        assertEquals(ApiFileReadResult.NotFound, StandaloneAgentHost.readManagedFile(app, publicUpload.path))
        assertEquals(ApiFileDeleteResult.NotFound, StandaloneAgentHost.deleteManagedFile(app, publicUpload.path))
    }
    @Test
    fun `nul paths and symlink loops become InvalidPath and broken links are omitted from listing`() {
        val pubRoot = publicRootDir()
        File(pubRoot, "good_t0234.txt").writeText("ok")
        val loopA = File(pubRoot, "loop_a_t0234").apply { delete() }
        val loopB = File(pubRoot, "loop_b_t0234").apply { delete() }
        try {
            Files.createSymbolicLink(loopA.toPath(), loopB.toPath())
            Files.createSymbolicLink(loopB.toPath(), loopA.toPath())

            val nulPaths = listOf("app/bad\u0000name", "public/bad\u0000name")
            nulPaths.forEach { path ->
                assertTrue(StandaloneAgentHost.listManagedFiles(app, path, 100) is ApiFilesListResult.InvalidPath)
                assertTrue(StandaloneAgentHost.readManagedFile(app, path) is ApiFileReadResult.InvalidPath)
                assertTrue(StandaloneAgentHost.deleteManagedFile(app, path) is ApiFileDeleteResult.InvalidPath)
            }

            assertTrue(StandaloneAgentHost.listManagedFiles(app, "public", 100) is ApiFilesListResult.Ready)
            val entries = (StandaloneAgentHost.listManagedFiles(app, "public", 100) as ApiFilesListResult.Ready)
                .json.getJSONArray("entries")
            val names = (0 until entries.length()).map { entries.getJSONObject(it).getString("name") }
            assertTrue(names.contains("good_t0234.txt"))
            assertFalse("循环符号链接条目不得出现在列表中", names.contains("loop_a_t0234"))
            assertFalse("循环符号链接条目不得出现在列表中", names.contains("loop_b_t0234"))

            assertTrue(StandaloneAgentHost.listManagedFiles(app, "public/loop_a_t0234", 100) is ApiFilesListResult.InvalidPath)
            assertTrue(StandaloneAgentHost.readManagedFile(app, "public/loop_a_t0234/file") is ApiFileReadResult.InvalidPath)
            assertTrue(StandaloneAgentHost.deleteManagedFile(app, "public/loop_a_t0234") is ApiFileDeleteResult.InvalidPath)
        } finally {
            loopA.delete()
            loopB.delete()
            File(pubRoot, "good_t0234.txt").delete()
        }
    }

    @Test
    fun `public upload ledger writes atomically logs failures and preserves old ledger when write fails`() {
        installFakeDownloadsProvider()
        val ledgerFile = File(app.filesDir, "managed_public_uploads.json").apply { delete() }
        fun tempLedgerFiles() = app.filesDir.listFiles().orEmpty()
            .filter { it.name.startsWith(".managed-public-uploads-") }

        val first = StandaloneAgentHost.uploadFile(
            app,
            java.io.ByteArrayInputStream("one".toByteArray()),
            3L,
            "text/plain",
            "ledger1_t0234.txt",
        )
        assertTrue("first upload failed: ${first.errorCode} ${first.error}", first.ok)
        assertTrue(ledgerFile.isFile)
        assertTrue(JSONObject(ledgerFile.readText()).keys().asSequence().any { it.endsWith("ledger1_t0234.txt") })
        assertTrue(tempLedgerFiles().isEmpty())

        ShadowLog.clear()
        ledgerFile.writeText("{not-json")
        val second = StandaloneAgentHost.uploadFile(
            app,
            java.io.ByteArrayInputStream("two".toByteArray()),
            3L,
            "text/plain",
            "ledger2_t0234.txt",
        )
        assertTrue("second upload failed: ${second.errorCode} ${second.error}", second.ok)
        assertTrue(
            "台账解析失败须记录告警日志",
            ShadowLog.getLogsForTag("ObotDeviceCapability").any { it.msg.contains("台账") },
        )
        assertTrue(JSONObject(ledgerFile.readText()).keys().asSequence().any { it.endsWith("ledger2_t0234.txt") })
        assertTrue(tempLedgerFiles().isEmpty())

        val oldLedger = ledgerFile.readText()
        val dir = app.filesDir
        val originalPerms = Files.getPosixFilePermissions(dir.toPath())
        ShadowLog.clear()
        try {
            Files.setPosixFilePermissions(
                dir.toPath(),
                setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_EXECUTE),
            )
            val third = StandaloneAgentHost.uploadFile(
                app,
                java.io.ByteArrayInputStream("three".toByteArray()),
                5L,
                "text/plain",
                "ledger3_t0234.txt",
            )
            assertTrue("ledger failure must not fail upload: ${third.errorCode} ${third.error}", third.ok)
        } finally {
            Files.setPosixFilePermissions(dir.toPath(), originalPerms)
        }
        assertEquals("台账写入失败必须保留旧内容", oldLedger, ledgerFile.readText())
        assertTrue(tempLedgerFiles().isEmpty())
        assertTrue(
            "台账写入失败须记录告警日志",
            ShadowLog.getLogsForTag("ObotDeviceCapability").any { it.msg.contains("台账") },
        )

        // 目标被非空目录占据：临时文件可创建并写入，但原子重命名必然失败，须清理临时文件。
        ledgerFile.delete()
        ledgerFile.mkdirs()
        File(ledgerFile, "keep.txt").writeText("keep")
        ShadowLog.clear()
        try {
            val moveFailed = StandaloneAgentHost.uploadFile(
                app,
                java.io.ByteArrayInputStream("four".toByteArray()),
                4L,
                "text/plain",
                "ledger4_t0234.txt",
            )
            assertTrue("move failure must not fail upload: ${moveFailed.errorCode} ${moveFailed.error}", moveFailed.ok)
            assertTrue(
                "原子重命名失败须记录告警日志",
                ShadowLog.getLogsForTag("ObotDeviceCapability").any { it.msg.contains("台账") },
            )
            assertTrue("写入/移动失败须清理已创建临时文件", tempLedgerFiles().isEmpty())
            assertTrue(File(ledgerFile, "keep.txt").isFile)
        } finally {
            ledgerFile.deleteRecursively()
        }
    }
}
