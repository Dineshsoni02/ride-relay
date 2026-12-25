# Ride Relay 1.9-n250

## Fixed: normal phone calls showed nothing

- The caller's name was read only from a fixed list of dialer apps, with no vivo / iQOO one
  on it, and a call without a name was sent with the "has caller" flag off. The phone's
  default dialer and any built-in calling app are now recognised, and a call with no name
  shows as "Incoming call".
- With the Phone permission off, normal calls were not noticed at all, while WhatsApp calls
  were. The dialer's notification, and failing that the phone's audio mode, now stand in.
- An outgoing call gives the screen back to navigation once the dialer shows a call timer.
- The cluster's answer / decline keys press the dialer's own buttons when the app may not
  answer calls itself.

## Fixed: little or wrong information from Google Maps

On Android 16 and later Maps posts a shorter notification. Now read correctly: the turn or
road after the distance in the title, the distance left (from the progress bar), am / pm
of the arrival time, and the destination arrows. Also:

- Another Maps notification (a suggestion, a promotion) can no longer end the route.
- A route already running when the app starts is picked up at once.
- When Android hides Maps' content on a locked phone, the last arrow stays and the setup
  list says why.
- "1,100 ft" is no longer read as 1.1 ft.

## Tested

`./test.sh`, and two Android 14 emulators against the simulated cluster: real modem calls
with and without the Phone permission and notification access, missed call, a stand-in
WhatsApp call, a stand-in Maps posting both layouts, and a call during navigation.
**Not tested on an iQOO phone, on Android 17, or on a motorcycle.** The Maps layout comes
from field captures published by the garmin-hud-link project (MIT).

Installs over 1.8-n250 with settings and rides kept.
