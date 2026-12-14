package com.hinge.office

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class PhoneShortcutsTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val manager get() = checkNotNull(context.getSystemService(ShortcutManager::class.java))
    private val mapping get() = File(context.noBackupFilesDir, "phone-shortcuts.json")
    private val id = "BA".repeat(32)
    private val phone = "OnePlus 13"

    private fun share(token: String, action: String = Intent.ACTION_SEND) =
        Intent(action).putExtra(Intent.EXTRA_SHORTCUT_ID, token)

    @Test fun publishesModelAndOpaqueIdForTheDeclaredHingeTarget() {
        PhoneShortcuts(context).remember(id, phone)
        val shortcut = manager.dynamicShortcuts.single()
        assertEquals(phone, shortcut.shortLabel.toString())
        assertEquals(ComponentName(context, MainActivity::class.java), shortcut.activity)
        assertFalse(shortcut.id.contains(id))
        val launch = checkNotNull(shortcut.intent)
        assertEquals(Intent.ACTION_MAIN, launch.action)
        assertNull(launch.extras)
        assertNull(PhoneShortcuts(context).target(launch))
        val android = "http://schemas.android.com/apk/res/android"
        val values = mutableMapOf<String, String>()
        context.resources.getXml(R.xml.phone_shortcuts).use { xml ->
            while (xml.next() != XmlPullParser.END_DOCUMENT) {
                if (xml.eventType != XmlPullParser.START_TAG) continue
                val field = when (xml.name) {
                    "share-target" -> "targetClass"
                    "data" -> "mimeType"
                    "category" -> "name"
                    else -> continue
                }
                values[field] = checkNotNull(xml.getAttributeValue(android, field))
            }
        }
        assertEquals(MainActivity::class.java.name, values["targetClass"])
        assertEquals("*/*", values["mimeType"])
        assertEquals(values["name"], shortcut.categories?.single())
    }

    @Test fun coldStartResolvesSingleMultipleAndTextButNotUnrecognizedIntentExtras() {
        PhoneShortcuts(context).remember(id, phone)
        val token = manager.dynamicShortcuts.single().id
        val one = Uri.parse("content://example/files/1")
        val two = Uri.parse("content://example/files/2")
        val opened = PhoneShortcuts(context)
        val expected = PhoneShortcut(id, phone)
        assertEquals(expected, opened.target(share(token).setType("image/jpeg").putExtra(Intent.EXTRA_STREAM, one)))
        assertEquals(expected, opened.target(share(token, Intent.ACTION_SEND_MULTIPLE).setType("*/*")
            .putParcelableArrayListExtra(Intent.EXTRA_STREAM, arrayListOf(one, two))))
        assertEquals(expected, opened.target(share(token).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "example")))
        assertNull(opened.target(Intent(Intent.ACTION_SEND)))
        assertNull(opened.target(share(token, Intent.ACTION_VIEW)))
        assertNull(opened.target(share(id)))
        assertNull(opened.target(share("hinge-phone-" + "0".repeat(32))))
        assertNull(opened.target(share(phone)))
    }

    @Test fun deduplicateBySigningIdentityAndDisambiguateSameModelWithoutUsingTheFingerprint() {
        val shortcuts = PhoneShortcuts(context)
        shortcuts.remember(id, "old")
        val first = manager.dynamicShortcuts.single().id
        shortcuts.remember(id, "\nOnePlus \u202e13\u0000")
        assertEquals(first, manager.dynamicShortcuts.single().id)
        assertEquals(phone, shortcuts.list().single().name)
        val second = "BC".repeat(32)
        shortcuts.remember(second, phone)
        val phones = shortcuts.list()
        assertEquals(listOf(second, id), phones.map { it.id })
        assertEquals(2, phones.map { it.name }.distinct().size)
        assertEquals(phones.map { it.name }.toSet(), manager.dynamicShortcuts.map { it.shortLabel.toString() }.toSet())
        assertEquals(id, shortcuts.target(share(first))?.id)
        shortcuts.forget(id)
        assertNull(shortcuts.target(share(first)))
        assertEquals(second, shortcuts.list().single().id)
        assertEquals(phone, manager.dynamicShortcuts.single().shortLabel.toString())
        shortcuts.remember(id, phone)
        assertNull(shortcuts.target(share(first)))
    }

    @Test fun keepFourRecentPeersPreservingUnrelatedDynamicShortcuts() {
        val other = ShortcutInfo.Builder(context, "unrelated").setShortLabel("Other")
            .setIntent(Intent(context, MainActivity::class.java).setAction(Intent.ACTION_MAIN)).build()
        assertTrue(manager.addDynamicShortcuts(listOf(other)))
        val shortcuts = PhoneShortcuts(context)
        val ids = (1..6).map { it.toString().repeat(64) }
        ids.forEachIndexed { index, key -> shortcuts.remember(key, "Phone $index") }
        assertEquals(ids.reversed().take(4), shortcuts.list().map { it.id })
        val dynamic = manager.dynamicShortcuts
        assertEquals(4, dynamic.count { it.id != other.id })
        assertTrue(dynamic.any { it.id == other.id })
        assertEquals(ids.last(), shortcuts.target(share(dynamic.first { it.shortLabel.toString() == "Phone 5" }.id))?.id)
    }

    @Test fun expireBeforeLookupAndRemoveStaleSystemRowsOnRefresh() {
        var now = 1_800_000_000_000L
        val shortcuts = PhoneShortcuts(context) { now }
        shortcuts.remember(id, phone)
        val token = manager.dynamicShortcuts.single().id
        now += 7L * 24 * 60 * 60 * 1000 - 1
        assertEquals(id, shortcuts.target(share(token))?.id)
        now++
        assertNull(shortcuts.target(share(token)))
        shortcuts.refresh()
        assertTrue(manager.dynamicShortcuts.isEmpty())
        assertTrue(shortcuts.list().isEmpty())
        shortcuts.remember(id, phone)
        assertNotEquals(token, manager.dynamicShortcuts.single().id)
        now--
        assertTrue(shortcuts.list().isEmpty())
    }

    @Test fun corruptOrAmbiguousStorageAndInvalidPeerInformationFailClosed() {
        val shortcuts = PhoneShortcuts(context)
        shortcuts.remember("emulator", phone)
        shortcuts.remember(id, "\u0000\t\u202e")
        assertTrue(shortcuts.list().isEmpty())
        shortcuts.remember(id, phone)
        assertTrue(mapping.exists())
        assertFalse(File(context.filesDir, mapping.name).exists())
        val token = manager.dynamicShortcuts.single().id
        shortcuts.remember("12".repeat(32), "second")
        val data = JSONArray(mapping.readText())
        data.getJSONObject(0).put("token", token)
        mapping.writeText(data.toString())
        assertNull(shortcuts.target(share(token)))
        mapping.writeText("{")
        shortcuts.refresh()
        assertNull(shortcuts.target(share(token)))
        assertTrue(manager.dynamicShortcuts.isEmpty())
    }
}
