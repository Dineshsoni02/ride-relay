package com.bajajnav.relay;

/** Tells a caller's name or number from the dialer's own wording around it. */
final class CallerName {
    private CallerName() {
    }

    static boolean isName(String s) {
        if (s == null) {
            return false;
        }
        String t = s.trim();
        if (t.isEmpty()) {
            return false;
        }
        String lower = t.toLowerCase();
        if (lower.contains("calling") || lower.contains("dialing") || lower.contains("dialling")
                || lower.contains("ringing") || lower.contains("connecting")
                || lower.contains("incoming call") || lower.contains("outgoing call")
                || lower.equals("incoming") || lower.equals("outgoing")) {
            return false;
        }
        if (t.matches("^\\d{1,2}:\\d{2}(:\\d{2})?$")) {
            return false;
        }
        // "Incoming voice call", "Ongoing HD call", "Incoming call via SIM 1"
        if (lower.matches("(incoming|outgoing|ongoing|current|active)\\b.*\\bcall\\b.*")
                || lower.matches("(call )?(on hold|ended)") || lower.matches("sim ?\\d.*")
                || lower.matches("(tap|touch) to return.*") || lower.equals("unknown")) {
            return false;
        }
        return !lower.equals("call") && !lower.equals("phone") && !lower.equals("mobile")
                && !lower.equals("ongoing call") && !lower.equals("in call")
                && !lower.equals("in-call") && !lower.startsWith("call with")
                && !lower.startsWith("missed call");
    }
}
