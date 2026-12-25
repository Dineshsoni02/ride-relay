package com.bajajnav.relay;

import android.annotation.SuppressLint;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedList;
import java.util.List;
import java.util.UUID;

/**
 * Owns the BLE GATT link to the bike cluster and writes frames.
 *
 * Handshake mirrors com.bajajconnect.ble.BleService:
 *   connect -> discoverServices -> requestMtu(256) -> enable CONTROL notifications
 *   -> (ready) send general status + TBT frames.
 */
@SuppressLint("MissingPermission")
final class ClusterLink {
    interface Listener {
        void onDevice(String name, String address, int rssi);

        void onConnection(boolean connected, String address, String name);

        void onStatus(String status);
    }

    static final UUID U_SVC = UUID.fromString("0010676e-6972-6565-6e69-676e4543544f");
    static final UUID U_TBT = UUID.fromString("0110676e-6972-6565-6e69-676e4543544f");
    static final UUID U_GEN = UUID.fromString("0210676e-6972-6565-6e69-676e4543544f");
    static final UUID U_CTL = UUID.fromString("0a10676e-6972-6565-6e69-676e4543544f");
    static final UUID U_MISSED = UUID.fromString("0310676e-6972-6565-6e69-676e4543544f");
    static final UUID U_ALERT = UUID.fromString("0410676e-6972-6565-6e69-676e4543544f");
    private static final UUID U_CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    /**
     * The official app reads the control characteristic instead of subscribing to
     * it: this cluster advertises READ only and has no CCCD. 700 ms is its
     * cadence, and it is the only way the cluster's buttons reach us.
     */
    private static final long CTL_POLL_MS = 700L;

    private static final ClusterLink INSTANCE = new ClusterLink();

    private Context ctx;
    private BluetoothAdapter adapter;
    private BluetoothLeScanner scanner;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic tbtChar;
    private BluetoothGattCharacteristic genChar;
    private BluetoothGattCharacteristic ctlChar;
    private BluetoothGattCharacteristic missedChar;
    private BluetoothGattCharacteristic alertChar;

    private final HandlerThread thread = new HandlerThread("cluster");
    private Handler h;
    private final List<Listener> listeners = new ArrayList<>();

    private volatile boolean scanning = false;
    private volatile boolean ready = false;
    /** Wall clock when the link last became ready, for "connected for 12 min". */
    private volatile long readySinceMs = 0L;
    /** Last link RSSI in dBm, 0 when unknown. */
    private volatile int rssi = 0;
    /** Negotiated MTU and the GATT layout of the last cluster we talked to. */
    private volatile int mtu = 0;
    private volatile String servicesDump = "";
    private static final long RSSI_POLL_MS = 5000L;
    private volatile boolean connected = false;
    private volatile boolean wantConnection = false;
    private volatile String wantAddress = null;
    private volatile String wantName = null;
    private volatile boolean gaveUp = false;
    /**
     * Consecutive failed attempts before auto-reconnect stops and the watch
     * takes over. An attempt at a bike that is switched off runs for up to 30 s
     * before the phone reports it failed, and the pause between attempts grows
     * to 15 s, so this is two to seven minutes.
     */
    private static final int MAX_AUTO_RETRIES = 10;
    private int reconnectAttempt = 0;
    private volatile String pendingBondAddress;
    private BroadcastReceiver bondReceiver;
    private BroadcastReceiver adapterReceiver;
    /** Bluetooth went off while we wanted the bike; reconnect when it is back. */
    private volatile boolean resumeWhenBluetoothOn = false;

    /*
     * Wake on bike. Once auto-reconnect has given up, a low-power scan filtered
     * to the saved bike's address keeps running; the cluster starts advertising
     * with the ignition, and the first advertisement reconnects us. Android
     * quietly downgrades any scan older than 30 minutes, so the scan is
     * restarted before that and whenever the screen comes on.
     *
     * The restart is driven by an alarm that may sleep, and the system is free
     * to deliver such an alarm up to three quarters of its delay late. Fifteen
     * minutes therefore means "between 15 and 26", which is still in time.
     */
    private volatile boolean watching = false;
    /** SystemClock.elapsedRealtime() of the last scan start. */
    private long watchStartedMs = 0L;
    private static final long WATCH_RESTART_MS = 15 * 60 * 1000L;
    private static final long WATCH_MIN_RESTART_GAP_MS = 60 * 1000L;

    /*
     * A cluster that advertises but cannot be linked (pairing lost on the bike,
     * another phone holding it) would wake us for another full round of
     * attempts every time the previous round gave up, for as long as it is in
     * range. So a round that the watch started and that never produced a
     * working link makes the watch wait before it listens again, longer each
     * time. A working link, or the rider asking for a connection, starts over.
     */
    private volatile boolean cycleFromWatch = false;
    private volatile int watchMisses = 0;
    private volatile long watchNotBeforeMs = 0L;
    private static final long[] WATCH_COOLDOWN_MS = {
            0L, 60_000L, 3 * 60_000L, 10 * 60_000L, 30 * 60_000L, 60 * 60_000L};

    /*
     * Pairing needs the rider: a prompt on the phone. It is therefore not
     * retried like a dropped link — a prompt that was dismissed must not come
     * back every few seconds.
     */
    private volatile int pairFailures = 0;
    private volatile boolean pairingStopped = false;
    private static final int MAX_PAIR_RETRIES = 2;
    private static final long PAIR_RETRY_MIN_MS = 8000L;
    /** Value of the bond broadcast's reason extra for "cancelled on this phone". */
    private static final int UNBOND_REASON_AUTH_CANCELED = 3;

    /*
     * The watch's timers must fire while the phone sleeps, which a Handler
     * delay does not: it counts awake time only. An alarm does the waking and
     * a Handler delay backs it up.
     */
    private static final String ACTION_WATCH_TIMER = "com.bajajnav.relay.WATCH_TIMER";
    private PendingIntent watchAlarm;
    private BroadcastReceiver watchAlarmReceiver;

    private final Runnable reconnectTask = new Runnable() {
        @Override
        public void run() {
            doConnect();
        }
    };
    private final Runnable connectSettleTask = new Runnable() {
        @Override
        public void run() {
            connectNow();
        }
    };

