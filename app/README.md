# Ride Relay — app

The Android app. See the [project README](../README.md) for what it does and how to use
it; this file covers the internals and the build.

## Layout

```
AndroidManifest.xml        permissions, services, app icon
build.sh                   aapt2 + javac + d8 + zipalign + apksigner
test.sh, test/             plain-JVM checks for text parsing and packet layouts
res/                       app icon, theme and colours, vector icons, strings
src/com/bajajnav/relay/
  MainActivity.java        main screen: cluster preview, bike link, setup list, switches, rides
  ClusterPreviewView.java  draws what is being sent to the cluster (arrow, distance, caller)
  AdvancedActivity.java    packet mode, connection, calls, alerts, take-me-home, NFC, tests, log
  TripsActivity.java       ride log list + detail dialog
  GpxExport.java           a recorded ride as a GPX track in Downloads/RideRelay
  Ui.java                  shared view helpers (palette, cards, buttons, switch rows)
  RelayService.java        foreground service; 800 ms TBT loop, general heartbeat, call hold
  NavListener.java         the NotificationListenerService (Maps + phone + chat apps)
  NavParser.java           turns the Maps notification into NavState
  ManeuverMatcher.java     shape-matches the notification icon against Maps' drawables
  NavState.java            the parsed navigation state
  PhoneBridge.java         phone and app calls, caller name, missed calls, message alerts
  Controls.java            decodes the cluster's control characteristic
  ClusterLink.java         BLE: scan, bond, GATT handshake, write queue, reconnect, watch, polling
  TbtFrame.java            48-byte turn-by-turn frame
  GeneralPacket.java       legacy 55-byte / v2 89-byte general status packet
  Alerts.java              63-byte missed-call packet, 44-byte message alert
  Pack.java                byte helpers (UTF-8 clamping, timestamps, checksums)
  HomeNav.java             "take me home": Google Maps navigation to the saved address
  CallTest.java            fake route + fake call, for checking call priority at the bike
  Power.java               battery-optimisation check and request
  BootReceiver.java        restart after boot / app update
  LinkTileService.java     Quick Settings tile: connect / disconnect
  TripStore.java           SQLite ride log
  TripRecorder.java        GPS sampling and ride bookkeeping
  RouteView.java           route trace drawn from the stored points
  Lg.java                  tiny logger (logcat + in-app ring buffer)
```

## Build

```sh
./build.sh              # -> out/ride-relay.apk
```

Needs JDK 17+ and Android build-tools **35** plus `platforms/android-34`.
`ANDROID_HOME` defaults to `/opt/homebrew/share/android-commandlinetools`.

`./test.sh` compiles `test/SanityTest.java` against the built classes and runs it on the
plain JVM: Maps instruction parsing, frame and packet layouts, GPX output. It needs no
device.

Why not Gradle: the whole app is plain Java with a handful of resources, so
`aapt2` + `javac` + `d8` is faster, has no dependency resolution and no network. Two
gotchas worth knowing if you touch the build:

- Use build-tools 35's `d8`. 34's crashes with `NullPointerException` on any class with
  nested or anonymous classes.
- `javac` with `--classpath android.jar` (not `-bootclasspath`, which fails on
  `LambdaMetafactory`).

## Key implementation notes

**Maneuver detection.** Google Maps' notification exposes distance, an arrival clock and
a road name — never the direction. `ManeuverMatcher` loads Maps' own
`maneuver_*` drawables via `createPackageContext("com.google.android.apps.maps")`,
renders each one, and compares it to the notification's icon after cropping both to
their foreground bounding box and resampling to a 28×28 boolean grid. That
box-normalisation cancels out icon size, padding, aspect and tint.

This needs `<queries><package android:name="com.google.android.apps.maps"/></queries>`
in the manifest (Android 11+ package visibility) and `Icon.loadDrawable()` — note
`Icon.getBitmap()` is not public API.

**BLE handshake.** The cluster expects `discoverServices()` → enable CONTROL
notifications → `requestMtu(256)` before it accepts writes; the link is treated as ready
on `onMtuChanged(status=0)` with a 2.5 s fallback.

