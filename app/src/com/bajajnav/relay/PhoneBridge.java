package com.bajajnav.relay;

import android.app.Notification;
import android.app.PendingIntent;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.service.notification.StatusBarNotification;
import android.telephony.PhoneStateListener;
import android.telephony.TelephonyManager;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * Everything the cluster knows about the phone that is not navigation: who is
 * calling, and how many calls were missed.
 *
 * This is a port of the official app's call bookkeeping in
 * {@code com.bajajconnect.ble.BleService} and {@code enums.CallState}. The
 * cluster's text field is 32 bytes, so the caller line is all that is sent.
 */
final class PhoneBridge {
    // CallState values, from com.bajajconnect.enums.CallState.
    static final int CALL_NONE = 0;
    static final int CALL_INCOMING = 1;
    static final int CALL_OUTGOING = 2;
    static final int CALL_ACTIVE = 3;
    static final int CALL_ENDED = 4;

    /** Set of package names that mean "this is a phone call", not a notification. */
    private static final Set<String> DIALER_PACKAGES = new HashSet<>(Arrays.asList(
            "com.android.server.telecom",
            "com.android.phone",
            "com.android.dialer",
            "com.google.android.dialer",
            "com.samsung.android.dialer",
            "com.samsung.android.incallui",
            "com.google.android.apps.dialer",
            "com.android.incallui"));

    /** The two alert types the cluster understands (enums.Alert). */
    private static final int ALERT_SMS = 1;
    private static final int ALERT_WHATSAPP = 2;

    private static final Set<String> SMS_PACKAGES = new HashSet<>(Arrays.asList(
            "com.samsung.android.messaging",
            "com.google.android.apps.messaging",
            "com.android.mms",
            "com.android.messaging",
            "com.oneplus.mms",
            "com.miui.mms" /* not a real package on most phones; harmless */));

    /**
     * Chat apps the cluster has no icon for. When the rider opts in, their
     * messages are sent as the "SMS" kind, since the cluster only knows two.
     */
    private static final Set<String> OTHER_CHAT_PACKAGES = new HashSet<>(Arrays.asList(
            "org.telegram.messenger",
            "org.thoughtcrime.securesms",
            "com.instagram.android",
            "com.facebook.orca",
            "com.google.android.apps.dynamite",
            "com.snapchat.android"));

    private static final String WHATSAPP = "com.whatsapp";
    private static final String WHATSAPP_BUSINESS = "com.whatsapp.w4b";
    private static final String WHATSAPP_VOIP_CHANNEL = "voip_notification";

    /**
     * Apps whose calls ring through a notification instead of the phone line.
     * Their call notifications are mirrored to the cluster like a phone call.
     */
    private static final Set<String> APP_CALL_PACKAGES = new HashSet<>(Arrays.asList(
            WHATSAPP, WHATSAPP_BUSINESS,
            "org.telegram.messenger",
            "org.thoughtcrime.securesms",      // Signal
            "com.google.android.apps.tachyon", // Google Meet
            "com.facebook.orca",               // Messenger
            "com.instagram.android",
            "com.skype.raider",
            "com.viber.voip",
            "com.microsoft.teams",
            "us.zoom.videomeetings",
            "com.discord"));

    private static final PhoneBridge INSTANCE = new PhoneBridge();

    private final Handler ui = new Handler(Looper.getMainLooper());

    /** User switch, mirrored from the Advanced screen. */
    volatile boolean callsEnabled = true;

    private volatile int callState = CALL_NONE;
    private volatile String callerName = "";
    private volatile String callerNumber = "";
    /** The current call is the Advanced screen's test call, not a real one. */
    private volatile boolean simulated = false;

    /** WhatsApp & co: mirror their call notifications as calls. */
    volatile boolean appCallsEnabled = true;
    /** Key and package of the app-call notification currently on the phone. */
    private String appCallKey;
    private String appCallPackage;
    /**
     * True when that notification is what drives the call state. False when the
     * phone's own call state reports the same call (apps that register with
     * Android's telecom service) and the notification only adds the name and
     * the answer / decline actions.
     */
    private boolean appCallOwned = false;
    /** That notification is the dialer's, i.e. an ordinary phone call. */
    private boolean appCallIsLine = false;
    /** The audio-mode check (see {@link #onAudioMode}) is what drives the call state. */
    private boolean audioOwned = false;
    private int lastAudioMode = 0;
    private int audioModeSeen = 0;
    /** elapsedRealtime() when a phone call last ended. */
    private long lineIdleSinceMs = -LINE_IDLE_GUARD_MS;
    /** A dialer may refresh its notification once more after the call is over. */
    private static final long LINE_IDLE_GUARD_MS = 5000L;
    private String lastDialerLogged = "";
    /** What that notification itself says: ringing, calling out, or in progress. */
    private int appCallState = CALL_NONE;
    /** SystemClock.elapsedRealtime() when it started ringing. */
    private long appCallRingSinceMs = 0L;
    private PendingIntent appAnswer;
    private PendingIntent appDecline;
    private PendingIntent appHangUp;
    private String lastAppMissedKey = "";
    private String lastMissedWho = "";
    private long lastMissedMs = 0L;

    /** Missed calls waiting on the cluster. */
    private volatile int missedCount = 0;

    /** SMS / WhatsApp alerts sent to the cluster, and who sent the last one. */
    private volatile int alertCount = 0;
    private volatile int alertGetAck = 0;
    private volatile String lastAlertFrom = "";

    /** Last cluster request we acted on, echoed back as the ack byte. */
    private volatile int missedCallGetAck = 0;
    private volatile int callAcceptAck = 0;
    private volatile int callRejectAck = 0;
    private volatile int callRejectSmsAck = 0;
    private int callProgress = 0;

    /** Kept so the cluster can re-pull the last missed call when the rider asks. */
    private volatile byte[] lastMissedCall;
    /** Same for the last alert. */
    private volatile byte[] lastAlert;


    private Context ctx;
    private NavListener listener;
    private boolean watchingCalls = false;
    private boolean warnedPhonePermission = false;

    private final PhoneStateListener telephony = new PhoneStateListener() {
        @Override
        public void onCallStateChanged(int state, String number) {
            onTelephony(state);
        }
    };

    private PhoneBridge() {
    }

    static PhoneBridge get() {
        return INSTANCE;
    }

    // ------------------------------------------------------------------ lifecycle

