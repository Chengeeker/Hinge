package com.hinge.standby;

final class StandbyPolicy {
    static final int MAX_HOST_VERSION = 242;

    static boolean supports(int version) {
        return (version >= 225 && version <= 234) || usesHostBridge(version);
    }

    static boolean usesHostBridge(long version) {
        return version == 235 || hasModuleSwitch(version);
    }

    static boolean hasModuleSwitch(long version) {
        return version >= 236 && version <= MAX_HOST_VERSION;
    }

    static boolean inScope(boolean system, String process, String pkg, boolean first) {
        return !system && first && HostIdentity.PACKAGE.equals(process)
                && HostIdentity.PACKAGE.equals(pkg);
    }

    private StandbyPolicy() {}
}
