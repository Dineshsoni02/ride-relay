package com.bajajnav.relay;

import android.content.Context;
import android.media.AudioManager;
import android.view.KeyEvent;

import java.util.Arrays;

/**
 * Decodes the control characteristic: what the rider pressed on the cluster.
 *
 * This cluster advertises READ only (props 0x02, no CCCD), so there is no notify
 * to subscribe to — {@link ClusterLink} polls the value every 700 ms exactly like
 * the official app, and we act on bytes that changed since the last sample.
 *
 * Byte map, from com.bajajconnect.ble.Controls.processData:
 * <pre>
 *   0  bits1-4 volume, bits6-7 dial source
 *   1  call accept        2  call reject        3  call reject with SMS
 *   4  bits1-6 playlist page, bits7-8 new playlist request
 *   5  take me home       6  resume            7  pause
 *   8  next track         9  previous track   10  stop
 *  11  missed call get   12  alert get         13  launch media player
 *  14  playlist song req 15  playlist song    16  dial index   17  dial txn
 * </pre>
 *
 * The first sample only seeds the "previous" values: the cluster keeps sticky
 * values in there and we must not treat them as presses.
 */
final class Controls {
    private static byte[] last;
    private static int volumeNibble = -1;
    private static int callAccept;
    private static int callReject;
    private static int callRejectSms;
    private static int missedGet;
    private static int resume;
    private static int pause;
    private static int next;
    private static int prev;
    private static int stop;
    private static int home;
    private static int alertGet;
    private static int launch;
    private static boolean bootstrapped;
    private static long lastUnmappedLogMs;

    /*
     * Echoes for the general packet's ack block (v2 bytes 7-12). The cluster
     * compares these with its own counters to know a key press was handled.
     */
    static volatile int ackResume;
    static volatile int ackPause;
    static volatile int ackNext;
    static volatile int ackPrev;
    static volatile int ackStop;
    static volatile int ackLaunch;

    /** The control characteristic as last read, for the cluster report. */
    static synchronized String lastHex() {
        return last == null ? "nothing yet" : TbtFrame.hex(last);
    }

    /** Forget the previous sample: a new link starts from a fresh bootstrap. */
    static synchronized void reset() {
        last = null;
        bootstrapped = false;
    }

    private Controls() {
    }

