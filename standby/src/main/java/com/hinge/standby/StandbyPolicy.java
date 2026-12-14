package com.hinge.standby;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

final class StandbyPolicy {
    // Keep a bounded LAN fallback even if the device silently drops BLE callbacks.
    static final long IDLE_RETRY_MS = 5 * 60_000L;

    static boolean supports(int version) {
        return switch (version) {
            case 225, 226, 227, 228, 233 -> true;
            default -> false;
        };
    }

    static boolean inScope(boolean system, String process, String pkg, boolean first) {
        return !system && first && HostIdentity.PACKAGE.equals(process)
                && HostIdentity.PACKAGE.equals(pkg);
    }

    static boolean automatic(Object delay, Object reset) {
        return delay == null && Boolean.FALSE.equals(reset);
    }

    static boolean canBackOff(boolean standby, boolean active, boolean queued, int previousAttempts) {
        // Only failed automatic retries. Never postpone an explicit delay, including zero,
        // the first four attempts (2/5/10/30 seconds), network changes or wake requests.
        return standby && !active && !queued && previousAttempts >= 4;
    }

    // Match Windows HingeWakeProtocol.CreatePayload. This tag only selects a retry
    // schedule. It cannot grant trust, select a transfer destination or start a transfer.
    static boolean sameHost(byte[] bound, String id) throws NoSuchAlgorithmException {
        if (bound == null || bound.length != 13 || bound[0] != 'H' || bound[1] != 'G'
                || bound[2] != 'W' || bound[3] != 1 || bound[4] < 1 || bound[4] > 4
                || id == null || id.trim().isEmpty()) return false;
        byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(id.trim().getBytes(StandardCharsets.UTF_8));
        for (int i = 0; i < 8; i++) {
            if (digest[i] != bound[5 + i]) return false;
        }
        return true;
    }

    private StandbyPolicy() {}
}
