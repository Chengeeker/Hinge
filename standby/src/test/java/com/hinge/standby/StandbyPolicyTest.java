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
        for (int version = 225; version <= 238; version++)
            assertTrue(StandbyPolicy.supports(version));
        for (int version : new int[]{0, 224, 239, Integer.MAX_VALUE})
            assertFalse(StandbyPolicy.supports(version));
    }

    @Test public void onlyVerifiedBridgeVersionsUseTheHostEntryPoint() {
        assertTrue(StandbyPolicy.usesHostBridge(235));
        assertFalse(StandbyPolicy.hasModuleSwitch(235));
        assertTrue(StandbyPolicy.usesHostBridge(236));
        assertTrue(StandbyPolicy.hasModuleSwitch(236));
        assertTrue(StandbyPolicy.usesHostBridge(237));
        assertTrue(StandbyPolicy.hasModuleSwitch(237));
        assertTrue(StandbyPolicy.usesHostBridge(238));
        assertTrue(StandbyPolicy.hasModuleSwitch(238));
        for (long version : new long[]{225, 234, 239, (1L << 32) + 236, Long.MAX_VALUE}) {
            assertFalse(StandbyPolicy.usesHostBridge(version));
            assertFalse(StandbyPolicy.hasModuleSwitch(version));
        }
    }

    @Test public void rejectDifferentSigningCertificate() {
        byte[] digest = HexFormat.of().parseHex("3eb0f6708904f8ef916c6a2572e394ba981ee25d64861344cf1921ca7ea17975");
        assertTrue(HostIdentity.matches(digest));
        digest[digest.length - 1] ^= 1;
        assertFalse(HostIdentity.matches(digest));
        assertFalse(HostIdentity.matches(new byte[0]));
    }
}
