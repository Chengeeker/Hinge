package com.hinge.standby;

import static org.junit.Assert.*;

import java.util.HexFormat;
import org.junit.Test;

public class StandbyPolicyTest {
    @Test public void restrictToFirstHingePackageAndMainProcess() {
        String host = "com.hinge.office";
        assertTrue(StandbyPolicy.inScope(false, host, host, true));
        assertFalse(StandbyPolicy.inScope(true, host, host, true));
        assertFalse(StandbyPolicy.inScope(false, host, host, false));
        assertFalse(StandbyPolicy.inScope(false, host + ":aux", host, true));
        assertFalse(StandbyPolicy.inScope(false, host, "android", true));
        assertFalse(StandbyPolicy.inScope(false, "system_server", "android", true));
        assertFalse(StandbyPolicy.inScope(false, null, host, true));
    }

    @Test public void denyUntestedVersions() {
        for (int version : new int[]{225, 226, 227, 228, 233})
            assertTrue(StandbyPolicy.supports(version));
        for (int version : new int[]{0, 224, 229, 230, 231, 232, 234, Integer.MAX_VALUE})
            assertFalse(StandbyPolicy.supports(version));
    }

    @Test public void rejectDifferentSigningCertificate() {
        byte[] digest = HexFormat.of().parseHex("3eb0f6708904f8ef916c6a2572e394ba981ee25d64861344cf1921ca7ea17975");
        assertTrue(HostIdentity.matches(digest));
        digest[digest.length - 1] ^= 1;
        assertFalse(HostIdentity.matches(digest));
        assertFalse(HostIdentity.matches(new byte[0]));
    }

    @Test public void immediateAndExplicitDelaysAlwaysPassThrough() {
        assertTrue(StandbyPolicy.automatic(null, false));
        assertFalse(StandbyPolicy.automatic(null, true));
        assertFalse(StandbyPolicy.automatic(0L, false));
        assertFalse(StandbyPolicy.automatic(0L, true));
        assertFalse(StandbyPolicy.automatic(500L, true));
        assertFalse(StandbyPolicy.automatic(1500L, false));
    }

    @Test public void requireStandbyAndNoTaskAfterFastRetries() {
        for (int flags = 0; flags < 8; flags++) {
            for (int attempts = 0; attempts < 8; attempts++) {
                assertEquals(flags == 1 && attempts >= 4,
                        StandbyPolicy.canBackOff((flags & 1) != 0, (flags & 2) != 0,
                                (flags & 4) != 0, attempts));
            }
        }
        assertEquals(300_000L, StandbyPolicy.IDLE_RETRY_MS);
    }

    @Test public void matchWindowsDeviceTagWithoutCaseFoldingOrUsingNames() throws Exception {
        byte[] payload = HexFormat.of().parseHex("48475701012ea629948413f852");
        String host = "windows-test-device";
        assertTrue(StandbyPolicy.sameHost(payload, host));
        assertTrue(StandbyPolicy.sameHost(payload, " " + host + " "));
        assertFalse(StandbyPolicy.sameHost(payload, "Windows-test-device"));
        assertFalse(StandbyPolicy.sameHost(payload, "another-host"));
        assertFalse(StandbyPolicy.sameHost(payload, ""));
        assertFalse(StandbyPolicy.sameHost(null, host));
        assertFalse(StandbyPolicy.sameHost(new byte[12], host));
        payload[12] ^= 1;
        assertFalse(StandbyPolicy.sameHost(payload, host));
    }

    @Test public void rejectBrokenOrFutureBeaconFormats() throws Exception {
        byte[] payload = HexFormat.of().parseHex("48475701012ea629948413f852");
        for (int kind = 0; kind < 256; kind++) {
            payload[4] = (byte) kind;
            assertEquals(kind >= 1 && kind <= 4, StandbyPolicy.sameHost(payload, "windows-test-device"));
        }
        payload[4] = 1;
        for (int i = 0; i < 4; i++) {
            payload[i] ^= 1;
            assertFalse(StandbyPolicy.sameHost(payload, "windows-test-device"));
            payload[i] ^= 1;
        }
    }
}