**Reconnect.** A dead `BluetoothGatt` must be closed before retrying, late callbacks from
a closed client must be ignored (compare the callback's `BluetoothGatt` against the
current one), and the backoff must reset once a link is healthy. Miss any of those and
the connection flaps. A link that connects but never becomes usable (service discovery
fails, or never calls back) is torn down and retried after 30 s rather than left on
"discovering services".

**Pairing.** The bond-state receiver has to be registered `RECEIVER_EXPORTED` on Android
13+: the broadcast comes from the Bluetooth app, which is not the system user, and a
receiver that is not exported never gets it — pairing completes and the app goes on
waiting. Pairing needs the rider, so it is not retried like a dropped link: three failures,
or one cancel on the phone, and the link parks as *Not paired* until Connect is tapped. A
retry waits at least 8 s, because a new `createBond()` sent while the phone is still
clearing up the failed one is thrown out on the spot.

**Reconnect gives up, then watches.** Trying forever is wasteful when the bike is parked:
the backoff climbs 3 s → 6 s → 9 s → 12 s → 15 s, and after 10 consecutive failures (two to
seven minutes, depending on how long the phone takes to report each one) the link stops
retrying. `gaveUp` is cleared by a manual `connect()` and by a
healthy `onReady()`. Instead of sitting idle it then starts a `SCAN_MODE_LOW_POWER` scan
with a `ScanFilter` on the saved address (`startWatch`); the first advertisement from the
bike calls `connect()`. The filter is what lets the scan run with the screen off. Android
demotes any scan older than 30 minutes to opportunistic, so the watch is restarted every
15 minutes and on `ACTION_SCREEN_ON`. That timer is an `AlarmManager` alarm
(`setAndAllowWhileIdle`) backed by a `Handler` delay, because a `Handler` delay alone does
not advance while the phone sleeps. The alarm is inexact — the system may deliver it up to
three quarters of its delay late — which is why the interval is 15 minutes and not 25.
`nudge()` retries at once when a route starts or the app is opened, and an adapter-state
receiver reconnects after Bluetooth is toggled. Neither does so while the link is parked as
*Not paired*: retrying would put the pairing prompt back on the screen, and only Connect
(the button, the tile, the notification action) asks for that.

A cluster that advertises but cannot be linked would turn the watch into an endless loop:
advertisement → ten attempts → give up → watch → advertisement. So a round the watch
started that never reached a working link makes the watch pause before it listens again
(1, 3, 10, 30, then 60 minutes); a working link or a manual Connect resets that.

