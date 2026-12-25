package com.bajajnav.relay;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

/**
 * Brings the relay back after the phone restarts or the app is updated, so the
 * rider does not have to open the app once before every first ride of the day.
 * Does nothing until a bike has been saved, and can be switched off in Advanced.
 */
public class BootReceiver extends BroadcastReceiver {
    static final String K_BOOT = "start_on_boot";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(action)
                && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            return;
        }
        SharedPreferences p = context.getSharedPreferences(RelayService.PREFS, Context.MODE_PRIVATE);
        if (p.getString(RelayService.K_ADDR, null) == null || !p.getBoolean(K_BOOT, true)) {
            return;
        }
        try {
            Intent svc = new Intent(context, RelayService.class);
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(svc);
            } else {
                context.startService(svc);
            }
        } catch (Exception e) {
            // Without the Bluetooth permission the service cannot go foreground;
            // opening the app once fixes that.
            Lg.w("start after boot failed: " + e);
        }
    }
}
