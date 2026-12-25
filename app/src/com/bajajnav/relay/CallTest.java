package com.bajajnav.relay;

import android.os.Handler;
import android.os.Looper;

/**
 * "Call during navigation" check for the Advanced screen: plays a short fake
 * route through {@link NavState} and rings a fake call over the top of it, so
 * the rider can see at the bike whether the caller gets the cluster screen and
 * whether the arrows come back afterwards.
 *
 * Timeline: arrows for 4 s, the test call rings for 12 s (or until a cluster
 * key answers/declines it), then arrows for another 8 s.
 *
 * It also runs without a bike: nothing is sent, but the main screen's cluster
 * preview plays the same scene.
 */
final class CallTest {
    private static final long STEP_MS = 1000L;
    private static final int RING_AT_S = 4;
    private static final int RING_FOR_S = 12;
    private static final int TOTAL_S = 30;

    private static final Handler UI = new Handler(Looper.getMainLooper());
    private static boolean running = false;
    private static int second = 0;

    private CallTest() {
    }

    static boolean isRunning() {
        return running;
    }

    /** Returns null when started, or the reason it cannot start. */
    static String start() {
        if (running) {
            return "Test already running";
        }
        if (NavState.active) {
            return "Stop Google Maps navigation first";
        }
        running = true;
        second = 0;
        Lg.i("TEST call-during-navigation started");
        UI.post(TICK);
        return null;
    }

    private static final Runnable TICK = new Runnable() {
        @Override
        public void run() {
            if (second >= TOTAL_S) {
                NavState.clear();
                running = false;
                Lg.i("TEST call-during-navigation finished");
                return;
            }
            // 600 m to a right turn, closing at ~20 m/s; the last few seconds
            // drop under 100 m so the blinking arrow shows up too.
            int step = Math.max(30, 600 - second * 20);
            int total = 5200 - second * 20;
            int icon = step < 100 ? TbtFrame.TURN_RIGHT + 32 : TbtFrame.TURN_RIGHT;
            NavState.update(icon, step, total, 900 - second, -1, -1, true, "Test Road");
            if (second == RING_AT_S) {
                PhoneBridge.get().simulateIncoming("Test Caller", RING_FOR_S * 1000L);
            }
            second++;
            UI.postDelayed(this, STEP_MS);
        }
    };
}
