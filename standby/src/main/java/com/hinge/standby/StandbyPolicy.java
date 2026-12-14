package com.hinge.standby;

final class StandbyPolicy {
    static boolean supports(int version) {
        return version >= 225 && version <= 235;
    }

    static boolean inScope(boolean system, String process, String pkg, boolean first) {
        return !system && first && HostIdentity.PACKAGE.equals(process)
                && HostIdentity.PACKAGE.equals(pkg);
    }

    private StandbyPolicy() {}
}
