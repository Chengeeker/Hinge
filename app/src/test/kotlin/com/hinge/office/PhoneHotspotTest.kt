package com.hinge.office

import android.Manifest
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.Result
import com.google.zxing.client.result.WifiResultParser
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.Decoder
import org.junit.Assert.*
import org.junit.Test

class PhoneHotspotTest {
    @Test fun grantsNearbyWifiInsteadOfLocationOnRecentPhones() {
        assertTrue(hotspotPermissions(25).isEmpty())
        for (api in listOf(26, 31, 32)) {
            assertEquals(setOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION),
                hotspotPermissions(api).toSet())
        }
        assertEquals(Manifest.permission.NEARBY_WIFI_DEVICES, hotspotPermissions(33).single())
        assertEquals(Manifest.permission.NEARBY_WIFI_DEVICES, hotspotPermissions(37).single())
    }

    @Test fun qrRoundTripsUnicodeAndEscapedWifiFields() {
        val network = HotspotNetwork("手机, A;B", "p\\a:s;s,\"word", false)
        val code = network.wifiCode()
        assertEquals("WIFI:T:WPA;S:手机\\, A\\;B;P:p\\\\a\\:s\\;s\\,\\\"word;;", code)
        val bits = QRCodeWriter().encode(code, BarcodeFormat.QR_CODE, 1, 1,
            mapOf(EncodeHintType.MARGIN to 0, EncodeHintType.CHARACTER_SET to "UTF-8"))
        val read = Decoder().decode(bits)
        val parsed = WifiResultParser().parse(Result(read.text, read.rawBytes, emptyArray(), BarcodeFormat.QR_CODE))
        assertEquals(network.name, parsed.ssid)
        assertEquals(network.password, parsed.password)
        assertEquals("WPA", parsed.networkEncryption)
        assertEquals("WIFI:T:SAE;S:Phone;P:12345678;;", HotspotNetwork("Phone", "12345678", true).wifiCode())
    }

    @Test fun neverAdvertisesMissingCredentials() {
        assertThrows(IllegalArgumentException::class.java) { HotspotNetwork("", "12345678", false) }
        assertThrows(IllegalArgumentException::class.java) { HotspotNetwork("Phone", "", false) }
    }

    @Test fun dismissReleasesOnceAndClosesLateCallbacks() {
        var released = 0
        val request = HotspotRequest()
        assertTrue(request.attach(AutoCloseable { released++ }))
        assertEquals(0, released)
        request.close()
        request.close()
        assertEquals(1, released)
        val dismissed = HotspotRequest()
        dismissed.close()
        assertFalse(dismissed.attach(AutoCloseable { released++ }))
        assertEquals(2, released)
    }
}
