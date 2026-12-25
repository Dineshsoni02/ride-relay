package com.bajajnav.relay;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.PowerManager;
import android.provider.Settings;

/**
 * Battery optimisation is the usual reason a bike link dies with the screen
 * off: many phones freeze or kill a background app within minutes, foreground
 * service or not. Being on the "unrestricted" list is what keeps the relay and
 * the wake-on-bike watch alive in a pocket.
 */
final class Power {
    private Power() {
    }

    /** True when the system will not doze or restrict this app in the background. */
    static boolean unrestricted(Context c) {
        if (Build.VERSION.SDK_INT < 23) {
            return true;
        }
        try {
            PowerManager pm = (PowerManager) c.getSystemService(Context.POWER_SERVICE);
            return pm == null || pm.isIgnoringBatteryOptimizations(c.getPackageName());
        } catch (Exception e) {
            return true; // cannot tell; do not nag
        }
    }

    /** Ask the system dialog to exempt the app; falls back to the settings list. */
    static void request(Activity a) {
        if (Build.VERSION.SDK_INT < 23) {
            return;
        }
        try {
            a.startActivity(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + a.getPackageName())));
        } catch (Exception e) {
            try {
                a.startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception e2) {
                Lg.w("battery settings unavailable: " + e2);
            }
        }
    }
}