**Write queue.** Arrow frames and general packets are full snapshots, so a newer one
replaces any older copy still queued; phone packets (general, missed call, alert) and stop
frames are inserted ahead of queued arrow frames. Each write has a sequence number, and
both its callback and its fallback timeout complete only that number — a late timeout can
no longer pop a newer write off the queue. GATT refuses a second operation while one is
on the air, so a write waits for a pending key read (the read's callback pumps the queue)
and a refused write is retried up to three times, 150 ms apart; only those timed retries
count against a packet, not the pumps caused by other packets being queued behind it.

**Call hold.** `RelayService.tick` holds arrow frames back while `callTakesScreen()` says a
call needs the cluster (see `docs/PROTOCOL.md` §9.1). `PhoneBridge.setCall` kicks the loop
so the hand-over does not wait for the next tick.

**Foreground service.** `startForeground(..., FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)`
throws `SecurityException` until `BLUETOOTH_CONNECT` is granted, so the service retries
on each tick and the activity restarts it after the permission result.

**Control polling.** The cluster advertises the control characteristic as *read-only* and
gives it no CCCD, so notifications are not possible. Like the official app, the app reads
it every 700 ms and acts on bytes that changed since the previous sample. The first sample
of every link only seeds the previous values — the characteristic carries sticky state
(dial source, playlist page) that must not be mistaken for a key press, and after the bike
has been off its counters need not match the ones remembered (`Controls.reset()` in
`onReady`). Reads are skipped while a write
is queued: GATT allows one operation at a time and a read landing on a write makes the
write fail, which is exactly how a call-state packet gets lost.

**Phone state.** `PhoneBridge` listens with `PhoneStateListener` (needs `READ_PHONE_STATE`)
for ringing/off-hook/idle, and takes the caller's name from the dialer's own notification
through the notification listener — no contacts or call-log permission. Answering or
declining from the cluster uses `TelecomManager.acceptRingingCall()` / `endCall()`
(`ANSWER_PHONE_CALLS`).

Two fallbacks cover phones where that is not enough. The dialer's notification drives the
call by itself when no call state arrives; a dialer is a known package, the phone's default
dialer, or a built-in app posting a call notification (`PhoneBridge.isDialer`). And
`onAudioMode` notices ringtone / in-call audio mode, which needs no permission. A call with
no name goes out as "Incoming call": with an empty name the packet's has-caller byte is 0.

**Maps layouts.** `NavParser.readFields` reads both: distance in the title and instruction
in the text (up to Android 15), and the Android 16+ Live Update, `900 m · Turn left` with
no text, only the arrival time in the sub-text, and the distance left in the progress bar.

**App calls.** WhatsApp, Telegram, Signal and similar calls never reach
`PhoneStateListener` on most phones. Their call notifications (`CATEGORY_CALL`, or the
Android 12+ call-style extras) drive the same call state: `android.callType` and the
`android.answerIntent` / `declineIntent` / `hangUpIntent` extras where present, action
labels otherwise. Accept and reject from the cluster `send()` those PendingIntents. If the
phone's own call state starts reporting the same call (apps that register with Telecom),
it takes over and the notification only supplies the name and the actions.

**Message alerts.** Off by default. SMS and WhatsApp notifications become the 44-byte
alert packet with the sender only; group summaries, ongoing entries and WhatsApp's
missed-call boilerplate are skipped, and the same sender + text within a minute is sent
once.

**Ride log.** The bike sends no telemetry — the only bike→phone data is the control
characteristic — and the official app's trips come from Bajaj's cloud. So `TripRecorder`
builds its own from GPS while the link is up: 5 s / 8 m sampling, accuracy and
teleport-jump filters, a ride saved only if it is at least 200 m and 60 s, and a split
after ten minutes parked. Distance/time/speed go into SQLite (`rides.db`); the route is
thinned to one point per ~40 m.

## Frame formats

`TbtFrame` (characteristic `0110676e-…`, 48 bytes):

| Offset | Size | Field |
|---|---|---|
| 0 | 1 | type (bit 0) \| step unit (bit 4, 1 = metres) \| AM/PM (bit 7) |
| 1 | 1 | maneuver icon id |
| 2–5 | 4 | step distance, 16.16 fixed point, little-endian |
| 6 | 1 | ETA minute |
| 7 | 1 | ETA hour (1–12) \| roundabout exit << 4 |
| 8–11 | 4 | total distance, 16.16 fixed point, little-endian |
| 12 | 1 | total unit (bit 0) \| GPS status (bits 2–3) |
| 13 | 1 | take-me-home ack |
| 14 | 1 | text length |
| 15–45 | 31 | text |
| 46 | 1 | unused |
| 47 | 1 | checksum = sum(bytes 0..46) & 0xFF |

Maneuver ids are the official app's `PrimaryTurns` values (66–90). The cluster blinks an
arrow when the turn is under 100 m, which the app reproduces by adding 32 to the id.

`Alerts.missedCall` (`0310676e-…`, 63 bytes): `[0]` = 1, `[1]` name length,
`[2..33]` name, `[34]` number length, `[35..52]` number, `[53..56]` epoch seconds.
No checksum.

`Alerts.alert` (`0410676e-…`, 44 bytes): `[0]` type (1 SMS, 2 WhatsApp), `[1]` sender
length, `[2..33]` sender, `[34..37]` epoch seconds. No checksum.

`GeneralPacket` puts the call state in the low nibble of byte 1 (0 none, 1 incoming,
2 outgoing, 3 active, 4 ended), the caller name at `[18]`/`[19]` + `[20..51]` (v2) or
`[18]`/`[20]` + `[21..50]` (legacy), the missed-call count at `[13]`, the alert count at
`[15]`, and the acknowledgements the cluster compares against at `[4..17]`. Byte 2 carries
the signal level. v2 only: byte 0 bit 4 is the headset flag, byte 1 bit 7 Do Not Disturb,
byte 2 bits 3–7 and byte 3 the birthday, and bytes `[7..12]` echo the media keys.

See [`../docs/PROTOCOL.md`](../docs/PROTOCOL.md) for the full picture.