    synchronized void load(Context context) {
        ctx = context.getApplicationContext();
        SharedPreferences p = ctx.getSharedPreferences(RelayService.PREFS, Context.MODE_PRIVATE);
        callsEnabled = p.getBoolean(RelayService.K_CALLS, true);
        alertsEnabled = p.getBoolean(RelayService.K_ALERTS, false);
        otherChatsEnabled = p.getBoolean(RelayService.K_ALERTS_MORE, false);
        appCallsEnabled = p.getBoolean(RelayService.K_APP_CALLS, true);
        startCallWatch();
    }

    synchronized void attach(NavListener svc) {
        listener = svc;
        if (ctx == null) {
            ctx = svc.getApplicationContext();
        }
        startCallWatch();
        seedAlerts();
    }

    synchronized void detach(NavListener svc) {
        if (listener == svc) {
            listener = null;
        }
    }

    private void startCallWatch() {
        if (!callsEnabled || watchingCalls || ctx == null) {
            return;
        }
        if (ctx.checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            if (!warnedPhonePermission) {
                warnedPhonePermission = true;
                Lg.w("call watch needs phone-state permission (Advanced → Calls)");
            }
            return;
        }
        TelephonyManager tm = (TelephonyManager) ctx.getSystemService(Context.TELEPHONY_SERVICE);
        if (tm == null) {
            return;
        }
        try {
            tm.listen(telephony, PhoneStateListener.LISTEN_CALL_STATE);
            watchingCalls = true;
            warnedPhonePermission = false;
            Lg.i("call watch on");
        } catch (Exception e) {
            Lg.w("call watch unavailable: " + e);
        }
    }

    /** SMS / WhatsApp sender alerts on the cluster. Off by default. */
    volatile boolean alertsEnabled = false;
    /** Also alert for Telegram, Signal, Instagram… (shown as SMS). */
    volatile boolean otherChatsEnabled = false;

    void setAlertsEnabled(boolean on) {
        boolean was = alertsEnabled;
        alertsEnabled = on;
        if (on && !was) {
            seedAlerts(); // what is already unread is not news
        }
        if (!on && alertCount != 0) {
            alertCount = 0;
            lastAlertFrom = "";
            pushGeneral();
        }
    }

    void setCallsEnabled(boolean on) {
        callsEnabled = on;
        if (on) {
            startCallWatch();
        } else {
            stopCallWatch();
            if (callState != CALL_NONE) {
                callState = CALL_NONE;
                callerName = "";
                callerNumber = "";
                pushGeneral();
            }
        }
    }

    private void stopCallWatch() {
        if (!watchingCalls || ctx == null) {
            return;
        }
        TelephonyManager tm = (TelephonyManager) ctx.getSystemService(Context.TELEPHONY_SERVICE);
        if (tm != null) {
            try {
                tm.listen(telephony, PhoneStateListener.LISTEN_NONE);
            } catch (Exception e) {
                Lg.w("call watch off failed: " + e);
            }
        }
        watchingCalls = false;
    }

    // ---------------------------------------------------------------- telephony

    private void onTelephony(int state) {
        if (!callsEnabled) {
            return;
        }
        if (audioOwned && state != TelephonyManager.CALL_STATE_IDLE) {
            audioOwned = false; // the proper signal has arrived
        }
        if (simulated) {
            if (state == TelephonyManager.CALL_STATE_IDLE) {
                return; // the real phone is idle; the test call carries on
            }
            // A real call wins over the test one.
            simulated = false;
            ui.removeCallbacks(endSimulated);
            callState = CALL_NONE;
        }
        if (appCallOwned) {
            if (state == TelephonyManager.CALL_STATE_IDLE) {
                return; // the phone line is idle; the app call carries on
            }
            // The phone's own call state now reports a call (the same app call
            // on phones where the app registers it, or a real one cutting in):
            // let it drive from here. The notification keeps supplying the name
            // and the answer / decline actions.
            appCallOwned = false;
            ui.removeCallbacks(appCallGone);
        }
        if (state != TelephonyManager.CALL_STATE_IDLE) {
            // A call that starts within 2 s of the last one ending must not be
            // wiped by that call's pending "clear" timer.
            ui.removeCallbacks(clearCall);
        }
        switch (state) {
            case TelephonyManager.CALL_STATE_RINGING:
                if (callState != CALL_INCOMING) {
                    callerNumber = "";
                    String who = dialerIdentity();
                    // An app call announced by its notification first already
                    // has a name; the dialer has none for it.
                    if (!who.isEmpty() || appCallKey == null) {
                        callerName = who;
                    }
                    Lg.i("call INCOMING \"" + callerName + "\"");
                    setCall(CALL_INCOMING);
                }
                break;
            case TelephonyManager.CALL_STATE_OFFHOOK:
                if (callState == CALL_INCOMING) {
                    Lg.i("call answered");
                    setCall(CALL_ACTIVE);
                } else if (callState != CALL_ACTIVE) {
                    String who = dialerIdentity();
                    if (!who.isEmpty()) {
                        callerName = who;
                    }
                    Lg.i("call OUTGOING \"" + callerName + "\"");
                    setCall(CALL_OUTGOING);
                }
                break;
            case TelephonyManager.CALL_STATE_IDLE:
            default:
                if (callState == CALL_INCOMING) {
                    Lg.i("call missed \"" + callerName + "\"");
                    missedCall(callerName, callerNumber);
                }
                if (callState != CALL_NONE) {
                    endLine();
                }
                break;
        }
    }

    private final Runnable clearCall = () -> setCall(CALL_NONE);

    private void endLine() {
        audioOwned = false;
        lineIdleSinceMs = android.os.SystemClock.elapsedRealtime();
        setCall(CALL_ENDED);
        ui.removeCallbacks(clearCall);
        ui.postDelayed(clearCall, 2000L);
    }

    /**
     * Last resort for a phone call that neither the phone's call state nor the
     * dialer's notification has reported: Android puts the audio system in
     * ringtone / in-call mode for every phone call, and reading that needs no
     * permission. Internet calls use a different mode and are not touched.
     * Called on every relay tick; a mode has to hold for two ticks to count.
     */
    void onAudioMode(int mode) {
        ui.post(() -> {
            boolean steady = mode == lastAudioMode;
            lastAudioMode = mode;
            if (!steady || mode == audioModeSeen) {
                return;
            }
            boolean busy = callState != CALL_NONE && callState != CALL_ENDED;
            if (busy && !audioOwned) {
                return; // a better source has this call; look again when it ends
            }
            audioModeSeen = mode;
            if (!callsEnabled || simulated) {
                return;
            }
            boolean ringing = mode == android.media.AudioManager.MODE_RINGTONE;
            boolean inCall = mode == android.media.AudioManager.MODE_IN_CALL;
            if (ringing || inCall) {
                if (!busy) {
                    if (lineJustEnded()) {
                        return; // the audio system lags the end of a call a little
                    }
                    ui.removeCallbacks(clearCall);
                    callerName = dialerIdentity();
                    callerNumber = "";
                    audioOwned = true;
                    Lg.i("phone call noticed from the audio mode only");
                    setCall(ringing ? CALL_INCOMING : CALL_OUTGOING);
                } else if (inCall && callState == CALL_INCOMING) {
                    setCall(CALL_ACTIVE);
                }
            } else if (audioOwned) {
                if (callState == CALL_INCOMING) {
                    missedCall(callerName, callerNumber);
                }
                endLine();
            }
        });
    }

