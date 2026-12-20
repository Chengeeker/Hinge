package com.hinge.office

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.PatternMatcher
import android.os.Process
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

@Suppress("DEPRECATION")
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class PhoneSystemShareTest {
    private val first = Uri.parse("content://files.example/document/primary%3ADownload%2Fone.txt")
    private val second = Uri.parse("content://files.example/document/two")
    private val granted = mutableSetOf<Uri>()
    private val context = object : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
        override fun checkUriPermission(uri: Uri, pid: Int, uid: Int, modeFlags: Int): Int {
            assertEquals(Process.myPid(), pid)
            assertEquals(Process.myUid(), uid)
            assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, modeFlags)
            return if (uri in granted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
        }
    }

    private fun provider(owner: String = "example.sender", grants: Boolean = true, prefix: String? = null) {
        shadowOf(context.packageManager).addOrUpdateProvider(ProviderInfo().apply {
            name = "$owner.Documents"
            packageName = owner
            authority = "files.example"
            applicationInfo = ApplicationInfo().apply { packageName = owner; uid = Process.myUid() + 1 }
            grantUriPermissions = grants
            if (prefix != null) uriPermissionPatterns = arrayOf(PatternMatcher(prefix, PatternMatcher.PATTERN_PREFIX))
        })
    }

    @Before fun setup() {
        provider()
        granted.addAll(listOf(first, second))
    }

    private fun row(uri: Uri, type: String = "text/plain"): ShareRow =
        mapOf("uri" to uri, "name" to "分享文本.txt", "mimeType" to type)

    private fun send(vararg rows: ShareRow): Intent {
        val chooser = buildPhoneSystemChooser(context, rows.toList())
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        assertEquals(listOf(ComponentName(context, MainActivity::class.java)),
            chooser.getParcelableArrayExtra(Intent.EXTRA_EXCLUDE_COMPONENTS)?.toList())
        val target = requireNotNull(chooser.getParcelableExtra<Intent>(Intent.EXTRA_INTENT))
        assertNull(target.component)
        assertNull(target.getPackage())
        assertNull(target.data)
        assertNull(target.selector)
        assertEquals(target.clipData, chooser.clipData)
        assertEquals(target.flags, chooser.flags)
        return target
    }

    private fun rejected(vararg rows: ShareRow) {
        val error = assertThrows(IOException::class.java) { buildPhoneSystemChooser(context, rows.toList()) }
        assertNull(error.cause)
        assertEquals("无法分享所选文件，请从系统文件选择器重新选择", error.message)
    }

    @Test fun realTextFileRemainsAStreamWithOnlyReadAccess() {
        val target = send(row(first, "TEXT/PLAIN; charset=utf-8") +
            mapOf(Intent.EXTRA_TEXT to "private", "otherUri" to second))
        assertEquals(Intent.ACTION_SEND, target.action)
        assertEquals("text/plain", target.type)
        assertEquals(setOf(Intent.EXTRA_STREAM), target.extras!!.keySet())
        assertEquals(first, target.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, target.flags)
        val clip = target.clipData!!
        assertEquals(1, clip.itemCount)
        assertEquals(first, clip.getItemAt(0).uri)
        assertNull(clip.getItemAt(0).text)
        assertNull(clip.getItemAt(0).intent)
    }

    @Test fun multipleFilesPreserveOrderAndReportTheCommonMimeType() {
        val target = send(row(second, "image/png"), row(first, "image/jpeg"))
        assertEquals(Intent.ACTION_SEND_MULTIPLE, target.action)
        assertEquals("image/*", target.type)
        assertEquals(setOf(Intent.EXTRA_STREAM), target.extras!!.keySet())
        assertEquals(listOf(second, first), target.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM))
        assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, target.flags)
        val clip = target.clipData!!
        assertEquals(listOf(second, first), (0 until clip.itemCount).map { clip.getItemAt(it).uri })
        assertEquals("*/*", send(row(first), row(second, "image/png")).type)
        assertEquals("application/octet-stream", send(row(first, "bad\nmime")).type)
    }

    @Test fun actualTextNeverExposesItsDesktopCacheFile() = runBlocking {
        val sources = PhoneSources(context)
        val rows = sources.prepare(emptyList(), "私有文本")
        try {
            val textRow = rows.single()
            assertFalse(textRow.values.contains("私有文本"))
            val target = send(textRow)
            assertEquals(Intent.ACTION_SEND, target.action)
            assertEquals("text/plain", target.type)
            assertEquals(setOf(Intent.EXTRA_TEXT), target.extras!!.keySet())
            assertEquals("私有文本", target.getStringExtra(Intent.EXTRA_TEXT))
            assertEquals(0, target.flags)
            assertNull(target.clipData)
            val mixed = assertThrows(IOException::class.java) { send(row(first), textRow) }
            assertEquals("请将文字和文件分开分享", mixed.message)
        } finally {
            sources.release(rows)
        }
    }

    @Test fun materializedFilesUseTheOriginalGrantAndDesktopStillUsesTheCopy() = runBlocking {
        val sources = PhoneSources(context)
        shadowOf(context.contentResolver).registerInputStream(first, "source".byteInputStream())
        val cached = sources.materialize(row(first))
        try {
            assertFalse(cached.values.contains(first))
            assertEquals("source", sources.open(cached).bufferedReader().use { it.readText() })
            assertEquals(first, send(cached).getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
            granted.clear()
            rejected(cached)
            rejected(cached.toMap())
        } finally {
            sources.release(listOf(cached))
        }
        assertFalse(File(cached["path"] as String).exists())
    }

    @Test fun oneRevokedGrantOrUnshareableProviderBlocksTheWholeSelection() {
        granted.remove(second)
        rejected(row(first), row(second))
        provider(grants = false)
        rejected(row(first))
        provider(prefix = "/other/")
        rejected(row(first))
        provider(prefix = "/document/")
        assertEquals(first, send(row(first)).getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
    }

    @Test fun ourProvidersAreRejectedEvenWithAnUnrelatedAuthority() {
        val uri = Uri.parse("content://alias.example/document/one")
        shadowOf(context.packageManager).addOrUpdateProvider(ProviderInfo().apply {
            name = "LocalProvider"
            packageName = context.packageName
            authority = uri.authority
            grantUriPermissions = true
        })
        granted.add(uri)
        rejected(row(uri))
    }

    @Test fun invalidAndAmbiguousSourcesCannotEscapeThroughTheChooser() {
        rejected(mapOf("path" to "/private/path", "originalText" to "private"))
        for (value in listOf("file:///private/path", "https://files.example/private",
            "content://0@files.example/private", "content://files%2eexample/private",
            "content://files.example/%2e%2e/private", "content://files.example",
            "content://missing.example/private")) {
            val uri = Uri.parse(value)
            granted.add(uri)
            rejected(row(uri))
        }
    }
}