    /**
     * Pairing normally ends with a bond-state broadcast either way. If none
     * arrives (stack hiccup, prompt left unanswered) nothing would ever retry,
     * so after this long the attempt counts as failed. A prompt that is still
     * open is not dismissed: the next attempt simply finds pairing in progress.
     */
    private static final long BOND_TIMEOUT_MS = 45000L;
    private final Runnable bondTimeoutTask = new Runnable() {
        @Override
        public void run() {
            if (pendingBondAddress == null || !wantConnection) {
                return;
            }
            pendingBondAddress = null;
            pairingFailed("pairing timed out", false);
        }
    };

    /**
     * Connected, but the link never became usable: service discovery or the MTU
     * exchange did not call back. Nothing else notices that, so the link would
     * sit on "discovering services" until the bike was switched off.
     */
    private static final long SETUP_TIMEOUT_MS = 30000L;
    private final Runnable setupTimeoutTask = new Runnable() {
        @Override
        public void run() {
            if (!connected || ready || !wantConnection) {
                return;
            }
            Lg.w("link setup stalled — starting over");
            closeGatt();
            emitConn(false, wantAddress, wantName);
            scheduleReconnect("setup stalled");
        }
    };

    /** Polls the control characteristic while the link is up. */
    private final Runnable ctlPollTask = new Runnable() {
        @Override
        public void run() {
            if (!ready || ctlChar == null || gatt == null) {
                return;
            }
            // GATT runs one operation at a time: a read issued while a write is
            // in flight makes the write fail, which is how call packets get
            // lost. Only read when the write queue is idle.
            synchronized (queue) {
                if (ctlReadPending
                        && SystemClock.uptimeMillis() - ctlReadAtMs > CTL_READ_TIMEOUT_MS) {
                    ctlReadPending = false; // its answer is not coming; ask again
                }
                if (!currentDone || !queue.isEmpty() || ctlReadPending) {
                    h.postDelayed(this, CTL_POLL_MS);
                    return;
                }
            }
            boolean ok;
            ctlReadPending = true;
            ctlReadAtMs = SystemClock.uptimeMillis();
            try {
                ok = gatt.readCharacteristic(ctlChar);
            } catch (Exception e) {
                ok = false;
            }
            if (!ok) {
                ctlReadPending = false;
            }
            h.postDelayed(this, CTL_POLL_MS);
        }
    };

    // write queue
    private static final class Wr {
        final BluetoothGattCharacteristic c;
        final byte[] v;
        final int type;
        int attempts;
        /** After a refused attempt: not before this uptime. */
        long retryAtMs;

        Wr(BluetoothGattCharacteristic c, byte[] v, int type) {
            this.c = c;
            this.v = v;
            this.type = type;
        }
    }

    /** Head is the write on the air while {@code currentDone} is false. */
    private final LinkedList<Wr> queue = new LinkedList<>();
    private boolean currentDone = true;
    private volatile boolean ctlReadPending = false;
    /** SystemClock.uptimeMillis() when the pending key read was issued. */
    private volatile long ctlReadAtMs = 0L;
    /** A key read that has not answered by now is taken as lost. */
    private static final long CTL_READ_TIMEOUT_MS = 2000L;
    private static final int MAX_WRITE_RETRIES = 3;
    private static final long WRITE_RETRY_MS = 150L;

    private ClusterLink() {
    }

    static ClusterLink get() {
        return INSTANCE;
    }