    private boolean lineJustEnded() {
        return android.os.SystemClock.elapsedRealtime() - lineIdleSinceMs < LINE_IDLE_GUARD_MS;
    }

    private void setCall(int state) {
        if (callState == state) {
            return;
        }
        callState = state;
        Lg.i("call state -> " + stateName(state));
        if (state == CALL_NONE || state == CALL_ENDED) {
            callerName = "";
            callerNumber = "";
            callProgress = 0;
        }
        if (state == CALL_NONE) {
            simulated = false;
            forgetAppCall();
        }
        pushGeneral();
        // Let the relay loop react now (hand the screen to the caller, or give
        // it back) instead of at its next 800 ms tick.
        RelayService.kick();
    }

    // ---------------------------------------------------------------- test call

    /**
     * Fake an incoming call so the rider can check how the cluster handles one
     * without anybody phoning. Nothing touches the real phone: the cluster's
     * accept/decline keys move the test call along instead, and it is never
     * counted as missed.
     */
    void simulateIncoming(String name, long ringMs) {
        ui.post(() -> {
            if (callState != CALL_NONE && !simulated) {
                Lg.w("test call skipped: a real call is up");
                return;
            }
            simulated = true;
            ui.removeCallbacks(clearCall);
            callerNumber = "";
            callerName = name;
            Lg.i("TEST call INCOMING \"" + name + "\"");
            setCall(CALL_INCOMING);
            ui.removeCallbacks(endSimulated);
            ui.postDelayed(endSimulated, ringMs);
        });
    }

    private final Runnable endSimulated = () -> {
        if (!simulated) {
            return;
        }
        Lg.i("TEST call over");
        setCall(CALL_ENDED);
        ui.removeCallbacks(clearCall);
        ui.postDelayed(clearCall, 2000L);
    };

    boolean isTestCall() {
        return simulated;
    }

    /** The name on the dialer's own notification — no call-log permission needed. */
    private String dialerIdentity() {
        NavListener svc = listener;
        if (svc == null) {
            return "";
        }
        try {
            StatusBarNotification[] active = svc.getActiveNotifications();
            if (active == null) {
                return "";
            }
            String recent = "";
            long now = System.currentTimeMillis();
            for (StatusBarNotification sbn : active) {
                if (sbn == null || sbn.getNotification() == null) {
                    continue;
                }
                Notification n = sbn.getNotification();
                if (!isDialer(sbn.getPackageName(), n)) {
                    continue;
                }
                if (isAboutPastCalls(n)) {
                    continue;
                }
                String id = extractCallerIdentity(n);
                if (id.isEmpty()) {
                    continue;
                }
                if (isPinned(n) || Notification.CATEGORY_CALL.equals(n.category)) {
                    return id;
                }
                // Not marked as a call in progress. Believe it only if it has
                // just appeared: an older one is left over from an earlier call.
                if (recent.isEmpty() && now - sbn.getPostTime() < 5000L) {
                    recent = id;
                }
            }
            return recent;
        } catch (Exception e) {
            Lg.w("dialer identity failed: " + e);
        }
        return "";
    }

    /** A call in progress pins its notification; one about a missed call can be swiped away. */
    private static boolean isPinned(Notification n) {
        return (n.flags & (Notification.FLAG_ONGOING_EVENT
                | Notification.FLAG_FOREGROUND_SERVICE)) != 0 || n.fullScreenIntent != null;
    }

