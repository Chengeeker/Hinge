package com.hinge.standby;

import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Intent;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/** A launcher shortcut. Only Hinge can determine whether a session is online. */
public final class ReceiveTile extends TileService {
    @Override
    public void onStartListening() {
        super.onStartListening();
        Tile tile = getQsTile();
        if (tile == null) return;

        boolean available = HostIdentity.trustedLauncher(this) != null;
        tile.setLabel(getString(R.string.tile_name));
        tile.setSubtitle(available ? null : getString(R.string.tile_missing));
        tile.setState(available ? Tile.STATE_INACTIVE : Tile.STATE_UNAVAILABLE);
        tile.updateTile();
    }

    @Override
    public void onClick() {
        super.onClick();
        if (isLocked()) {
            unlockAndRun(this::openHinge);
        } else {
            openHinge();
        }
    }

    private void openHinge() {
        // The app can be replaced or disabled while the panel or unlock prompt is open.
        ComponentName target = HostIdentity.trustedLauncher(this);
        if (target == null) return;
        Intent launch = Intent.makeMainActivity(target).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            PendingIntent action = PendingIntent.getActivity(this, 0, launch,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_ONE_SHOT);
            startActivityAndCollapse(action);
        } catch (SecurityException ignored) {
            // Respect device policy. Never fall back to a broader intent.
        }
    }

}
