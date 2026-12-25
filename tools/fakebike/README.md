# FakeBike — a simulated cluster

A small Android app that behaves like the cluster's Bluetooth side: it advertises as
`PULSAR N250 SIM`, exposes the same GATT service and characteristics, logs every packet
Ride Relay writes, and lets you "press" the cluster's keys from `adb`. With it the whole
relay can be exercised end to end — pairing, link setup, navigation frames, calls, alerts,
keys, link loss and recovery — without a motorcycle.

It runs on a spare Android phone (Android 12+) or on a second emulator. It is a test tool
only: it does not draw anything, and it says nothing about what a real cluster *shows* for
a packet. That part still needs the bike.

## Build and install

```sh
cd tools/fakebike
./build.sh                                   # -> out/fakebike.apk
adb -s <bike-device> install -r out/fakebike.apk
for p in BLUETOOTH_ADVERTISE BLUETOOTH_CONNECT POST_NOTIFICATIONS; do
  adb -s <bike-device> shell pm grant test.fakebike android.permission.$p
done
adb -s <bike-device> shell am start -n test.fakebike/.Main
adb -s <bike-device> logcat -s FakeBike      # everything it receives
```

On the phone running Ride Relay: **Find bike**, pick `PULSAR N250 SIM`, and accept the
pairing prompt **on both devices** (two Android devices ask on both sides; a real cluster
does not). If the fake bike is showing its *Settings → Connected devices* screen the prompt
appears there as a dialog; otherwise it is a notification.

## Two emulators

Android emulators on the same computer share a virtual Bluetooth radio, so two of them can
play phone and bike:

```sh
emulator -avd phone                 # Ride Relay
emulator -avd bike  -port 5556      # FakeBike
```

Both need a system image with virtual Bluetooth (API 33 or newer).

## What the log shows

```
LINK up status=0 peer=57:C7:ED:DA:B1:74
MTU 517
W 0210 len=89 c930…  |…|        general status packet
W 0110 len=48 11…    |…Test Road…|   arrow frame (bit 0 of byte 0 set), or a stop frame
W 0310 len=63 …      |(912) 345-6780|  missed call
W 0410 len=44 …      |555-1234|        message alert
READ 0a10 #50                          the key poll (every 50th is logged)
```

## Pressing keys

Each key is a counter byte in the control characteristic; a press is a change.

```sh
key() { adb -s <bike-device> shell am broadcast -n test.fakebike/.Rx --es cmd key --ei idx "$1"; }
key 1     # answer            key 2   # decline          key 3   # decline with message
key 5     # take me home      key 6   # resume           key 7   # pause
key 8     # next track        key 9   # previous track   key 10  # stop
key 11    # show missed call  key 12  # show alert       key 13  # launch player

adb -s <bike-device> shell am broadcast -n test.fakebike/.Rx --es cmd vol --ei v 9   # volume 0-15
```

Ignition off and on is the device's Bluetooth switch:

```sh
adb -s <bike-device> shell svc bluetooth disable
adb -s <bike-device> shell svc bluetooth enable
```

FakeBike reopens its GATT server and advertises again by itself.