    /**
     * A dialer notification about calls that are over — missed calls, voicemail.
     * Left in the shade, its title ("Missed calls") would otherwise be taken
     * for the name of whoever rings next.
     */
    private static boolean isAboutPastCalls(Notification n) {
        if (Notification.CATEGORY_MISSED_CALL.equals(n.category)
                || "voicemail".equals(n.category)) {
            return true;
        }
        if (isPinned(n)) {
            return false;
        }
        for (String key : new String[]{"android.title", "android.text"}) {
            String t = text(n, key).trim().toLowerCase();
            if (t.startsWith("missed") || t.matches("\\d+ missed.*") || t.contains("voicemail")) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------ notifications

    /** Called for every posted notification, so a late caller name can land. */
    void onNotification(StatusBarNotification sbn) {
        try {
            Notification n = sbn.getNotification();
            if (n == null) {
                return;
            }
            String pkg = sbn.getPackageName();
            if (isDialer(pkg, n)) {
                dialerNotification(sbn, n);
                return;
            }
            if (APP_CALL_PACKAGES.contains(pkg) && appCallNotification(sbn, n)) {
                return;
            }
            if (!alertsEnabled) {
                return;
            }
            messageNotification(sbn, n);
        } catch (Exception e) {
            Lg.w("phone notification failed: " + e);
        }
    }

    /** A notification that may be a message worth an alert. */
    private void messageNotification(StatusBarNotification sbn, Notification n) {
        // Group summaries ("3 messages from 2 chats") and ongoing entries
        // (a WhatsApp call in progress, a sending-in-progress SMS) are not
        // messages from anyone.
        if ((n.flags & Notification.FLAG_GROUP_SUMMARY) != 0
                || (n.flags & Notification.FLAG_ONGOING_EVENT) != 0) {
            return;
        }
        String pkg = sbn.getPackageName();
        if (WHATSAPP.equals(pkg) || WHATSAPP_BUSINESS.equals(pkg)) {
            whatsapp(sbn, n);
        } else if (SMS_PACKAGES.contains(pkg)) {
            sms(sbn, n);
        } else if (otherChatsEnabled && OTHER_CHAT_PACKAGES.contains(pkg)) {
            String title = text(n, "android.title");
            if (!title.isEmpty()) {
                alert(sbn, n, ALERT_SMS, title, text(n, "android.text"));
            }
        }
    }

    /**
     * Remember the messages already sitting in the notification shade without
     * alerting for them. Without this, the first new message after the app
     * starts (or after alerts are switched on) would drag every older unread
     * conversation onto the cluster with it, because the messaging app
     * re-posts them all.
     */
    private void seedAlerts() {
        ui.post(() -> {
            NavListener svc = listener;
            if (svc == null) {
                return;
            }
            seeding = true;
            try {
                StatusBarNotification[] active = svc.getActiveNotifications();
                if (active != null) {
                    for (StatusBarNotification sbn : active) {
                        if (sbn != null && sbn.getNotification() != null
                                && !isDialer(sbn.getPackageName(), sbn.getNotification())) {
                            messageNotification(sbn, sbn.getNotification());
                        }
                    }
                }
            } catch (Exception e) {
                Lg.w("alert seeding failed: " + e);
            } finally {
                seeding = false;
            }
        });
    }

    /** True while {@link #seedAlerts} is replaying old notifications. Main thread only. */
    private boolean seeding = false;

    /** A call that was already up when the listener (re)connected. */
    void scanActive() {
        ui.post(() -> {
            NavListener svc = listener;
            if (svc == null) {
                return;
            }
            try {
                StatusBarNotification[] active = svc.getActiveNotifications();
                if (active == null) {
                    return;
                }
                for (StatusBarNotification sbn : active) {
                    Notification n = sbn == null ? null : sbn.getNotification();
                    if (n != null && isDialer(sbn.getPackageName(), n)) {
                        dialerNotification(sbn, n);
                    }
                }
            } catch (Exception e) {
                Lg.w("call scan failed: " + e);
            }
        });
    }

    /**
     * The dialer's notification does two jobs. It names the caller for a call
     * the phone's call state has reported; and when that report never comes (the
     * Phone permission is off, or the phone's software does not deliver it) it
     * drives the call by itself, the way WhatsApp's does.
     */
    private void dialerNotification(StatusBarNotification sbn, Notification n) {
        if (!callsEnabled || isAboutPastCalls(n)) {
            return; // "Missed call" is not who is on the line
        }
        CallNote c = readCall(n, true);
        String seen = sbn.getKey() + c.live + c.state;
        if (!seen.equals(lastDialerLogged)) {
            lastDialerLogged = seen;
            Lg.i("dialer notification pkg=" + sbn.getPackageName() + " cat=" + n.category
                    + " callType=" + c.callType + " flags=0x" + Integer.toHexString(n.flags)
                    + " live=" + c.live + " state=" + stateName(c.state)
                    + " named=" + !c.who.isEmpty());
        }
        boolean busy = callState != CALL_NONE && callState != CALL_ENDED;
        if (simulated) {
            return;
        }
        boolean drive;
        if (!c.live) {
            drive = false;
        } else if (!busy) {
            drive = !lineJustEnded();
        } else if (appCallOwned) {
            // Already driving; or a phone call ringing in on top of an app call.
            drive = appCallIsLine || c.state == CALL_INCOMING;
        } else {
            drive = audioOwned;
        }
        if (drive) {
            audioOwned = false;
            adoptCall(sbn, c, true);
            return;
        }
        if (!busy || (appCallOwned && !appCallIsLine)) {
            return;
        }
        // The dialer often posts the contact name a moment after the call starts;
        // upgrade the cluster's caller line once we have something better.
        if (!c.who.isEmpty() && !c.who.equals(callerName)) {
            callerName = c.who;
            pushGeneral();
        }
        // The phone's call state cannot tell dialling from talking. A running
        // call timer can, and it lets navigation have the screen back.
        if (callState == CALL_OUTGOING && c.timer) {
            setCall(CALL_ACTIVE);
        }
    }

    // --------------------------------------------------------------- app calls

    /**
     * A notification from WhatsApp, Telegram, Signal… Returns true when it was a
     * call (or missed-call) notification and has been dealt with here, so it is
     * not also treated as a message.
     */
    private boolean appCallNotification(StatusBarNotification sbn, Notification n) {
        String title = text(n, "android.title");
        String body = text(n, "android.text");
        // The call's own notification, posted again with different content.
        boolean current = appCallKey != null && appCallKey.equals(sbn.getKey());
        if (Notification.CATEGORY_MISSED_CALL.equals(n.category)
                || isMissedCallBoilerplate(body) || isMissedCallBoilerplate(title)) {
            if (current) {
                appCallReplaced();
            }
            appMissedCall(sbn, n, title);
            return true;
        }
        CallNote c = readCall(n, false);
        if (!isWhatsAppCall(n) && c.callType == 0) {
            if (current) {
                appCallReplaced();
            }
            return false; // an ordinary message
        }
        if (!callsEnabled || !appCallsEnabled || simulated) {
            return true;
        }
        if (!c.live) {
            if (current) {
                appCallReplaced();
            }
            return true;
        }
        adoptCall(sbn, c, false);
        return true;
    }

    /** What a call notification, from the dialer or an app, says about its call. */
    private static final class CallNote {
        int callType;
        /** About a call happening now, not "call back" or a missed one. */
        boolean live;
        int state;
        String who = "";
        /** Shows a running call timer: the other side has picked up. */
        boolean timer;
        PendingIntent answer;
        PendingIntent decline;
        PendingIntent hangUp;
    }

    /** {@code line}: posted by the dialer, so about the phone line rather than an app. */
    private static CallNote readCall(Notification n, boolean line) {
        CallNote c = new CallNote();
        Bundle ex = n.extras;
        c.callType = ex == null ? 0 : ex.getInt("android.callType", 0);

        // Android 12+ call-style notifications carry their actions as extras;
        // older ones only as buttons, matched by their (English) labels.
        c.answer = pending(ex, "android.answerIntent");
        c.decline = pending(ex, "android.declineIntent");
        c.hangUp = pending(ex, "android.hangUpIntent");
        if (n.actions != null) {
            for (Notification.Action a : n.actions) {
                if (a == null || a.title == null || a.actionIntent == null) {
                    continue;
                }
                String t = a.title.toString().toLowerCase();
                if (c.answer == null && (t.contains("answer") || t.contains("accept"))) {
                    c.answer = a.actionIntent;
                } else if (c.decline == null && (t.contains("decline")
                        || t.contains("reject"))) {
                    c.decline = a.actionIntent;
                } else if (c.hangUp == null && (t.contains("hang up") || t.contains("end call")
                        || t.equals("end"))) {
                    c.hangUp = a.actionIntent;
                }
            }
        }

        // A call in progress pins its notification (ongoing, or a foreground
        // service), rings full screen, offers to answer, or is call-style.
        // Anything else in the "call" category is about a call, not one: "call
        // back", a meeting reminder, a missed call worded in a language the
        // checks do not know. Showing that as a live call would leave it on the
        // cluster until the rider swiped it away on the phone.
        c.timer = ex != null && ex.getBoolean("android.showChronometer", false);
        c.live = c.callType != 0 || c.answer != null || isPinned(n);
        if (line && c.callType == 0 && c.answer == null) {
            // The phone app also pins things that are not calls ("call forwarding
            // is on"), so from it a pinned notification needs a second sign.
            c.live = c.live && (c.hangUp != null || c.timer || n.fullScreenIntent != null
                    || Notification.CATEGORY_CALL.equals(n.category));
        }

        // 1 = incoming, 2 = ongoing, 3 = screening (android.app.Notification.CallStyle)
        String lower = (text(n, "android.text") + " "
                + text(n, "android.subText")).toLowerCase();
        boolean ringing = c.answer != null;
        if (line) {
            // No recognisable Answer button (another language, a custom layout).
            lower = text(n, "android.title").toLowerCase() + " " + lower;
            ringing |= !c.timer && (n.fullScreenIntent != null || lower.contains("incoming"));
        }
        if (c.callType == 1 || c.callType == 3 || (c.callType == 0 && ringing)) {
            c.state = CALL_INCOMING;
        } else if (!c.timer && (lower.contains("calling") || lower.contains("ringing")
                || lower.contains("dialing") || lower.contains("dialling"))) {
            c.state = CALL_OUTGOING;
        } else {
            c.state = CALL_ACTIVE;
        }

        if (android.os.Build.VERSION.SDK_INT >= 28 && ex != null) {
            try {
                android.app.Person p = ex.getParcelable("android.callPerson");
                if (p != null && p.getName() != null) {
                    c.who = p.getName().toString().trim();
                }
            } catch (Exception ignored) {
                // not a Person on this phone
            }
        }
        if (c.who.isEmpty()) {
            c.who = extractCallerIdentity(n);
        }
        return c;
    }

    /** Follow this notification's call: it drives the state unless something better does. */
    private void adoptCall(StatusBarNotification sbn, CallNote c, boolean line) {
        int state = c.state;
        String who = c.who;
        boolean current = appCallKey != null && appCallKey.equals(sbn.getKey());
        boolean lineBusy = callState != CALL_NONE && callState != CALL_ENDED;
        ui.removeCallbacks(appCallGone);
        if (state == CALL_INCOMING && (!current || appCallState != CALL_INCOMING)) {
            appCallRingSinceMs = android.os.SystemClock.elapsedRealtime();
        }
        appCallKey = sbn.getKey();
        appCallPackage = sbn.getPackageName();
        appCallIsLine = line;
        appCallState = state;
        appAnswer = c.answer;
        appDecline = c.decline;
        appHangUp = c.hangUp;
        ui.removeCallbacks(appCallCheck);
        ui.postDelayed(appCallCheck, APP_CALL_CHECK_MS);

        if (!line && lineBusy && !appCallOwned) {
            // The phone's own call state already reports a call. If it is this
            // one it has no name yet; lend it ours and leave the state alone.
            if (callerName.isEmpty() && !who.isEmpty()) {
                callerName = who;
                pushGeneral();
            }
            return;
        }

        appCallOwned = true;
        ui.removeCallbacks(clearCall);
        boolean renamed = !who.isEmpty() && !who.equals(callerName);
        if (renamed) {
            callerName = who;
            callerNumber = "";
        }
        if (callState != state) {
            Lg.i((line ? "phone call " : "app call ") + stateName(state) + " \"" + callerName
                    + "\" via " + sbn.getPackageName());
            setCall(state);
        } else if (renamed) {
            pushGeneral();
        }
    }

    /** WhatsApp's own "Missed voice call" notification is the reliable signal. */
    private void appMissedCall(StatusBarNotification sbn, Notification n, String title) {
        if (!callsEnabled || !appCallsEnabled
                || (n.flags & Notification.FLAG_GROUP_SUMMARY) != 0) {
            return;
        }
        String who = isMissedCallBoilerplate(title) ? text(n, "android.text") : title;
        who = Pack.clean(who);
        if (who.isEmpty() || isMissedCallBoilerplate(who)) {
            return;
        }
        String key = sbn.getPackageName() + "|" + who + "|" + n.when;
        if (key.equals(lastAppMissedKey)) {
            return; // the same notification re-posted
        }
        lastAppMissedKey = key;
        Lg.i("app call missed \"" + who + "\"");
        missedCall(who, "");
    }

    /** Every removed notification passes through here. */
    void onNotificationRemoved(StatusBarNotification sbn) {
        if (sbn == null) {
            return;
        }
        if (alertSeen.remove(sbn.getKey()) != null && alertSeen.isEmpty() && alertCount != 0) {
            // Every message we alerted for has been read or dismissed on the phone.
            Lg.i("messages read on the phone -> alert badge cleared");
            alertCount = 0;
            pushGeneral();
        }
        if (appCallKey == null || !appCallKey.equals(sbn.getKey())) {
            return;
        }
        // Apps often swap the ringing notification for an "ongoing call" one.
        // Give the replacement a moment to arrive before calling it over.
        ui.removeCallbacks(appCallGone);
        ui.postDelayed(appCallGone, 1500L);
    }

    /** The call's notification now shows something that is not a call: it is over. */
    private void appCallReplaced() {
        ui.removeCallbacks(appCallGone);
        ui.post(appCallGone);
    }

    /*
     * An app call lives and dies by its notification. If the removal never
     * reaches us (the listener was rebound mid-call, say) the cluster would go
     * on showing the call, and holding navigation back for it, indefinitely.
     * So while one is up, check now and then that its notification is still
     * there, and do not believe a ring that has gone on for two minutes.
     */
    private static final long APP_CALL_CHECK_MS = 10_000L;
    private static final long APP_CALL_MAX_RING_MS = 120_000L;
    private final Runnable appCallCheck = new Runnable() {
        @Override
        public void run() {
            if (appCallKey == null) {
                return;
            }
            boolean present = false;
            NavListener svc = listener;
            if (svc != null) {
                try {
                    StatusBarNotification[] active = svc.getActiveNotifications();
                    if (active != null) {
                        for (StatusBarNotification s : active) {
                            if (s != null && appCallKey.equals(s.getKey())) {
                                present = true;
                                break;
                            }
                        }
                    }
                } catch (Exception e) {
                    present = true; // cannot tell; do not end a call on a guess
                }
            }
            boolean rangTooLong = appCallOwned && callState == CALL_INCOMING
                    && android.os.SystemClock.elapsedRealtime() - appCallRingSinceMs
                    > APP_CALL_MAX_RING_MS;
            if (!present || rangTooLong) {
                Lg.i(present ? "app call rang for over two minutes — treating it as over"
                        : "app call notification is gone");
                ui.removeCallbacks(appCallGone);
                appCallGone.run();
                return;
            }
            ui.postDelayed(this, APP_CALL_CHECK_MS);
        }
    };

    private final Runnable appCallGone = () -> {
        if (appCallKey == null) {
            return;
        }
        boolean owned = appCallOwned;
        boolean line = appCallIsLine;
        forgetAppCall();
        if (owned && callState != CALL_NONE && callState != CALL_ENDED) {
            if (line) {
                if (callState == CALL_INCOMING) {
                    missedCall(callerName, callerNumber);
                }
                endLine();
                return;
            }
            Lg.i("app call over");
            setCall(CALL_ENDED);
            ui.removeCallbacks(clearCall);
            ui.postDelayed(clearCall, 2000L);
        }
    };

    private void forgetAppCall() {
        ui.removeCallbacks(appCallGone);
        ui.removeCallbacks(appCallCheck);
        appCallKey = null;
        appCallPackage = null;
        appCallOwned = false;
        appCallIsLine = false;
        appCallState = CALL_NONE;
        appAnswer = null;
        appDecline = null;
        appHangUp = null;
    }

    private static PendingIntent pending(Bundle ex, String key) {
        if (ex == null) {
            return null;
        }
        try {
            Object o = ex.getParcelable(key);
            return o instanceof PendingIntent ? (PendingIntent) o : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** Press one of the call notification's own buttons on the rider's behalf. */
    private void fire(PendingIntent pi, String what) {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 34 && ctx != null) {
                android.app.ActivityOptions o = android.app.ActivityOptions.makeBasic();
                o.setPendingIntentBackgroundActivityStartMode(
                        android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED);
                pi.send(ctx, 0, null, null, null, null, o.toBundle());
            } else {
                pi.send();
            }
            Lg.i("cluster: app call " + what);
        } catch (Exception e) {
            Lg.w("cluster: app call action failed: " + e);
        }
    }

    void setAppCallsEnabled(boolean on) {
        appCallsEnabled = on;
        if (!on && appCallOwned && !appCallIsLine) {
            ui.post(appCallGone);
        }
    }

    // ------------------------------------------------------------------ alerts

    private void sms(StatusBarNotification sbn, Notification n) {
        String title = text(n, "android.title");
        String body = text(n, "android.text");
        if (title.isEmpty() || isGenericSmsTitle(title)) {
            return;
        }
        alert(sbn, n, ALERT_SMS, normalizeAlertIdentity(title), body);
    }

    private void whatsapp(StatusBarNotification sbn, Notification n) {
        if (isWhatsAppCall(n)) {
            return; // a WhatsApp voice call is not a message
        }
        String title = text(n, "android.title");
        String body = text(n, "android.text");
        if (title.isEmpty() || "WhatsApp".equals(title) || "WhatsApp Business".equals(title)) {
            return;
        }
        if (isMissedCallBoilerplate(title) || isMissedCallBoilerplate(body)
                || isMissedCallBoilerplate(text(n, "android.bigText"))
                || isMissedCallBoilerplate(text(n, "android.subText"))) {
            return;
        }
        // Group chats arrive as "Group: Sender"; the group is what the rider
        // recognises at a glance, and the cluster has 32 bytes.
        alert(sbn, n, ALERT_WHATSAPP, normalizeAlertIdentity(title), body);
    }

    /**
     * What each conversation's notification last said, by notification key.
     * Messaging apps re-post every open conversation whenever any one of them
     * changes, so "is this the last thing I alerted for" is not enough: only a
     * conversation whose own content changed has a new message.
     */
    private final java.util.LinkedHashMap<String, String> alertSeen =
            new java.util.LinkedHashMap<String, String>() {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, String> e) {
                    return size() > 60;
                }
            };

    private void alert(StatusBarNotification sbn, Notification n, int type, String sender,
                       String body) {
        String who = Pack.clean(sender);
        if (who.isEmpty()) {
            return;
        }
        // The number of messages in the conversation tells two identical texts
        // ("ok", "ok") apart from one notification posted twice.
        int messages = 0;
        try {
            android.os.Parcelable[] list = n.extras == null
                    ? null : n.extras.getParcelableArray("android.messages");
            messages = list == null ? 0 : list.length;
        } catch (Exception ignored) {
            // not a messaging-style notification
        }
        String signature = type + "|" + who + "|" + body + "|" + messages;
        if (signature.equals(alertSeen.get(sbn.getKey()))) {
            return;
        }
        alertSeen.put(sbn.getKey(), signature);
        if (seeding) {
            return; // already on the phone before we were listening
        }
        byte[] packet = Alerts.alert(type, who, Pack.nowSeconds());
        lastAlert = packet;
        lastAlertFrom = who;
        alertCount = (alertCount + 1) & 0xFF;
        Lg.i("alert " + (type == ALERT_SMS ? "SMS" : "WhatsApp") + " from \"" + who
                + "\" count=" + alertCount);
        ClusterLink.get().sendAlert(packet);
        pushGeneral();
    }

    /** The rider opened the alert list on the cluster: re-send the latest one. */
    void onAlertRequested(int request) {
        alertGetAck = request;
        if (lastAlert != null) {
            Lg.i("cluster: re-sending last alert");
            ClusterLink.get().sendAlert(lastAlert);
        }
        pushGeneral();
    }

    /** Advanced screen: push a made-up alert so the rider can see what it looks like. */
    void testAlert(int type) {
        byte[] packet = Alerts.alert(type, "Test Sender", Pack.nowSeconds());
        lastAlert = packet;
        lastAlertFrom = "Test Sender";
        alertCount = (alertCount + 1) & 0xFF;
        Lg.i("TEST alert type=" + type + " count=" + alertCount);
        ClusterLink.get().sendAlert(packet);
        pushGeneral();
    }

    /** Clear the alert badge (from the app). */
    void clearAlerts() {
        ui.post(() -> {
            alertCount = 0;
            lastAlertFrom = "";
            pushGeneral();
        });
    }

    /** Clear the missed-call badge (from the app). */
    void clearMissed() {
        missedCount = 0;
        pushGeneral();
    }

    private static boolean isGenericSmsTitle(String title) {
        if (title == null) {
            return true;
        }
        String t = title.trim();
        return t.equalsIgnoreCase("Message") || t.equalsIgnoreCase("Messages")
                || t.equalsIgnoreCase("SMS") || t.equalsIgnoreCase("SMS Message")
                || t.equalsIgnoreCase("SMS: Message") || t.equalsIgnoreCase("New message")
                || t.equalsIgnoreCase("Text message")
                || t.toLowerCase().matches("\\d+ (new )?messages?");
    }

    /** A sender that is really a phone number becomes its last ten digits. */
    private static String normalizeAlertIdentity(String raw) {
        if (raw == null) {
            return "";
        }
        String s = raw.trim();
        if (s.isEmpty()) {
            return "";
        }
        String digits = s.replaceAll("[^0-9]", "");
        if (digits.length() < 10 || digits.length() < s.replaceAll("[\\s+\\-()]", "").length() - 1) {
            return s;
        }
        return digits.length() > 10 ? digits.substring(digits.length() - 10) : digits;
    }

    private static boolean isWhatsAppCall(Notification n) {
        if (n == null) {
            return false;
        }
        if (Notification.CATEGORY_CALL.equals(n.category)
                || Notification.CATEGORY_MISSED_CALL.equals(n.category)) {
            return true;
        }
        String channel = android.os.Build.VERSION.SDK_INT >= 26 ? n.getChannelId() : null;
        return channel != null && channel.startsWith(WHATSAPP_VOIP_CHANNEL);
    }

    /**
     * "Missed call", "Missed video call · tap to call back" and friends — WhatsApp
     * posts these as ordinary notifications and they are not worth an alert.
     */
    private static boolean isMissedCallBoilerplate(String raw) {
        if (raw == null || raw.isEmpty()) {
            return false;
        }
        String s = raw.trim().toLowerCase().replaceAll("^[^\\p{L}\\p{N}]+", "").trim();
        if (s.isEmpty()) {
            return false;
        }
        return s.startsWith("missed voice call") || s.startsWith("missed video call")
                || s.startsWith("missed group") || s.equals("missed call")
                || s.matches("\\d+\\s+missed\\s+(group\\s+)?(voice|video)?\\s*calls?.*");
    }

    private void missedCall(String name, String number) {
        String who = Pack.clean(name);
        if (who.isEmpty()) {
            who = "Unknown";
        }
        String num = Pack.clean(number);
        // One missed call can be reported twice: by the phone's call state and
        // again by the app's own "missed call" notification.
        long nowMs = System.currentTimeMillis();
        if (who.equals(lastMissedWho) && nowMs - lastMissedMs < 15_000L) {
            return;
        }
        lastMissedWho = who;
        lastMissedMs = nowMs;
        if (num.isEmpty() && looksLikeNumber(who)) {
            num = who;
        }
        byte[] packet = Alerts.missedCall(who, num, Pack.nowSeconds());
        lastMissedCall = packet;
        missedCount = (missedCount + 1) & 0xFF;
        Lg.i("missed call \"" + who + "\" count=" + missedCount);
        ClusterLink.get().sendMissedCall(packet);
        pushGeneral();
    }

    // ---------------------------------------------------------- cluster actions

    /**
     * The rider pressed "answer" on the cluster. Needs ANSWER_PHONE_CALLS, which
     * the Advanced screen asks for when calls are switched on.
     */
    void acceptCall() {
        // Key presses arrive on a Bluetooth thread; all call state lives on the
        // main thread.
        ui.post(this::acceptCallNow);
    }

    private void acceptCallNow() {
        // The app's own Answer button, but only for the call the cluster is
        // showing: with a phone call ringing over an app call in progress (or
        // the other way round) the key belongs to the phone call.
        if (!simulated && appCallKey != null && appAnswer != null && useNotificationKeys()
                && callState == CALL_INCOMING && appCallState == CALL_INCOMING) {
            fire(appAnswer, "answered");
            return;
        }
        if (simulated) {
            if (callState != CALL_INCOMING) {
                return;
            }
            Lg.i("TEST call answered from the cluster");
            setCall(CALL_ACTIVE);
            ui.removeCallbacks(endSimulated);
            ui.postDelayed(endSimulated, 8000L);
            return;
        }
        if (ctx == null) {
            return;
        }
        try {
            TelephonyManager tm = (TelephonyManager) ctx.getSystemService(Context.TELEPHONY_SERVICE);
            android.telecom.TelecomManager tc =
                    (android.telecom.TelecomManager) ctx.getSystemService(Context.TELECOM_SERVICE);
            if (android.os.Build.VERSION.SDK_INT >= 26 && tc != null) {
                tc.acceptRingingCall();
                Lg.i("cluster: call accepted");
                return;
            }
            if (tm != null) {
                Lg.w("cluster: accept unsupported on API " + android.os.Build.VERSION.SDK_INT);
            }
        } catch (Exception e) {
            Lg.w("cluster accept failed: " + e);
        }
    }

    /**
     * An app's call can only be answered through its notification. A phone call
     * is better answered through Android; the dialer's own buttons are for when
     * the permission for that is missing.
     */
    private boolean useNotificationKeys() {
        return !appCallIsLine || ctx == null
                || ctx.checkSelfPermission("android.permission.ANSWER_PHONE_CALLS")
                != android.content.pm.PackageManager.PERMISSION_GRANTED;
    }

    /** The rider pressed "decline" (or "decline with message") on the cluster. */
    void endCall() {
        ui.post(this::endCallNow);
    }

    private void endCallNow() {
        if (appCallKey != null && !simulated && useNotificationKeys()) {
            // Same rule as answering: the notification's buttons are used only
            // when it describes the call on the cluster. Ringing on both sides
            // means decline it; in progress on both means hang it up. A
            // mismatch is two different calls, and the key goes to the phone's.
            boolean shownRinging = callState == CALL_INCOMING;
            boolean appRinging = appCallState == CALL_INCOMING;
            PendingIntent pi = null;
            if (shownRinging && appRinging) {
                pi = appDecline != null ? appDecline : appHangUp;
            } else if (!shownRinging && !appRinging) {
                pi = appHangUp != null ? appHangUp : appDecline;
            }
            if (pi != null) {
                fire(pi, shownRinging ? "declined" : "ended");
                return;
            }
        }
        if (simulated) {
            Lg.i("TEST call declined from the cluster");
            ui.removeCallbacks(endSimulated);
            endSimulated.run();
            return;
        }
        if (ctx == null) {
            return;
        }
        try {
            android.telecom.TelecomManager tc =
                    (android.telecom.TelecomManager) ctx.getSystemService(Context.TELECOM_SERVICE);
            if (android.os.Build.VERSION.SDK_INT >= 28 && tc != null
                    && android.content.pm.PackageManager.PERMISSION_GRANTED
                    == ctx.checkSelfPermission("android.permission.ANSWER_PHONE_CALLS")) {
                boolean done = tc.endCall();
                Lg.i(done ? "cluster: call ended" : "cluster: no phone call to end");
            } else {
                Lg.w("cluster: endCall needs ANSWER_PHONE_CALLS");
            }
        } catch (Exception e) {
            Lg.w("cluster end call failed: " + e);
        }
    }

    /**
     * First key sample of a new link. The counters the cluster already holds
     * are requests from before this link existed; echoing them tells it there
     * is nothing outstanding, where a stale echo (say 0 against a counter of 2
     * after the app restarted mid-ride) could look like a press still pending.
     */
    void seedAcks(int accept, int reject, int rejectSms, int missedGet, int alertGet) {
        callAcceptAck = accept;
        callRejectAck = reject;
        callRejectSmsAck = rejectSms;
        missedCallGetAck = missedGet;
        alertGetAck = alertGet;
    }

    void onMissedCallRequested(int request) {
        missedCallGetAck = request;
        if (lastMissedCall != null) {
            Lg.i("cluster: re-sending last missed call");
            ClusterLink.get().sendMissedCall(lastMissedCall);
        }
        pushGeneral(); // the echo of the request goes out now, not in up to 5 s
    }

    void onAcceptRequested(int request) {
        callAcceptAck = request;
        acceptCall();
    }

    void onRejectRequested(int request) {
        callRejectAck = request;
        endCall();
    }

    void onRejectWithSmsRequested(int request) {
        callRejectSmsAck = request;
        // Sending the canned text needs SEND_SMS; we just end the call, which is
        // what the rider asked for either way.
        endCall();
    }

    // ------------------------------------------------------------------ getters

    int callState() {
        return callState;
    }

    String callerName() {
        return callerName;
    }

    /**
     * What to print as the caller. Never blank while a call is up: with no name
     * the packet's "has caller" flag stays off and the cluster has nothing to show.
     */
    String callerLabel() {
        String who = Pack.clean(callerName);
        if (!who.isEmpty()) {
            return who;
        }
        switch (callState) {
            case CALL_INCOMING:
                return "Incoming call";
            case CALL_OUTGOING:
                return "Calling";
            case CALL_ACTIVE:
                return "Phone call";
            default:
                return "";
        }
    }

    int missedCount() {
        return missedCount;
    }

    int missedCallGetAck() {
        return missedCallGetAck;
    }

    int alertCount() {
        return alertCount;
    }

    int alertGetAck() {
        return alertGetAck;
    }

    /** Sender of the most recent alert sent to the cluster, "" if none yet. */
    String lastAlertFrom() {
        return lastAlertFrom;
    }

    int callAcceptAck() {
        return callAcceptAck;
    }

    int callRejectAck() {
        return callRejectAck;
    }

    int callRejectSmsAck() {
        return callRejectSmsAck;
    }

    /** Counts general packets while a call is up; the cluster uses it to refresh. */
    int nextCallProgress() {
        if (callState == CALL_NONE || callState == CALL_ENDED) {
            callProgress = 0;
        } else {
            callProgress = (callProgress + 1) & 0xFFFF;
        }
        return callProgress;
    }

    private static void pushGeneral() {
        RelayService.pushGeneralNow();
    }

    // -------------------------------------------------------------- text helpers

    private static String text(Notification n, String key) {
        if (n == null || n.extras == null) {
            return "";
        }
        CharSequence cs = n.extras.getCharSequence(key);
        return cs == null ? "" : cs.toString().trim();
    }

    /**
     * Is this notification from whatever handles phone calls on this phone?
     * Brands ship their own dialer under their own package name (vivo / iQOO,
     * Xiaomi, Oppo…), so besides the known names this accepts the phone's chosen
     * dialer app, and any built-in app posting a call notification.
     */
    private boolean isDialer(String pkg, Notification n) {
        if (isDialerPackage(pkg)) {
            return true;
        }
        if (pkg == null || APP_CALL_PACKAGES.contains(pkg)) {
            return false;
        }
        boolean call = Notification.CATEGORY_CALL.equals(n.category)
                || Notification.CATEGORY_MISSED_CALL.equals(n.category)
                || (n.extras != null && n.extras.getInt("android.callType", 0) != 0);
        if (pkg.equals(defaultDialer())) {
            // On some phones contacts, messages and calls are one app.
            return call || isPinned(n);
        }
        return call && isSystemApp(n);
    }

    private String defaultDialer() {
        try {
            android.telecom.TelecomManager tc = ctx == null ? null
                    : (android.telecom.TelecomManager) ctx.getSystemService(Context.TELECOM_SERVICE);
            return tc == null ? null : tc.getDefaultDialerPackage();
        } catch (Exception e) {
            return null;
        }
    }

    /** The posting app's details travel inside its notification. */
    private static boolean isSystemApp(Notification n) {
        try {
            android.content.pm.ApplicationInfo ai = n.extras == null ? null
                    : n.extras.getParcelable("android.appInfo");
            return ai != null && (ai.flags & android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isDialerPackage(String pkg) {
        if (pkg == null) {
            return false;
        }
        if (DIALER_PACKAGES.contains(pkg)) {
            return true;
        }
        String lower = pkg.toLowerCase();
        return lower.contains("dialer") || lower.contains("incallui") || lower.contains("telecom");
    }

    private static boolean looksLikeNumber(String s) {
        if (s == null || s.isEmpty()) {
            return false;
        }
        String digits = s.replaceAll("[^0-9]", "");
        return digits.length() >= 7 && digits.length() >= s.length() - 2;
    }

    /** Port of MyNotificationService.extractCallerIdentity. */
    private static String extractCallerIdentity(Notification n) {
        if (n == null || n.extras == null) {
            return "";
        }
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            try {
                ArrayList<android.app.Person> people =
                        n.extras.getParcelableArrayList("android.people.list");
                if (people != null) {
                    for (android.app.Person p : people) {
                        if (p != null && p.getName() != null) {
                            String name = p.getName().toString().trim();
                            if (CallerName.isName(name)) {
                                return name;
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
                // some dialers put non-Person data in that key
            }
        }
        String[] keys = {"android.title", "android.text", "android.bigText",
                "android.subText", "android.infoText"};
        for (String key : keys) {
            String v = text(n, key);
            if (CallerName.isName(v)) {
                return v;
            }
        }
        return "";
    }

    /** Diagnostics for the Advanced screen. */
    String summary() {
        StringBuilder sb = new StringBuilder();
        sb.append("state=").append(callState);
        if (!callerName.isEmpty()) {
            sb.append(" name=\"").append(callerName).append('"');
        }
        sb.append(" missed=").append(missedCount);
        return sb.toString();
    }

    private static String stateName(int state) {
        switch (state) {
            case CALL_INCOMING:
                return "incoming";
            case CALL_OUTGOING:
                return "outgoing";
            case CALL_ACTIVE:
                return "active";
            case CALL_ENDED:
                return "ended";
            default:
                return "none";
        }
    }
}
