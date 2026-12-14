package com.hinge.standby;

import android.content.Context;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;

import java.security.MessageDigest;

final class HostIdentity {
    static final String PACKAGE = "com.hinge.office";
    private static final String CERT = "3eb0f6708904f8ef916c6a2572e394ba981ee25d64861344cf1921ca7ea17975";

    static boolean isTrusted(Context context) {
        try {
            var flags = PackageManager.PackageInfoFlags.of(PackageManager.GET_SIGNING_CERTIFICATES);
            var info = context.getPackageManager().getPackageInfo(PACKAGE, flags);
            var signers = info.signingInfo.getApkContentsSigners();
            return signers.length == 1 && matches(MessageDigest.getInstance("SHA-256")
                    .digest(signers[0].toByteArray()));
        } catch (Exception e) {
            return false;
        }
    }

    static ComponentName trustedLauncher(Context context) {
        try {
            if (!isTrusted(context)) return null;
            Intent launcher = context.getPackageManager().getLaunchIntentForPackage(PACKAGE);
            ComponentName main = new ComponentName(PACKAGE, PACKAGE + ".MainActivity");
            return launcher != null && main.equals(launcher.getComponent()) ? main : null;
        } catch (SecurityException ignored) {
            return null;
        }
    }

    static boolean matches(byte[] digest) {
        if (digest.length * 2 != CERT.length()) return false;
        for (int i = 0; i < digest.length; i++) {
            if ((digest[i] & 255) != Integer.parseInt(CERT.substring(i * 2, i * 2 + 2), 16)) return false;
        }
        return true;
    }

    private HostIdentity() {}
}
