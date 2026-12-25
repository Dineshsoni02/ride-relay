# Ride Relay 1.8-n250

Built on upstream v1.7 for a Bajaj Pulsar N250 (2024). Everything from v1.7 is still
there; this adds call handling that works during navigation, more on the cluster, a link
that looks after itself, and a new interface.

## How far this has been tested

| | |
|---|---|
| Builds, and `./test.sh` passes | yes |
| Screens, on an Android 14 emulator | main screen, cluster preview (route, incoming call), Advanced, ride list, ride detail, GPX export, the link states (connected, watching, not paired) |
| **Over Bluetooth, against a simulated cluster** — `tools/fakebike` on a second Android 14 emulator, with the same service and characteristics as the bike | pairing; link setup; both status packets (55 and 89 bytes); arrow frames; a call taking the screen during navigation and giving it back; answer / decline from the cluster's keys, for a test call and for real modem calls; missed-call packet; SMS alert packet; alert, missed-call, volume, media and take-me-home keys with their echoes; reconnect after an app update, after Bluetooth off / on, and after the cluster was off for 40 s; give up → watch → wake when the cluster comes back |
| App calls, on the emulator with a stand-in calling app | call-style and plain notifications: incoming → answered → ended, declined, missed |
| **On a motorcycle** | **not yet** — nothing below has been seen on a real cluster |

The simulated cluster shows that the right packets leave the phone at the right moments
and that the keys come back. What a real cluster *draws* for those packets is the part
only a bike can answer; `docs/PROTOCOL.md` §9 marks each unconfirmed item.

## Calls

- **A call now takes the cluster during navigation.** Arrow frames are held back while the
  phone rings and resume when you answer or the call ends. Four modes in *Advanced → When
  a call comes in during navigation*; the default clears navigation while ringing.
- **WhatsApp, Telegram, Signal and other app calls** show like phone calls, and the
  cluster's answer / decline keys act on them.
- Caller updates jump ahead of queued arrow frames, and repeat every tick while ringing.
- With two calls at once (an app call and a phone call), the cluster's keys act on the
  call the cluster is showing, not on the other one.
- *Advanced → Test frames → Call during navigation*: a fake route with a fake call, to
  check all of this at the bike without anyone phoning. Without a bike it plays on the
  main screen's preview.
- *Advanced → Test frames → Cluster key: Answer / Decline*: does what the cluster's call
  keys do, without the bike.
- Fixed: an old "Missed calls" notification left in the shade could be shown as the name
  of the next caller.
- Fixed: after the bike was switched off and on, a changed key counter could be read as a
  key press (music toggling, a call being hung up). Fixed: a write's fallback timeout
  could complete a later write. Fixed: a call starting within two seconds of the previous
  one could be cleared by the earlier call's timer. Fixed: a packet could be dropped
  because the key poll was on the air when it was sent.

## On the cluster

- **Message alerts** (off by default): who an SMS or WhatsApp message is from. Telegram,
  Signal, Instagram and Messenger optional, shown as SMS. Each conversation is tracked on
  its own, so a notification the messaging app merely re-posts is not counted again, and
  the count clears when the messages are read on the phone.
- Phone icons show the real mobile signal. With the V2 status packet also headset and Do
  Not Disturb, and an optional birthday for the cluster's greeting.
- **Take me home**: the cluster key, and a button on the main screen, start Google Maps
  two-wheeler navigation to a saved address.
- Roundabout exit number, when Maps spells it out.
- The destination flag stays up for a few seconds when a route ends at the destination.
- A road name can no longer be read as an instruction ("towards Head Post Office Road"
  used to draw a straight arrow over a turn).
- Media keys are acknowledged the way the official app does (v2 status packet).

## Connection

- **Fixed: pairing never finished on Android 13 and newer.** The phone's "paired"
  message did not reach the app, so after accepting the prompt it stayed on "Pairing…"
  until Connect was tapped again. It now connects the moment pairing completes.
- After giving up, the app **watches for the bike** with a low-power scan and connects
  when the ignition comes on. The watch keeps working while the phone sleeps.
- Starting a route in Google Maps, or opening the app, retries at once.
- Recovers when Bluetooth is switched off and on, and when a link connects but never
  becomes usable.
- A pairing prompt you cancel stays cancelled: the link shows **Not paired** until you tap
  Connect, instead of bringing the prompt back every few seconds.
- Starts again after the phone restarts, and after the app is updated.
- **Bike link** Quick Settings tile, and Connect / Disconnect on the ongoing notification,
  which now says what the link is doing.
- *Background running* check with a one-tap fix, because battery optimisation is the usual
  reason a link dies with the screen off.

## App

- New dark interface. The main screen opens with a live **preview of the cluster**.
- *Finish setup* list that shows only what is still missing.
- Rides: **Export GPX** to *Downloads/RideRelay*.
- *Advanced → Copy cluster report*: what this bike's cluster exposes over Bluetooth — the
  starting point for supporting more of it.
- The updater explains when an official release cannot install over a self-signed build.
- `./test.sh`: plain-JVM checks for text parsing and packet layouts.
- `tools/fakebike`: a simulated cluster for a spare phone or a second emulator.

## Installing

This build is signed with a key made on the machine that built it, not the upstream
release key. Android will not install it over the GitHub release (or the reverse):
uninstall the other one first. That erases the saved bike and the ride log. The bike
stays paired in the phone's Bluetooth settings, so *Find bike* connects without a new
pairing prompt.

## Not in this build

Showing the playing track, and dialling favourites or recent calls from the cluster. The
packet layouts for those are not known yet (`docs/PROTOCOL.md` §9.4).
