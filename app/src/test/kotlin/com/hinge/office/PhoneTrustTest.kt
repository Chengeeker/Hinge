package com.hinge.office

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.spec.ECGenParameterSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class PhoneTrustTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    private fun key() = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()

    private fun request(sender: String, pair: KeyPair, nonce: Int): PhoneOffer {
        val session = PhoneSession("456 789", ByteArray(32) { nonce.toByte() }, true)
        val header = sender.toByteArray()
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { PhoneProof.write(it, pair, session, header) }
        val verified = DataInputStream(ByteArrayInputStream(bytes.toByteArray())).use {
            PhoneProof.verify(it, session, header)
        }
        return PhoneOffer(sender, listOf(PhoneItem("phone.txt", 20L, "text/plain")), verified)
    }

    @Test fun onlyExplicitlyEnrolledKeysSurviveRestartAndCanBeRevoked() {
        val sender = key()
        val approved = request("同名手机", sender, 1)
        val next = request("改名后", sender, 2)
        val duplicate = request(approved.sender, key(), 3)
        val old = PhoneOffer(approved.sender, approved.items)
        val grants = PhoneTrust(context)
        assertFalse(grants.isTrusted(approved))
        assertFalse(grants.remember(old))
        assertTrue(grants.remember(approved))
        val reopened = PhoneTrust(context)
        assertTrue(reopened.isTrusted(next))
        assertFalse(reopened.isTrusted(duplicate))
        assertFalse(reopened.isTrusted(old))
        val entry = reopened.list().single()
        assertEquals(approved.verifiedId, entry.id)
        assertEquals(approved.sender, entry.name)
        assertTrue(reopened.forget(entry.id))
        assertFalse(grants.isTrusted(next))
        assertTrue(grants.list().isEmpty())
    }

    @Test fun grantsStayOutOfBackupAndUnreadableDataDoesNotAuthorize() {
        val grants = PhoneTrust(context)
        val sender = request("手机", key(), 4)
        assertTrue(grants.remember(sender))
        val file = File(context.noBackupFilesDir, "phone-auto-receive.json")
        assertTrue(file.exists())
        assertFalse(File(context.filesDir, file.name).exists())
        file.writeText("{")
        assertFalse(grants.isTrusted(sender))
    }
}
