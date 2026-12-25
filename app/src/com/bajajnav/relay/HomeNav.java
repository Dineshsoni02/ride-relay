package com.bajajnav.relay;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

/**
 * "Take me home": start Google Maps navigation to the rider's saved home, in
 * two-wheeler mode. Triggered by the cluster's take-me-home key, or by the
 * button on the main screen.
 *
 * Android 10+ does not let a background app open an activity. From the cluster
 * key Maps is opened directly once the rider has granted "Display over other
 * apps"; without that, a heads-up notification opens Maps with one tap.
 */
final class HomeNav {
    private static final String MAPS = "com.google.android.apps.maps";
    private static final String CHANNEL = "home";
    /** 42 is the link notification, 43 the updater's. */
    private static final int NOTIF_ID = 44;

    private HomeNav() {
    }

    static String destination(Context c) {
        String d = c.getSharedPreferences(RelayService.PREFS, Context.MODE_PRIVATE)
                .getString(RelayService.K_HOME, "");
        return d == null ? "" : d.trim();
    }

    static boolean hasHome(Context c) {
        return !destination(c).isEmpty();
    }

    /** Whether Maps can be opened straight from the cluster key (no tap needed). */
    static boolean canOpenFromBackground(Context c) {
        return Build.VERSION.SDK_INT < 29 || Settings.canDrawOverlays(c);
    }

    private static Intent mapsIntent(String dest) {
        // mode=l is Google Maps' two-wheeler mode (India); Maps falls back to
        // driving where it is not offered.
        Uri uri = Uri.parse("google.navigation:q=" + Uri.encode(dest) + "&mode=l");
        Intent i = new Intent(Intent.ACTION_VIEW, uri);
        i.setPackage(MAPS);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return i;
    }

    /**
     * Start navigation home. {@code fromCluster} adds the notification fallback
     * because the app is usually in the background when the key is pressed.
     * Returns false when no home is saved or Maps is missing.
     */
    static boolean start(Context c, boolean fromCluster) {
        String dest = destination(c);
        if (dest.isEmpty()) {
            Lg.w("take me home: no home saved (Advanced → Take me home)");
            return false;
        }
        Intent i = mapsIntent(dest);
        if (i.resolveActivity(c.getPackageManager()) == null) {
            Lg.w("take me home: Google Maps is not installed");
            return false;
        }
        // Only when the direct launch cannot work: a notification left behind
        // after Maps did open would start navigation again when tapped later.
        boolean needsTap = fromCluster && !canOpenFromBackground(c);
        if (needsTap) {
            postNotification(c, i);
        }
        try {
            c.startActivity(i);
            Lg.i("take me home -> Google Maps to \"" + dest + "\""
                    + (needsTap ? " (or tap the notification)" : ""));
        } catch (Exception e) {
            Lg.w("take me home: could not open Maps (" + e + ")");
            if (fromCluster && !needsTap) {
                postNotification(c, i);
            }
        }
        return true;
    }

    private static void postNotification(Context c, Intent maps) {
        try {
            NotificationManager nm =
                    (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) {
                return;
            }
            Notification.Builder b;
            if (Build.VERSION.SDK_INT >= 26) {
                if (nm.getNotificationChannel(CHANNEL) == null) {
                    nm.createNotificationChannel(new NotificationChannel(CHANNEL,
                            "Take me home", NotificationManager.IMPORTANCE_HIGH));
                }
                b = new Notification.Builder(c, CHANNEL);
            } else {
                b = new Notification.Builder(c).setPriority(Notification.PRIORITY_HIGH);
            }
            PendingIntent pi = PendingIntent.getActivity(c, 7, maps,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            b.setContentTitle("Navigate home")
                    .setContentText("Tap to start Google Maps to " + destination(c))
                    .setSmallIcon(android.R.drawable.ic_menu_directions)
                    .setAutoCancel(true)
                    .setContentIntent(pi);
            nm.notify(NOTIF_ID, b.build());
        } catch (Exception e) {
            Lg.w("take me home notification failed: " + e);
        }
    }
}
