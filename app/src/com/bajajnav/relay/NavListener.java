package com.bajajnav.relay;

import android.app.Notification;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

/**
 * The one notification listener. It feeds Maps navigation into NavState and
 * dialer notifications into PhoneBridge, so a caller's name can reach the
 * cluster.
 *
 * Having a single listener matters: Android allows one component to hold the
 * notification-access grant per app, and the phone's dialer already relies on
 * this grant for caller names.
 */
public class NavListener extends NotificationListenerService {
    /** A route that ends this close to its destination counts as an arrival. */
    private static final int ARRIVAL_METERS = 120;

    private static volatile boolean connected = false;
    /** Key of the navigation notification, so that no other Maps one can end the route. */
    private String navKey;

    static boolean isConnected() {
        return connected;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        ManeuverMatcher.prime(this);
        PhoneBridge.get().attach(this);
    }

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        connected = true;
        PhoneBridge.get().attach(this);
        Lg.i("notification listener connected");
        // Whatever is already up: a route started, or a call answered, before
        // the listener was (re)connected may not be posted again for a while.
        PhoneBridge.get().scanActive();
        try {
            StatusBarNotification[] active = getActiveNotifications();
            if (active != null) {
                for (StatusBarNotification sbn : active) {
                    maps(sbn);
                }
            }
        } catch (Exception e) {
            Lg.w("reading current notifications failed: " + e);
        }
    }

    @Override
    public void onListenerDisconnected() {
        super.onListenerDisconnected();
        connected = false;
        Lg.w("notification listener disconnected");
        if (android.os.Build.VERSION.SDK_INT >= 24) {
            requestRebind(new android.content.ComponentName(this, NavListener.class));
        }
    }

    @Override
    public void onDestroy() {
        PhoneBridge.get().detach(this);
        super.onDestroy();
    }

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null) {
            return;
        }
        // The dialer first: it is cheap and must not be skipped if the Maps
        // parser below throws on an odd notification.
        PhoneBridge.get().onNotification(sbn);
        maps(sbn);
    }

    private void maps(StatusBarNotification sbn) {
        if (sbn == null || !NavParser.GMAPS.equals(sbn.getPackageName())) {
            return;
        }
        Notification n = sbn.getNotification();
        try {
            boolean nav = NavParser.isNavigation(n);
            Lg.i("maps notif id=" + sbn.getId() + " tag=" + sbn.getTag()
                    + " cat=" + (n == null ? "?" : n.category)
                    + " flags=0x" + (n == null ? "?" : Integer.toHexString(n.flags))
                    + " nav=" + nav);
            if (!nav) {
                return;
            }
            navKey = sbn.getKey();
            NavParser.dumpExtras(n);
            if (NavParser.parse(n)) {
                RelayService.kick();
            }
        } catch (Exception e) {
            Lg.w("maps parse error: " + e);
        }
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification sbn) {
        // An app call ends when its notification goes away.
        PhoneBridge.get().onNotificationRemoved(sbn);
        if (sbn == null || !NavParser.GMAPS.equals(sbn.getPackageName())) {
            return;
        }
        Notification n = sbn.getNotification();
        if (navKey != null ? navKey.equals(sbn.getKey()) : NavParser.isNavigation(n)) {
            navKey = null;
            Lg.i("maps navigation notification removed");
            int left = NavState.totalMeters;
            if (NavState.active && NavState.arrivedUntilMs == 0
                    && left > 0 && left <= ARRIVAL_METERS) {
                // The route ended on the doorstep, not by being cancelled miles
                // out: show the arrival flag for a moment before going blank.
                Lg.i("route ended " + left + " m out -> destination reached");
                NavState.arrive(RelayService.ARRIVE_HOLD_MS);
            } else {
                NavState.clear();
            }
            RelayService.kick();
        }
    }
}
