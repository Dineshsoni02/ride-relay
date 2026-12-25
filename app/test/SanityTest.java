package com.bajajnav.relay;

/**
 * Plain-JVM checks for the parts that need no phone and no bike: reading Google
 * Maps' instruction text, and the byte layout of the packets sent to the
 * cluster. Run with ./test.sh after a build.
 */
public class SanityTest {
    private static int fails = 0;

    private static void eq(String what, Object got, Object want) {
        boolean ok = String.valueOf(got).equals(String.valueOf(want));
        if (!ok) {
            fails++;
        }
        System.out.println((ok ? "ok   " : "FAIL ") + what + " -> " + got
                + (ok ? "" : "  (want " + want + ")"));
    }

    /** Maneuver from a notification's title + text, the way NavParser.parse does it. */
    private static int maneuver(String title, String text) {
        String lower = (NavParser.instructionPart(title) + " "
                + NavParser.instructionPart(text)).trim();
        return NavParser.classifyManeuver(lower);
    }

    public static void main(String[] args) {
        // A road name must never be read as an instruction (-1 = let the icon decide).
        eq("towards Head Post Office Road", maneuver("200 m", "towards Head Post Office Road"), -1);
        eq("towards MG Road", maneuver("130 m", "towards MG Road"), -1);
        eq("Keep left towards Turn Right Junction",
                maneuver("300 m", "Keep left towards Turn Right Junction"), TbtFrame.KEEP_LEFT);
        eq("Turn left onto Go Down Street",
                maneuver("50 m", "Turn left onto Go Down Street"), TbtFrame.TURN_LEFT);

        // Maps' short form has no verb: the direction word is all there is.
        eq("Left onto MG Road", maneuver("50 m", "Left onto MG Road"), TbtFrame.TURN_LEFT);
        eq("Right onto Left Bank Road", maneuver("50 m", "Right onto Left Bank Road"),
                TbtFrame.TURN_RIGHT);
        eq("onto MG Road", maneuver("50 m", "onto MG Road"), -1);

        // Explicit instructions still win.
        eq("Turn right", maneuver("20 m", "Turn right"), TbtFrame.TURN_RIGHT);
        eq("Head east", maneuver("20 m", "Head east"), TbtFrame.STRAIGHT);
        eq("Slight right onto NH 48", maneuver("1.2 km", "Slight right onto NH 48"),
                TbtFrame.SLIGHT_RIGHT);
        eq("Make a U-turn", maneuver("300 m", "Make a U-turn"), TbtFrame.U_TURN_LEFT);
        // The last turn of a route is still a turn, not the destination.
        eq("Turn right onto X, then arrive at Y",
                maneuver("90 m", "Turn right onto X, then arrive at Y"), TbtFrame.TURN_RIGHT);
        eq("Arrive at your destination", maneuver("90 m", "Arrive at your destination"),
                TbtFrame.DEST_REACHED);

        // Android 16+ Live Update layout (Maps 26.x): merged title, no text, arrival
        // time only, distance left in the progress bar, no-break spaces.
        NavParser.Fields f16 = NavParser.readFields("900\u00A0m · Turn left", "",
                "Arrive 4:26\u202Fpm", "", "", "", 5, 468939);
        eq("live update: step", f16.stepMeters, 900);
        eq("live update: maneuver", f16.maneuver, TbtFrame.TURN_LEFT);
        eq("live update: total from progress bar", f16.totalMeters, 468934);
        eq("live update: no road given", f16.street, "");
        int[] c16 = NavParser.parseEtaClock(NavParser.spaces("Arrive 4:26\u202Fpm"));
        eq("live update: arrival clock", c16[0] + ":" + c16[1] + (c16[2] == 1 ? "am" : "pm"),
                "4:26pm");
        f16 = NavParser.readFields("1.5\u00A0km · MG Road", "", "Arrive 16:26", "", "", "",
                0, 8994);
        eq("live update: road", f16.street, "MG Road");
        eq("live update: road is no maneuver", f16.maneuver, -1);
        eq("live update: 1.5 km", f16.stepMeters, 1500);
        eq("live update: road that starts like an instruction", NavParser.readFields(
                "200 m · Head Post Office Road", "", "", "", "", "", 0, 0).street,
                "Head Post Office Road");
        eq("live update: bare heading is no road", NavParser.readFields(
                "Head north", "", "", "", "", "", 0, 0).street, "");
        f16 = NavParser.readFields("50 m · Turn right onto MG Road", "", "", "", "", "", 0, 0);
        eq("live update: turn and road", f16.maneuver + " " + f16.street,
                TbtFrame.TURN_RIGHT + " MG Road");
        eq("live update: total falls back", f16.totalMeters, -1);
        f16 = NavParser.readFields("Head north on NH 48", "", "Arrive 12:43", "", "", "200 m",
                0, 8994);
        eq("live update: distance from the chip", f16.stepMeters + " " + f16.street, "200 NH 48");
        eq("live update: road number is no distance", NavParser.readFields(
                "Head north on A1 40 km", "", "", "", "", "", 0, 0).stepMeters, -1);
        // The older layout reads as before.
        f16 = NavParser.readFields("130\u00A0m", "towards MG Road",
                "39 min · 35\u00A0km · 4:26 pm ETA", "", "", "", 0, 0);
        eq("older layout", f16.stepMeters + " " + f16.totalMeters + " " + f16.maneuver + " "
                + f16.street, "130 35000 -1 MG Road");
        eq("thousands", NavParser.parseDistanceMeters("1,100 ft"), 335);
        eq("thousands + decimal", NavParser.parseDistanceMeters("1,234.5 km"), 1234500);
        eq("decimal comma", NavParser.parseDistanceMeters("1,2 km"), 1200);

        // Dialer wording that is not a caller's name.
        for (String s : new String[]{"Incoming voice call", "Ongoing call", "Incoming call",
                "Incoming call via SIM 1", "SIM 2", "Call ended", "On hold",
                "Tap to return to call", "02:15"}) {
            eq("not a name: " + s, CallerName.isName(s), false);
        }
        for (String s : new String[]{"Asha", "+91 98765 43210", "Simran", "Active Gym"}) {
            eq("a name: " + s, CallerName.isName(s), true);
        }

        eq("roundabout exit number",
                NavParser.parseRoundaboutExit("At the roundabout, take the 2nd exit onto Ring Rd"), 2);
        eq("distance km", NavParser.parseDistanceMeters("1.2 km"), 1200);
        eq("distance in sub-text",
                NavParser.parseDistanceMeters("6 hr 17 min · 322 km · 4:57 am ETA"), 322000);
        int[] clock = NavParser.parseEtaClock("6 hr 17 min · 322 km · 4:57 am ETA");
        eq("arrival clock", clock[0] + ":" + clock[1] + (clock[2] == 1 ? "am" : "pm"), "4:57am");

        // 48-byte turn-by-turn frame.
        byte[] f = TbtFrame.build(1, TbtFrame.ROUNDABOUT_LEFT, false, 250, 4200, 4, 57, 2, "Ring Rd");
        eq("frame length", f.length, 48);
        eq("frame byte 0 (type | metres | PM)", f[0] & 0xFF, 1 | (1 << 4) | (1 << 7));
        eq("frame maneuver", f[1] & 0xFF, TbtFrame.ROUNDABOUT_LEFT);
        eq("frame step metres (16.16 LE)", (f[4] & 0xFF) | ((f[5] & 0xFF) << 8), 250);
        eq("frame ETA minute", f[6] & 0xFF, 57);
        eq("frame ETA hour", f[7] & 0x0F, 4);
        eq("frame roundabout exit", (f[7] & 0xFF) >> 4, 2);
        eq("frame total km whole part", (f[10] & 0xFF) | ((f[11] & 0xFF) << 8), 4);
        eq("frame total unit km, gps active", f[12] & 0xFF, 1 << 2);
        eq("frame text length", f[14] & 0xFF, 7);
        int sum = 0;
        for (int i = 0; i < 47; i++) {
            sum = (sum + f[i]) & 0xFF;
        }
        eq("frame checksum", f[47] & 0xFF, sum);
        eq("stop frame type bit", TbtFrame.stop()[0] & 1, 0);

        TbtFrame.takeMeHomeAck = 3;
        eq("take-me-home ack byte", TbtFrame.build(1, 71, true, 0, 0, 1, 0, 0, "")[13], 3);
        TbtFrame.takeMeHomeAck = 0;

        // 44-byte alert, 63-byte missed call.
        byte[] al = Alerts.alert(Alerts.TYPE_WHATSAPP, "Test Sender", 0x01020304L);
        eq("alert length", al.length, 44);
        eq("alert type", al[0], 2);
        eq("alert sender length", al[1], 11);
        eq("alert time big-endian", (al[34] & 0xFF) + "," + (al[37] & 0xFF), "1,4");
        byte[] mc = Alerts.missedCall("Asha", "9876543210", 0x01020304L);
        eq("missed call length", mc.length, 63);
        eq("missed call name length", mc[1], 4);
        eq("missed call number length", mc[34], 10);

        // Text never overruns its fixed field or splits a character.
        eq("utf8 clamp", Pack.utf8("ééééé", 5).length, 4);

        // GPX export.
        TripStore.Trip t = new TripStore.Trip();
        t.started = 0L;
        t.meters = 1234;
        t.points = "18.520430,73.856743;18.521000,73.857000;bad;";
        String gpx = GpxExport.build(t);
        eq("gpx points", gpx.split("<trkpt").length - 1, 2);
        eq("gpx first point", gpx.contains("lat=\"18.520430\" lon=\"73.856743\""), true);

        System.out.println(fails == 0 ? "ALL OK" : fails + " FAILED");
        if (fails != 0) {
            System.exit(1);
        }
    }
}
