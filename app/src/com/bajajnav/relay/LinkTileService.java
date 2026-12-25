package com.bajajnav.relay;

import android.content.Intent;
import android.os.Build;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/**
 * Quick Settings tile: shows the bike link and toggles it, so connecting does
 * not need the app open — pull down the shade and tap.
 */
public class LinkTileService extends TileService implements ClusterLink.Listener {

    @Override
    public void onStartListening() {
        super.onStartListening();
        ClusterLink.get().init(this);
        ClusterLink.get().addListener(this);
        refresh();
    }

    @Override
    public void onStopListening() {
        ClusterLink.get().removeListener(this);
        super.onStopListening();
    }

    @Override
    public void onClick() {
        super.onClick();
        ClusterLink link = ClusterLink.get();
        if (link.isReady() || link.isConnected()) {
            link.disconnect();
        } else {
            try {
                Intent svc = new Intent(this, RelayService.class)
                        .setAction(RelayService.ACTION_CONNECT);
                if (Build.VERSION.SDK_INT >= 26) {
                    startForegroundService(svc);
                } else {
                    startService(svc);
                }
            } catch (Exception e) {
                // The service could not be started from here (Android 14 does
                // not always allow it from a tile). The link itself can still
                // be asked; the service joins when the app is next opened.
                Lg.w("tile could not start the service (" + e + ") — connecting anyway");
                RelayService.connectSaved(this);
            }
        }
        refresh();
    }

    private void refresh() {
        Tile t = getQsTile();
        if (t == null) {
            return;
        }
        ClusterLink link = ClusterLink.get();
        boolean saved = getSharedPreferences(RelayService.PREFS, MODE_PRIVATE)
                .getString(RelayService.K_ADDR, null) != null;
        String sub;
        if (!saved) {
            t.setState(Tile.STATE_UNAVAILABLE);
            sub = "No bike saved";
        } else if (link.isReady()) {
            t.setState(Tile.STATE_ACTIVE);
            sub = "Connected";
        } else if (link.isConnected()) {
            t.setState(Tile.STATE_ACTIVE);
            sub = "Connecting…";
        } else if (link.isWatching()) {
            t.setState(Tile.STATE_INACTIVE);
            sub = "Watching for bike";
        } else {
            t.setState(Tile.STATE_INACTIVE);
            sub = "Tap to connect";
        }
        t.setLabel("Bike link");
        if (Build.VERSION.SDK_INT >= 29) {
            t.setSubtitle(sub);
        }
        t.updateTile();
    }

    // ------------------------------------------------------ ClusterLink listener

    @Override
    public void onDevice(String name, String address, int rssi) {
    }

    @Override
    public void onConnection(boolean connected, String address, String name) {
        refresh();
    }

    @Override
    public void onStatus(String status) {
        refresh();
    }
}
