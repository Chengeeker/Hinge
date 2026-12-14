package com.hinge.standby;

final class StandbyPolicy {
    static boolean supports(int version) {
        return (version >= 225 && version <= 234) || usesHostBridge(version);
    }

    static boolean usesHostBridge(long version) {
        return version == 235 || hasModuleSwitch(version);
    }

    static boolean hasModuleSwitch(long version) {
        return version == 236 || version == 237 || version == 238;
    }

    static boolean inScope(boolean system, String process, String pkg, boolean first) {
        return !system && first && HostIdentity.PACKAGE.equals(process)
                && HostIdentity.PACKAGE.equals(pkg);
    }

    private StandbyPolicy() {}
}
