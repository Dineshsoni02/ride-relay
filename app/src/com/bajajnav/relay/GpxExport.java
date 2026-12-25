package com.bajajnav.relay;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Writes a recorded ride as a GPX 1.1 track, the format every map and fitness
 * app can open. The ride log keeps positions only (one point every ~40 m, no
 * per-point time), so the track carries the ride's start time and its shape.
 */
final class GpxExport {
    static final String MIME = "application/gpx+xml";

    /** Where the file went: a shareable Uri (Android 10+) and a path to show. */
    static final class Result {
        final Uri uri;
        final String shownPath;

        Result(Uri uri, String shownPath) {
            this.uri = uri;
            this.shownPath = shownPath;
        }
    }

    private GpxExport() {
    }

    static String fileName(TripStore.Trip t) {
        return "ride-" + new SimpleDateFormat("yyyyMMdd-HHmm", Locale.US)
                .format(new Date(t.started)) + ".gpx";
    }

    static String build(TripStore.Trip t) {
        SimpleDateFormat iso = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US);
        iso.setTimeZone(TimeZone.getTimeZone("UTC"));
        String when = iso.format(new Date(t.started));
        String name = "Ride " + new SimpleDateFormat("d MMM yyyy HH:mm", Locale.US)
                .format(new Date(t.started));
        StringBuilder sb = new StringBuilder(4096);
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
                .append("<gpx version=\"1.1\" creator=\"Ride Relay\" ")
                .append("xmlns=\"http://www.topografix.com/GPX/1/1\">\n")
                .append("  <metadata><name>").append(name).append("</name><time>")
                .append(when).append("</time></metadata>\n")
                .append("  <trk>\n    <name>").append(name).append("</name>\n")
                .append("    <desc>").append(String.format(Locale.US,
                        "%.1f km, average %.1f km/h, top %.1f km/h",
                        t.km(), t.avgKmh, t.maxKmh)).append("</desc>\n")
                .append("    <trkseg>\n");
        String pts = t.points == null ? "" : t.points;
        for (String p : pts.split(";")) {
            int comma = p.indexOf(',');
            if (comma <= 0 || comma >= p.length() - 1) {
                continue;
            }
            try {
                double lat = Double.parseDouble(p.substring(0, comma));
                double lng = Double.parseDouble(p.substring(comma + 1));
                sb.append(String.format(Locale.US,
                        "      <trkpt lat=\"%.6f\" lon=\"%.6f\"/>\n", lat, lng));
            } catch (NumberFormatException ignored) {
                // skip a malformed point rather than lose the ride
            }
        }
        sb.append("    </trkseg>\n  </trk>\n</gpx>\n");
        return sb.toString();
    }

    /** Saves to Downloads/RideRelay on Android 10+, else to the app's own folder. */
    static Result save(Context c, TripStore.Trip t) throws Exception {
        byte[] data = build(t).getBytes(StandardCharsets.UTF_8);
        String name = fileName(t);
        if (Build.VERSION.SDK_INT >= 29) {
            ContentResolver cr = c.getContentResolver();
            ContentValues v = new ContentValues();
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, MIME);
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/RideRelay");
            Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
            if (uri == null) {
                throw new IllegalStateException("could not create the file");
            }
            try (OutputStream out = cr.openOutputStream(uri)) {
                if (out == null) {
                    throw new IllegalStateException("could not open the file");
                }
                out.write(data);
            }
            return new Result(uri, "Downloads/RideRelay/" + name);
        }
        File dir = c.getExternalFilesDir(null);
        if (dir == null) {
            dir = c.getFilesDir();
        }
        File f = new File(dir, name);
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(data);
        }
        return new Result(null, f.getAbsolutePath());
    }
}
