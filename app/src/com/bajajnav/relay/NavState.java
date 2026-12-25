package com.bajajnav.relay;

/** Current navigation state parsed from the Google Maps notification. */
final class NavState {
    static volatile boolean active = false;
    static volatile int maneuver = TbtFrame.STRAIGHT;
    static volatile int stepMeters = 0;
    static volatile int totalMeters = 0;
    static volatile int etaSeconds = -1;
    /** Arrival clock as shown by Maps: 12-hour hour (1-12), minute, am/pm. -1 hour = unknown. */
    static volatile int etaHour = -1;
    static volatile int etaMinute = -1;
    static volatile boolean etaIsAm = true;
    static volatile String street = "";
    /** Roundabout exit number (1-7) when Maps spells it out, else 0. */
    static volatile int roundaboutExit = 0;
    /**
     * While non-zero the route is over and the cluster is showing "destination
     * reached"; RelayService clears the state once this time passes.
     */
    static volatile long arrivedUntilMs = 0L;
    static volatile String rawTitle = "";
    static volatile String rawText = "";
    static volatile String rawSubText = "";
    /** When Android last handed us Maps' notification with its content hidden; 0 = it is readable. */
    static volatile long redactedMs = 0L;
    static volatile long lastUpdateMs = 0L;
    static volatile long seq = 0L;

    private NavState() {
    }

    static synchronized void update(int maneuverId, int step, int total, int etaSec,
                                    int clockHour, int clockMin, boolean clockAm, String streetText) {
        maneuver = maneuverId;
        stepMeters = Math.max(0, step);
        totalMeters = Math.max(0, total);
        etaSeconds = etaSec;
        etaHour = clockHour;
        etaMinute = clockMin;
        etaIsAm = clockAm;
        street = streetText == null ? "" : streetText;
        arrivedUntilMs = 0L;
        lastUpdateMs = System.currentTimeMillis();
        seq++;
        active = true;
    }

    /**
     * The route ended within sight of the destination: hold the arrival flag on
     * the cluster for a few seconds instead of blanking it straight away, the
     * way the official app announces an arrival.
     */
    static synchronized void arrive(long holdMs) {
        maneuver = TbtFrame.DEST_REACHED;
        stepMeters = 0;
        totalMeters = 0;
        roundaboutExit = 0;
        arrivedUntilMs = System.currentTimeMillis() + holdMs;
        lastUpdateMs = System.currentTimeMillis();
        seq++;
        active = true;
    }

    static synchronized void clear() {
        active = false;
        roundaboutExit = 0;
        arrivedUntilMs = 0L;
        lastUpdateMs = System.currentTimeMillis();
        seq++;
    }
}