    static synchronized void process(byte[] b) {
        if (b == null || b.length < 18) {
            return;
        }
        if (last != null && Arrays.equals(last, b)) {
            return;
        }
        last = Arrays.copyOf(b, b.length);

        int vol = (b[0] >> 1) & 0x0F;
        int accept = b[1] & 0xFF;
        int reject = b[2] & 0xFF;
        int rejectSms = b[3] & 0xFF;
        int resumeKey = b[6] & 0xFF;
        int pauseKey = b[7] & 0xFF;
        int nextKey = b[8] & 0xFF;
        int prevKey = b[9] & 0xFF;
        int stopKey = b[10] & 0xFF;
        int missed = b[11] & 0xFF;
        int homeKey = b[5] & 0xFF;
        int alert = b[12] & 0xFF;
        int launchKey = b[13] & 0xFF;

        if (!bootstrapped) {
            bootstrapped = true;
            volumeNibble = vol;
            callAccept = accept;
            callReject = reject;
            callRejectSms = rejectSms;
            resume = resumeKey;
            pause = pauseKey;
            next = nextKey;
            prev = prevKey;
            stop = stopKey;
            missedGet = missed;
            home = homeKey;
            alertGet = alert;
            launch = launchKey;
            // Whatever the cluster already holds is old news, so echo it back
            // as handled rather than leaving a request looking unanswered.
            ackResume = resumeKey;
            ackPause = pauseKey;
            ackNext = nextKey;
            ackPrev = prevKey;
            ackStop = stopKey;
            ackLaunch = launchKey;
            TbtFrame.takeMeHomeAck = homeKey;
            PhoneBridge.get().seedAcks(accept, reject, rejectSms, missed, alert);
            Lg.i("control bootstrap vol=" + vol + " val=" + TbtFrame.hex(b));
            // The status packet sent when the link came up still carried the
            // previous link's echoes; send the corrected ones now.
            RelayService.pushGeneralNow();
            return;
        }
        boolean known = vol != volumeNibble || accept != callAccept || reject != callReject
                || rejectSms != callRejectSms || missed != missedGet || alert != alertGet
                || homeKey != home || resumeKey != resume || pauseKey != pause
                || nextKey != next || prevKey != prev || stopKey != stop
                || launchKey != launch;
        if (!known) {
            // A byte nobody has mapped yet moved (playlist, dial keys, or
            // something model-specific). Worth seeing when working out a new
            // cluster, but never more than once every two seconds.
            long now = System.currentTimeMillis();
            if (now - lastUnmappedLogMs > 2000L) {
                lastUnmappedLogMs = now;
                Lg.i("control: unmapped change val=" + TbtFrame.hex(b));
            }
            return;
        }
        Lg.i("control key val=" + TbtFrame.hex(b));

        if (vol != volumeNibble) {
            volumeNibble = vol;
            setVolume(vol);
        }
        if (accept != callAccept) {
            callAccept = accept;
            PhoneBridge.get().onAcceptRequested(accept);
        }
        if (reject != callReject) {
            callReject = reject;
            PhoneBridge.get().onRejectRequested(reject);
        }
        if (rejectSms != callRejectSms) {
            callRejectSms = rejectSms;
            PhoneBridge.get().onRejectWithSmsRequested(rejectSms);
        }
        if (missed != missedGet) {
            missedGet = missed;
            PhoneBridge.get().onMissedCallRequested(missed);
        }
        if (alert != alertGet) {
            alertGet = alert;
            PhoneBridge.get().onAlertRequested(alert);
        }
        if (homeKey != home) {
            home = homeKey;
            TbtFrame.takeMeHomeAck = homeKey;
            Lg.i("cluster: take me home");
            Context c = RelayService.context();
            if (c != null) {
                HomeNav.start(c, true);
            }
            if (!NavState.active) {
                // The echo of this key travels in the arrow frame, and with no
                // route running none is being sent. One "no navigation" frame
                // carries it without changing what the cluster shows.
                ClusterLink.get().sendTbt(TbtFrame.stop());
            }
        }
        boolean mediaAck = false;
        if (resumeKey != resume) {
            resume = resumeKey;
            ackResume = resumeKey;
            media(KeyEvent.KEYCODE_MEDIA_PLAY);
            mediaAck = true;
        }
        if (pauseKey != pause) {
            pause = pauseKey;
            ackPause = pauseKey;
            media(KeyEvent.KEYCODE_MEDIA_PAUSE);
            mediaAck = true;
        }
        if (nextKey != next) {
            next = nextKey;
            ackNext = nextKey;
            media(KeyEvent.KEYCODE_MEDIA_NEXT);
            mediaAck = true;
        }
        if (prevKey != prev) {
            prev = prevKey;
            ackPrev = prevKey;
            media(KeyEvent.KEYCODE_MEDIA_PREVIOUS);
            mediaAck = true;
        }
        if (stopKey != stop) {
            stop = stopKey;
            ackStop = stopKey;
            media(KeyEvent.KEYCODE_MEDIA_STOP);
            mediaAck = true;
        }
        if (launchKey != launch) {
            launch = launchKey;
            ackLaunch = launchKey;
            // A background app may not open the music player's screen, so the
            // nearest thing to "launch media player" is to start playback.
            Lg.i("cluster: launch media player -> play");
            media(KeyEvent.KEYCODE_MEDIA_PLAY);
            mediaAck = true;
        }
        if (mediaAck) {
            RelayService.pushGeneralNow();
        }
    }

    private static void setVolume(int nibble) {
        Context c = RelayService.context();
        if (c == null) {
            return;
        }
        try {
            AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) {
                return;
            }
            int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            int index = Math.round(nibble * max / 15f);
            am.setStreamVolume(AudioManager.STREAM_MUSIC, index, 0);
            GeneralPacket.volume = nibble;
            Lg.i("cluster volume " + nibble + "/15 -> index " + index);
            RelayService.pushGeneralNow();
        } catch (Exception e) {
            Lg.w("set volume failed: " + e);
        }
    }

    /** Media buttons, so the cluster's play/pause/skip keys keep working. */
    private static void media(int keyCode) {
        Context c = RelayService.context();
        if (c == null) {
            return;
        }
        try {
            AudioManager am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) {
                return;
            }
            am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, keyCode));
            am.dispatchMediaKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, keyCode));
            Lg.i("cluster media key " + keyCode);
        } catch (Exception e) {
            Lg.w("media key failed: " + e);
        }
    }
}