    synchronized void init(Context context) {
        if (this.ctx != null) {
            return;
        }
        this.ctx = context.getApplicationContext();
        BluetoothManager bm = (BluetoothManager) this.ctx.getSystemService(Context.BLUETOOTH_SERVICE);
        this.adapter = bm == null ? null : bm.getAdapter();
        thread.start();
        h = new Handler(thread.getLooper());

        bondReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                if (!BluetoothDevice.ACTION_BOND_STATE_CHANGED.equals(i.getAction())) {
                    return;
                }
                BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                int state = i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1);
                if (d == null) {
                    return;
                }
                final String addr = d.getAddress();
                if (state == BluetoothDevice.BOND_BONDED) {
                    Lg.i("bonded " + addr);
                    if (pendingBondAddress != null && pendingBondAddress.equalsIgnoreCase(addr)) {
                        emitStatus("Paired — connecting…");
                        pendingBondAddress = null;
                        h.removeCallbacks(bondTimeoutTask);
                        h.post(ClusterLink.this::doConnect);
                    } else if (gaveUp && !connected && addr.equalsIgnoreCase(wantAddress)) {
                        // Paired after we had stopped asking (a prompt answered
                        // late, or pairing done from the phone's settings).
                        emitStatus("Paired — connecting…");
                        connect(wantAddress, wantName);
                    }
                } else if (state == BluetoothDevice.BOND_BONDING) {
                    Lg.i("bonding " + addr);
                    emitStatus("Pairing… confirm on the phone");
                } else {
                    // Not in the public API, but the broadcast has always carried it.
                    final int reason = i.getIntExtra("android.bluetooth.device.extra.REASON", -1);
                    Lg.w("bond state " + state + " for " + addr + " reason=" + reason);
                    // Pairing failed or was dismissed (bike off, prompt ignored).
                    // Nothing else would ever notice.
                    if (state == BluetoothDevice.BOND_NONE && pendingBondAddress != null
                            && pendingBondAddress.equalsIgnoreCase(addr)) {
                        pendingBondAddress = null;
                        h.removeCallbacks(bondTimeoutTask);
                        final boolean cancelled = reason == UNBOND_REASON_AUTH_CANCELED;
                        h.post(() -> pairingFailed(
                                cancelled ? "pairing cancelled" : "pairing did not complete",
                                cancelled));
                    }
                }
            }
        };
        IntentFilter bf = new IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                // Exported on purpose. The pairing broadcast comes from the
                // Bluetooth app, which is not the system user, and a receiver
                // that is not exported never sees it: pairing would finish and
                // the app would go on waiting. Only the system may send this
                // action, so nothing else can reach the receiver through it.
                this.ctx.registerReceiver(bondReceiver, bf, Context.RECEIVER_EXPORTED);
            } else {
                this.ctx.registerReceiver(bondReceiver, bf);
            }
        } catch (Exception e) {
            Lg.w("bond receiver registration failed: " + e);
        }

        adapterReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                if (!BluetoothAdapter.ACTION_STATE_CHANGED.equals(i.getAction())) {
                    return;
                }
                final int state = i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1);
                h.post(() -> onAdapterState(state));
            }
        };
        try {
            IntentFilter af = new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED);
            if (Build.VERSION.SDK_INT >= 33) {
                this.ctx.registerReceiver(adapterReceiver, af, Context.RECEIVER_NOT_EXPORTED);
            } else {
                this.ctx.registerReceiver(adapterReceiver, af);
            }
        } catch (Exception e) {
            Lg.w("adapter receiver registration failed: " + e);
        }

        watchAlarmReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                h.post(watchTimerTask);
            }
        };
        try {
            IntentFilter wf = new IntentFilter(ACTION_WATCH_TIMER);
            if (Build.VERSION.SDK_INT >= 33) {
                this.ctx.registerReceiver(watchAlarmReceiver, wf, Context.RECEIVER_NOT_EXPORTED);
            } else {
                this.ctx.registerReceiver(watchAlarmReceiver, wf);
            }
        } catch (Exception e) {
            Lg.w("watch timer registration failed: " + e);
        }
    }

    /** Phone Bluetooth switched off or on. Runs on the link thread. */
    private void onAdapterState(int state) {
        if (state == BluetoothAdapter.STATE_TURNING_OFF || state == BluetoothAdapter.STATE_OFF) {
            if (wantConnection || watching || (gaveUp && !pairingStopped)) {
                resumeWhenBluetoothOn = true;
            }
            if (state == BluetoothAdapter.STATE_OFF) {
                boolean was = connected || ready;
                h.removeCallbacks(reconnectTask);
                h.removeCallbacks(connectSettleTask);
                h.removeCallbacks(bondTimeoutTask);
                pendingBondAddress = null;
                // The scan died with the adapter; just forget it.
                watching = false;
                cancelWatchTimer();
                scanning = false;
                closeGatt();
                Lg.w("bluetooth is off");
                if (was) {
                    emitConn(false, wantAddress, wantName);
                }
                emitStatus("Bluetooth is off");
            }
        } else if (state == BluetoothAdapter.STATE_ON) {
            Lg.i("bluetooth is on");
            if (resumeWhenBluetoothOn && wantAddress != null) {
                resumeWhenBluetoothOn = false;
                connect(wantAddress, wantName);
            } else {
                emitStatus("Bluetooth is on");
            }
        }
    }

    void addListener(Listener l) {
        synchronized (listeners) {
            if (!listeners.contains(l)) {
                listeners.add(l);
            }
        }
    }

    void removeListener(Listener l) {
        synchronized (listeners) {
            listeners.remove(l);
        }
    }

    String getAddress() {
        return wantAddress;
    }

    String getName() {
        return wantName;
    }

    boolean isConnected() {
        return connected;
    }

    boolean isReady() {
        return ready;
    }

    boolean isScanning() {
        return scanning;
    }

    /** Link signal in dBm (e.g. -62), or 0 while unknown / not connected. */
    int rssi() {
        return ready ? rssi : 0;
    }

    /** When the link became ready (System.currentTimeMillis), or 0 if it is not. */
    long readySince() {
        return ready ? readySinceMs : 0L;
    }

    /** Whether this cluster exposes the SMS/WhatsApp alert characteristic. */
    boolean hasAlerts() {
        return alertChar != null;
    }

    /** True when auto-reconnect gave up and is waiting for a manual Connect. */
    boolean hasGivenUp() {
        return gaveUp;
    }

    /** True when it stopped because pairing with the bike did not go through. */
    boolean needsPairing() {
        return gaveUp && pairingStopped;
    }

    /** False when the connected device turned out not to be a cluster. */
    boolean hasNavigation() {
        return tbtChar != null;
    }

    /** True while a connection is wanted: connected, connecting, or between retries. */
    boolean wantsConnection() {
        return wantConnection;
    }

    /** True while the background scan is waiting for the bike to power on. */
    boolean isWatching() {
        return watching;
    }

    boolean isBluetoothOn() {
        try {
            return adapter != null && adapter.isEnabled();
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Something suggests the rider is about to ride (navigation started, the app
     * was opened): if the link is parked in "gave up" or "watching", try the
     * saved bike again now. A manual Disconnect is respected.
     */
    void nudge(String why) {
        if (h == null || wantAddress == null || connected || ready) {
            return;
        }
        if (!gaveUp && !watching) {
            return;
        }
        if (pairingStopped) {
            // Pairing puts a prompt on the screen. Only Connect asks for that.
            return;
        }
        Lg.i("reconnect nudge: " + why);
        connect(wantAddress, wantName);
    }

    /** Screen came on: make sure the watch scan is a fresh, full-rate one. */
    void refreshWatch() {
        if (h == null) {
            return;
        }
        h.post(() -> {
            if (!watching
                    || SystemClock.elapsedRealtime() - watchStartedMs < WATCH_MIN_RESTART_GAP_MS) {
                return;
            }
            stopWatch();
            startWatch("screen on");
        });
    }

    private void emitDevice(final String name, final String addr, final int rssi) {
        List<Listener> ls;
        synchronized (listeners) {
            ls = new ArrayList<>(listeners);
        }
        for (Listener l : ls) {
            l.onDevice(name, addr, rssi);
        }
    }

    private void emitConn(final boolean c, final String addr, final String name) {
        List<Listener> ls;
        synchronized (listeners) {
            ls = new ArrayList<>(listeners);
        }
        for (Listener l : ls) {
            l.onConnection(c, addr, name);
        }
    }

    private void emitStatus(final String s) {
        List<Listener> ls;
        synchronized (listeners) {
            ls = new ArrayList<>(listeners);
        }
        for (Listener l : ls) {
            l.onStatus(s);
        }
    }

    // ---------------------------------------------------------------- scanning

    @SuppressLint("MissingPermission")
    void startScan() {
        if (adapter == null) {
            Lg.w("no bluetooth adapter");
            return;
        }
        if (!adapter.isEnabled()) {
            Lg.w("bluetooth disabled");
            emitStatus("Bluetooth is off");
            return;
        }
        scanner = adapter.getBluetoothLeScanner();
        if (scanner == null || scanning) {
            return;
        }
        scanning = true;
        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build();
        try {
            scanner.startScan(null, settings, scanCb);
            emitStatus("Scanning…");
            Lg.i("scan started");
        } catch (Exception e) {
            scanning = false;
            Lg.w("scan start failed: " + e);
            emitStatus("Scan failed: " + e.getMessage());
        }
    }

    void stopScan() {
        if (scanner != null && scanning) {
            try {
                scanner.stopScan(scanCb);
            } catch (Exception ignored) {
            }
        }
        scanning = false;
        emitStatus("Scan stopped");
    }

    private final ScanCallback scanCb = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            BluetoothDevice d = result.getDevice();
            if (d == null) {
                return;
            }
            String name = null;
            try {
                name = d.getName();
            } catch (Exception ignored) {
            }
            if (name == null && result.getScanRecord() != null) {
                name = result.getScanRecord().getDeviceName();
            }
            emitDevice(name, d.getAddress(), result.getRssi());
        }

        @Override
        public void onScanFailed(int errorCode) {
            scanning = false;
            Lg.w("scan failed code=" + errorCode);
            emitStatus("Scan failed code " + errorCode);
        }
    };

    // -------------------------------------------------------------- connection

    /** The rider (or something acting for them) wants the bike: start afresh. */
    void connect(String address, String name) {
        beginConnect(address, name, false);
    }

    private void beginConnect(String address, String name, final boolean fromWatch) {
        init(ctx);
        wantConnection = true;
        gaveUp = false;
        wantAddress = address;
        wantName = name;
        reconnectAttempt = 0;
        h.removeCallbacks(reconnectTask);
        h.removeCallbacks(connectSettleTask);
        h.removeCallbacks(bondTimeoutTask);
        Lg.i("connect requested " + address + " (" + name + ")"
                + (fromWatch ? " by the watch" : ""));
        pairingStopped = false;
        h.post(() -> {
            cycleFromWatch = fromWatch;
            pairFailures = 0;
            if (!fromWatch) {
                watchMisses = 0;
            }
            cancelWatchTimer();
            stopWatch();
            doConnect();
        });
    }

    void disconnect() {
        wantConnection = false;
        gaveUp = false;
        h.removeCallbacks(reconnectTask);
        h.removeCallbacks(connectSettleTask);
        h.removeCallbacks(bondTimeoutTask);
        pendingBondAddress = null;
        resumeWhenBluetoothOn = false;
        h.post(() -> {
            cancelWatchTimer();
            stopWatch();
            watchMisses = 0;
            cycleFromWatch = false;
            closeGatt();
            emitConn(false, wantAddress, wantName);
            emitStatus("Disconnected");
        });
    }

    private void doConnect() {
        if (adapter == null || wantAddress == null) {
            return;
        }
        // Always release the previous client first — reconnecting while an old
        // BluetoothGatt is still open makes the stack reject the new one.
        boolean hadGatt = gatt != null;
        closeGatt();
        if (hadGatt) {
            h.removeCallbacks(connectSettleTask);
            h.postDelayed(connectSettleTask, 250);
        } else {
            connectNow();
        }
    }

    private void connectNow() {
        if (!wantConnection || adapter == null || wantAddress == null) {
            return;
        }
        if (!isBluetoothOn()) {
            // No point burning the retry budget; onAdapterState picks this up.
            resumeWhenBluetoothOn = true;
            Lg.w("bluetooth is off — will connect when it is switched on");
            emitStatus("Bluetooth is off");
            return;
        }
        try {
            BluetoothDevice d = adapter.getRemoteDevice(wantAddress);
            int bond = d.getBondState();
            if (bond != BluetoothDevice.BOND_BONDED) {
                pendingBondAddress = wantAddress;
                emitStatus("Pairing with bike… confirm the prompt");
                Lg.i("bondState=" + bond + " -> createBond");
                try {
                    boolean started = d.createBond();
                    Lg.i("createBond -> " + started + " state=" + d.getBondState());
                } catch (Exception e) {
                    Lg.w("createBond failed: " + e);
                }
                h.removeCallbacks(bondTimeoutTask);
                h.postDelayed(bondTimeoutTask, BOND_TIMEOUT_MS);
                return;
            }
            pendingBondAddress = null;
            emitStatus("Connecting to " + wantAddress + "…");
            gatt = d.connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE);
            Lg.i("connectGatt -> " + (gatt != null));
            if (gatt == null) {
                // No client means no callback will ever arrive to drive a retry.
                scheduleReconnect("connectGatt returned null");
            }
        } catch (Exception e) {
            Lg.w("connectGatt failed: " + e);
            scheduleReconnect("connect exception");
        }
    }

    private void closeGatt() {
        ready = false;
        connected = false;
        tbtChar = null;
        genChar = null;
        ctlChar = null;
        missedChar = null;
        alertChar = null;
        rssi = 0;
        h.removeCallbacks(setupTimeoutTask);
        h.removeCallbacks(rssiTask);
        ctlReadPending = false;
        h.removeCallbacks(ctlPollTask);
        h.removeCallbacks(pumpTask);
        cancelWriteTimeout();
        synchronized (queue) {
            queue.clear();
            currentDone = true;
        }
        if (gatt != null) {
            try {
                gatt.disconnect();
            } catch (Exception ignored) {
            }
            try {
                gatt.close();
            } catch (Exception ignored) {
            }
            gatt = null;
        }
    }

    private void scheduleReconnect(String why) {
        scheduleReconnect(why, 0L);
    }

    private void scheduleReconnect(String why, long atLeastMs) {
        if (!wantConnection) {
            return;
        }
        reconnectAttempt++;
        if (reconnectAttempt > MAX_AUTO_RETRIES) {
            // Stop retrying on our own, which keeps a parked/off bike from
            // costing a connect attempt every 15 s. From here the watch waits
            // for the bike, and Connect retries at once.
            Lg.w("auto-connect gave up after " + reconnectAttempt + " attempts (" + why
                    + ") — tap Connect to retry");
            park("Idle — tap Connect to retry", true);
            return;
        }
        long delay = Math.max(atLeastMs, Math.min(3000L * reconnectAttempt, 15000L));
        Lg.w("reconnect in " + delay + "ms (" + why + ")");
        emitStatus("Reconnecting in " + (delay / 1000) + "s…");
        h.removeCallbacks(reconnectTask);
        h.removeCallbacks(connectSettleTask);
        h.postDelayed(reconnectTask, delay);
    }

    /** Stop trying on our own. Posts the follow-up so callers on any thread are fine. */
    private void park(final String status, final boolean thenWatch) {
        wantConnection = false;
        gaveUp = true;
        h.removeCallbacks(reconnectTask);
        h.removeCallbacks(connectSettleTask);
        h.removeCallbacks(bondTimeoutTask);
        pendingBondAddress = null;
        emitStatus(status);
        emitConn(false, wantAddress, wantName);
        h.post(() -> {
            if (!gaveUp) {
                return; // the rider tapped Connect in between
            }
            closeGatt();
            if (thenWatch) {
                watchAfterCooldown();
            }
        });
    }

    /** A pairing attempt failed. Runs on the link thread. */
    private void pairingFailed(String why, boolean cancelledByRider) {
        if (!wantConnection) {
            return;
        }
        pairFailures++;
        if (cancelledByRider || pairFailures > MAX_PAIR_RETRIES) {
            Lg.w("pairing stopped (" + why + ") — tap Connect to pair");
            pairingStopped = true;
            park("Not paired — tap Connect to pair with the bike", false);
            return;
        }
        // Not sooner: for a few seconds after a failed pairing the phone is
        // still clearing it up, and a new attempt is thrown out on the spot.
        scheduleReconnect(why, PAIR_RETRY_MIN_MS);
    }

    // ------------------------------------------------------------ wake on bike

    /** Start the watch now, or after a pause if the watch's own rounds keep failing. */
    private void watchAfterCooldown() {
        if (cycleFromWatch) {
            watchMisses++;
        }
        cycleFromWatch = false;
        long wait = WATCH_COOLDOWN_MS[Math.min(watchMisses, WATCH_COOLDOWN_MS.length - 1)];
        if (wait <= 0L) {
            startWatch("gave up");
            return;
        }
        if (!wakeEnabled()) {
            return;
        }
        watchNotBeforeMs = SystemClock.elapsedRealtime() + wait;
        Lg.i("the bike answered but would not link (" + watchMisses
                + "x) — watching again in " + (wait / 60_000L) + " min");
        armWatchTimer(wait);
    }

    /** One timer for the watch: restart it, or start it after a cool-down. */
    private void armWatchTimer(long delayMs) {
        cancelWatchTimer();
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            if (am != null) {
                if (watchAlarm == null) {
                    Intent i = new Intent(ACTION_WATCH_TIMER).setPackage(ctx.getPackageName());
                    watchAlarm = PendingIntent.getBroadcast(ctx, 0, i,
                            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                }
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                        SystemClock.elapsedRealtime() + delayMs, watchAlarm);
            }
        } catch (Exception e) {
            Lg.w("watch alarm unavailable: " + e);
        }
        // Whichever fires first does the work; the other finds nothing to do.
        h.postDelayed(watchTimerTask, delayMs);
    }

    private void cancelWatchTimer() {
        h.removeCallbacks(watchTimerTask);
        if (watchAlarm == null || ctx == null) {
            return;
        }
        try {
            AlarmManager am = (AlarmManager) ctx.getSystemService(Context.ALARM_SERVICE);
            if (am != null) {
                am.cancel(watchAlarm);
            }
        } catch (Exception ignored) {
            // nothing to cancel
        }
    }

    /** The watch timer fired, by alarm or by Handler. Runs on the link thread. */
    private final Runnable watchTimerTask = new Runnable() {
        @Override
        public void run() {
            long now = SystemClock.elapsedRealtime();
            if (watching) {
                long left = WATCH_RESTART_MS - (now - watchStartedMs);
                if (left > 5000L) {
                    // Early (the alarm and its backup both fired, or the screen
                    // restarted the scan meanwhile): wait out the rest.
                    armWatchTimer(left);
                    return;
                }
                stopWatch();
                startWatch("periodic restart");
            } else if (gaveUp && !wantConnection && !connected) {
                long left = watchNotBeforeMs - now;
                if (left > 5000L) {
                    armWatchTimer(left);
                    return;
                }
                startWatch("after the pause");
            }
        }
    };

    private boolean wakeEnabled() {
        return ctx != null && ctx.getSharedPreferences(RelayService.PREFS, Context.MODE_PRIVATE)
                .getBoolean(RelayService.K_WAKE, true);
    }

    /** Setting flipped in Advanced. */
    void setWakeEnabled(boolean on) {
        if (h == null) {
            return;
        }
        h.post(() -> {
            if (!on) {
                cancelWatchTimer();
                stopWatch();
            } else if (gaveUp && !connected && !pairingStopped) {
                watchMisses = 0;
                startWatch("switched on");
            }
        });
    }

    /** Runs on the link thread. */
    private void startWatch(String why) {
        if (watching || wantAddress == null || !wakeEnabled() || !isBluetoothOn()) {
            return;
        }
        try {
            BluetoothLeScanner sc = adapter.getBluetoothLeScanner();
            if (sc == null) {
                return;
            }
            // A filter is what lets the scan keep running with the screen off,
            // and lets the Bluetooth chip do the matching while the phone sleeps.
            List<ScanFilter> filters = Collections.singletonList(
                    new ScanFilter.Builder().setDeviceAddress(wantAddress).build());
            ScanSettings settings = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                    .build();
            sc.startScan(filters, settings, watchCb);
            watching = true;
            watchStartedMs = SystemClock.elapsedRealtime();
            armWatchTimer(WATCH_RESTART_MS);
            Lg.i("watching for " + wantAddress + " (" + why + ")");
            emitStatus("Watching for your bike — connects when it is switched on");
        } catch (Exception e) {
            watching = false;
            Lg.w("watch scan failed: " + e);
        }
    }

    /** Runs on the link thread. */
    private void stopWatch() {
        if (!watching) {
            return;
        }
        watching = false;
        try {
            BluetoothLeScanner sc = adapter == null ? null : adapter.getBluetoothLeScanner();
            if (sc != null) {
                sc.stopScan(watchCb);
            }
        } catch (Exception ignored) {
            // Bluetooth may already be off
        }
    }

    private final ScanCallback watchCb = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            h.post(() -> {
                if (!watching) {
                    return; // a late result from a scan we already stopped
                }
                Lg.i("bike is on (rssi " + (result == null ? "?" : result.getRssi())
                        + ") -> connecting");
                cancelWatchTimer();
                stopWatch();
                if (wantAddress != null) {
                    beginConnect(wantAddress, wantName, true);
                }
            });
        }

        @Override
        public void onScanFailed(int errorCode) {
            h.post(() -> {
                watching = false;
                cancelWatchTimer();
                Lg.w("watch scan failed code=" + errorCode);
            });
        }
    };

    private final BluetoothGattCallback cb = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            if (g != gatt) {
                Lg.w("stale gatt callback ignored status=" + status + " newState=" + newState);
                return;
            }
            Lg.i("onConnectionStateChange status=" + status + " newState=" + newState);
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                connected = true;
                emitConn(true, wantAddress, wantName);
                emitStatus("Connected — discovering services…");
                h.removeCallbacks(setupTimeoutTask);
                h.postDelayed(setupTimeoutTask, SETUP_TIMEOUT_MS);
                if (Build.VERSION.SDK_INT >= 35) {
                    try {
                        g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED);
                        h.postDelayed(g::discoverServices, 350);
                    } catch (Exception e) {
                        g.discoverServices();
                    }
                } else {
                    g.discoverServices();
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                boolean was = connected;
                connected = false;
                ready = false;
                tbtChar = null;
                genChar = null;
                ctlChar = null;
                missedChar = null;
                alertChar = null;
                rssi = 0;
                h.removeCallbacks(rssiTask);
                ctlReadPending = false;
                h.removeCallbacks(ctlPollTask);
                cancelWriteTimeout();
                synchronized (queue) {
                    queue.clear();
                    currentDone = true;
                }
                if (was) {
                    emitConn(false, wantAddress, wantName);
                }
                // Release this client before any retry, then wait a beat so the
                // stack can settle before we create the next one.
                closeGatt();
                if (wantConnection) {
                    scheduleReconnect("gatt drop status=" + status);
                } else {
                    emitStatus("Disconnected");
                }
            }
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            if (g != gatt) {
                return;
            }
            Lg.i("onServicesDiscovered status=" + status);
            if (status != 0) {
                // No services means no link worth keeping; start over.
                h.post(() -> {
                    if (g != gatt || !wantConnection) {
                        return;
                    }
                    closeGatt();
                    emitConn(false, wantAddress, wantName);
                    scheduleReconnect("service discovery failed status=" + status);
                });
                return;
            }
            listServices(g);
            tbtChar = find(g, U_TBT);
            genChar = find(g, U_GEN);
            ctlChar = find(g, U_CTL);
            missedChar = find(g, U_MISSED);
            alertChar = find(g, U_ALERT);
            Lg.i("chars tbt=" + (tbtChar != null) + " gen=" + (genChar != null)
                    + " ctl=" + (ctlChar != null)
                    + " missed=" + (missedChar != null)
                    + " alert=" + (alertChar != null));
            enableControl(g);
            try {
                boolean r = g.requestMtu(256);
                Lg.i("requestMtu(256) -> " + r);
            } catch (Exception e) {
                Lg.w("requestMtu failed: " + e);
            }
            h.postDelayed(() -> {
                if (connected && !ready) {
                    Lg.w("MTU callback missing — enabling writes anyway");
                    onReady("mtu-fallback");
                }
            }, 2500);
        }

        @Override
        public void onMtuChanged(BluetoothGatt g, int mtu, int status) {
            if (g != gatt) {
                return;
            }
            Lg.i("onMtuChanged mtu=" + mtu + " status=" + status);
            if (status == 0) {
                ClusterLink.this.mtu = mtu;
            }
            if (status == 0) {
                onReady("mtu=" + mtu);
            }
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            if (g != gatt) {
                return;
            }
            Lg.i("onDescriptorWrite status=" + status);
        }

        @Override
        public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            if (g != gatt) {
                return;
            }
            ctlReadPending = false;
            pump(); // a write that waited for this read can go
            if (status == 0 && c != null && c.getUuid().equals(U_CTL)) {
                Controls.process(c.getValue());
            } else if (status != 0) {
                Lg.w("onCharacteristicRead status=" + status + " uuid="
                        + (c == null ? "?" : c.getUuid()));
            }
        }

        @Override
        public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic c,
                                         byte[] value, int status) {
            if (g != gatt) {
                return;
            }
            ctlReadPending = false;
            pump(); // a write that waited for this read can go
            if (status == 0 && c != null && c.getUuid().equals(U_CTL)) {
                Controls.process(value);
            } else if (status != 0) {
                Lg.w("onCharacteristicRead status=" + status + " uuid="
                        + (c == null ? "?" : c.getUuid()));
            }
        }

        @Override
        public void onReadRemoteRssi(BluetoothGatt g, int value, int status) {
            if (g == gatt && status == 0) {
                rssi = value;
            }
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            if (g != gatt) {
                return;
            }
            if (status != 0) {
                Lg.w("onCharacteristicWrite status=" + status + " uuid=" + c.getUuid());
            }
            complete(currentFlight());
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            if (g != gatt) {
                return;
            }
            Lg.i("ctl notify uuid=" + c.getUuid() + " val=" + TbtFrame.hex(c.getValue()));
            if (c.getUuid().equals(U_CTL)) {
                Controls.process(c.getValue());
            }
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value) {
            if (g != gatt) {
                return;
            }
            Lg.i("ctl notify uuid=" + c.getUuid() + " val=" + TbtFrame.hex(value));
            if (c.getUuid().equals(U_CTL)) {
                Controls.process(value);
            }
        }
    };

    private void listServices(BluetoothGatt g) {
        try {
            StringBuilder all = new StringBuilder();
            for (android.bluetooth.BluetoothGattService s : g.getServices()) {
                StringBuilder sb = new StringBuilder("svc " + s.getUuid() + " chars:");
                for (BluetoothGattCharacteristic c : s.getCharacteristics()) {
                    sb.append("\n    ").append(c.getUuid())
                            .append(" props=0x").append(Integer.toHexString(c.getProperties()))
                            .append(' ').append(propNames(c.getProperties()));
                }
                Lg.i(sb.toString());
                all.append(sb).append('\n');
            }
            servicesDump = all.toString();
        } catch (Exception e) {
            Lg.w("listServices failed: " + e);
        }
    }

    private static String propNames(int p) {
        StringBuilder sb = new StringBuilder("[");
        if ((p & BluetoothGattCharacteristic.PROPERTY_READ) != 0) {
            sb.append("read ");
        }
        if ((p & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0) {
            sb.append("write ");
        }
        if ((p & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0) {
            sb.append("write-no-response ");
        }
        if ((p & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) {
            sb.append("notify ");
        }
        if ((p & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) {
            sb.append("indicate ");
        }
        return sb.toString().trim() + "]";
    }

    /**
     * Everything worth knowing about this bike's cluster in one paste: what it
     * exposes over Bluetooth and what the app is doing with it. This is the
     * starting point for supporting a model nobody has mapped yet.
     */
    String report() {
        StringBuilder sb = new StringBuilder();
        sb.append("Ride Relay cluster report\n");
        sb.append("bike: ").append(wantName == null ? "?" : wantName).append('\n');
        sb.append("link: ").append(ready ? "ready" : connected ? "connecting"
                : watching ? "watching" : gaveUp ? "gave up" : "down");
        if (ready) {
            sb.append(", rssi ").append(rssi).append(" dBm, mtu ").append(mtu);
        }
        sb.append('\n');
        sb.append("channels: arrows=").append(tbtChar != null)
                .append(" status=").append(genChar != null)
                .append(" keys=").append(ctlChar != null)
                .append(" missed-calls=").append(missedChar != null)
                .append(" alerts=").append(alertChar != null).append('\n');
        sb.append("status packet: ").append(
                RelayService.getGeneralMode() == GeneralPacket.MODE_V2_89 ? "v2 (89 bytes)"
                        : RelayService.getGeneralMode() == GeneralPacket.MODE_LEGACY55
                        ? "legacy (55 bytes)" : "off").append('\n');
        sb.append("keys last read: ").append(Controls.lastHex()).append('\n');
        String dump = servicesDump;
        sb.append(dump.isEmpty() ? "services: not read yet — connect to the bike first\n"
                : "services:\n" + dump);
        return sb.toString();
    }

    private BluetoothGattCharacteristic find(BluetoothGatt g, UUID uuid) {
        android.bluetooth.BluetoothGattService s = g.getService(U_SVC);
        if (s == null) {
            return null;
        }
        return s.getCharacteristic(uuid);
    }

    private void enableControl(BluetoothGatt g) {
        if (ctlChar == null) {
            return;
        }
        try {
            g.setCharacteristicNotification(ctlChar, true);
            BluetoothGattDescriptor d = ctlChar.getDescriptor(U_CCCD);
            if (d == null) {
                Lg.w("CONTROL has no CCCD");
                return;
            }
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
            } else {
                d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                g.writeDescriptor(d);
            }
        } catch (Exception e) {
            Lg.w("enableControl failed: " + e);
        }
    }

    private void onReady(String why) {
        // The cluster may have been switched off and on since the last link, in
        // which case its key counters no longer match what we remembered. Without
        // a fresh bootstrap the first sample would then look like every key was
        // pressed at once — music toggling, or a call being hung up.
        Controls.reset();
        readySinceMs = System.currentTimeMillis();
        ready = true;
        reconnectAttempt = 0;   // a healthy link resets the reconnect backoff
        gaveUp = false;
        watchMisses = 0;
        cycleFromWatch = false;
        pairFailures = 0;
        h.removeCallbacks(setupTimeoutTask);
        Lg.i("link READY (" + why + ")");
        if (tbtChar == null) {
            // Connected to something that is not laid out like a Bajaj cluster.
            // Stay connected so the cluster report can show what it does have.
            Lg.w("no navigation channel on this device — nothing will be sent");
            emitStatus("Connected, but this device has no cluster service");
        } else {
            emitStatus("Ready — cluster link up");
        }
        sendGeneralNow();
        h.removeCallbacks(ctlPollTask);
        h.postDelayed(ctlPollTask, CTL_POLL_MS);
        h.removeCallbacks(rssiTask);
        h.postDelayed(rssiTask, 1000L);
    }

    /**
     * RSSI is an HCI query, not a GATT operation, so it does not compete with
     * the write queue or the control reads.
     */
    private final Runnable rssiTask = new Runnable() {
        @Override
        public void run() {
            BluetoothGatt g = gatt;
            if (!ready || g == null) {
                return;
            }
            try {
                g.readRemoteRssi();
            } catch (Exception ignored) {
                // not fatal; the next poll tries again
            }
            h.postDelayed(this, RSSI_POLL_MS);
        }
    };

    // ------------------------------------------------------------------ writes

    private int writeType(BluetoothGattCharacteristic c) {
        int props = c.getProperties();
        boolean hasWrite = (props & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0;
        boolean hasNoResp = (props & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0;
        if (hasWrite || !hasNoResp) {
            return BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT;
        }
        return BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
    }

    private void enqueue(BluetoothGattCharacteristic c, byte[] v) {
        if (c == null || v == null) {
            return;
        }
        if (!ready) {
            Lg.w("write skipped (link not ready)");
            return;
        }
        synchronized (queue) {
            // While a write is on the air the head belongs to the radio; leave it.
            int firstFree = currentDone ? 0 : 1;
            // Arrow frames and the general packet are full snapshots, so a newer
            // one makes any older copy still waiting pointless. Letting stale
            // arrows pile up is what kept a call packet stuck behind them.
            if (c == tbtChar || c == genChar) {
                for (int i = queue.size() - 1; i >= firstFree; i--) {
                    if (queue.get(i).c == c) {
                        queue.remove(i);
                    }
                }
            }
            Wr w = new Wr(c, v, writeType(c));
            if (isNavFrame(w)) {
                queue.addLast(w);
            } else {
                // Phone state (caller, missed call) and stop frames go ahead of
                // any arrow that is still waiting, keeping their own order.
                int at = firstFree;
                while (at < queue.size() && !isNavFrame(queue.get(at))) {
                    at++;
                }
                queue.add(at, w);
            }
            while (queue.size() > 12 && queue.size() > firstFree) {
                queue.remove(firstFree);
            }
        }
        pump();
    }

    /** A live arrow frame (type bit set), as opposed to a stop frame or phone data. */
    private boolean isNavFrame(Wr w) {
        return w.c == tbtChar && w.v.length > 0 && (w.v[0] & 1) == 1;
    }

    void sendTbt(byte[] frame) {
        enqueue(tbtChar, frame);
    }

    void sendGeneral(byte[] pkt) {
        enqueue(genChar, pkt);
    }

    /** 44-byte SMS/WhatsApp alert, ALERTS_INFO characteristic. */
    void sendAlert(byte[] pkt) {
        enqueue(alertChar, pkt);
    }

    /** 63-byte missed call, MISSED_CALL characteristic. */
    void sendMissedCall(byte[] pkt) {
        enqueue(missedChar, pkt);
    }

    /** Push a general packet right now (call state changed, toggle flipped, ...). */
    void sendGeneralNow() {
        int mode = RelayService.getGeneralMode();
        if (mode == GeneralPacket.MODE_OFF || !ready) {
            return;
        }
        sendGeneral(GeneralPacket.build(mode));
    }

    private void pump() {
        h.post(pumpTask);
    }

    /**
     * Starts the next write if the radio is free. Runs on the link thread.
     *
     * GATT does one operation at a time and refuses a second. A write that
     * arrives while the key read is on the air therefore waits for the read's
     * answer; one that is refused anyway is retried a few times, 150 ms apart.
     * Only those timed retries count against a packet: other packets being
     * queued behind it pump too, and must not use up its chances.
     */
    private final Runnable pumpTask = new Runnable() {
        @Override
        public void run() {
            synchronized (queue) {
                if (!currentDone) {
                    return;
                }
                Wr w = queue.peekFirst();
                if (w == null) {
                    return;
                }
                long now = SystemClock.uptimeMillis();
                if (now < w.retryAtMs) {
                    return; // its retry is already scheduled
                }
                if (ctlReadPending) {
                    if (now - ctlReadAtMs < CTL_READ_TIMEOUT_MS) {
                        // The read's callback pumps; this is only the backstop.
                        h.removeCallbacks(this);
                        h.postDelayed(this, 50L);
                        return;
                    }
                    ctlReadPending = false;
                }
                final int seq = ++flightSeq;
                currentDone = false;
                boolean ok = doWrite(w);
                if (!ok) {
                    currentDone = true;
                    if (w.attempts < MAX_WRITE_RETRIES) {
                        w.attempts++;
                        w.retryAtMs = now + WRITE_RETRY_MS;
                        h.removeCallbacks(this);
                        h.postDelayed(this, WRITE_RETRY_MS);
                        return;
                    }
                    Lg.w("write dropped after " + (w.attempts + 1) + " attempts uuid="
                            + w.c.getUuid());
                    queue.pollFirst();
                    h.post(this);
                    return;
                }
                long timeout = w.type == BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE ? 60 : 600;
                // The fallback is tied to this write's sequence number, so a
                // late one can never complete a write that started after it.
                if (timeoutTask != null) {
                    h.removeCallbacks(timeoutTask);
                }
                timeoutTask = () -> complete(seq);
                h.postDelayed(timeoutTask, timeout);
            }
        }
    };

    private boolean doWrite(Wr w) {
        if (gatt == null) {
            return false;
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                int r = gatt.writeCharacteristic(w.c, w.v, w.type);
                if (r != 0) {
                    Lg.w("writeCharacteristic -> " + r + " uuid=" + w.c.getUuid());
                    return false;
                }
                return true;
            } else {
                w.c.setWriteType(w.type);
                w.c.setValue(w.v);
                boolean r = gatt.writeCharacteristic(w.c);
                if (!r) {
                    Lg.w("writeCharacteristic false uuid=" + w.c.getUuid());
                }
                return r;
            }
        } catch (Exception e) {
            Lg.w("writeCharacteristic exception: " + e);
            return false;
        }
    }

    /** Counts writes started. Guarded by the queue lock, like timeoutTask. */
    private int flightSeq = 0;
    private Runnable timeoutTask;

    private int currentFlight() {
        synchronized (queue) {
            return flightSeq;
        }
    }

    private void cancelWriteTimeout() {
        synchronized (queue) {
            if (timeoutTask != null) {
                h.removeCallbacks(timeoutTask);
                timeoutTask = null;
            }
        }
    }

    /** Write number {@code seq} finished (callback) or timed out. */
    private void complete(final int seq) {
        h.post(() -> {
            synchronized (queue) {
                if (currentDone || seq != flightSeq) {
                    return; // already completed, or a leftover from an older write
                }
                currentDone = true;
                if (timeoutTask != null) {
                    h.removeCallbacks(timeoutTask);
                    timeoutTask = null;
                }
                queue.pollFirst();
            }
            pump();
        });
    }

    /** Send a frame immediately, bypassing nav state (for test buttons). */
    void sendTestFrame(int maneuver, String text) {
        int icon = maneuver;
        byte[] f = TbtFrame.build(1, icon, true, 250, 4200, 12, 30, 0, text);
        Lg.i("TEST frame icon=" + icon + " " + TbtFrame.hex(f));
        sendTbt(f);
    }
}
