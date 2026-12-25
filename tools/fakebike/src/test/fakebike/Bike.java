package test.fakebike;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.content.Context;
import android.content.Intent;
import android.os.ParcelUuid;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.UUID;

/** A GATT server with the cluster's layout that logs everything written to it. */
@SuppressLint("MissingPermission")
final class Bike {
    static final String TAG = "FakeBike";
    private static final String BASE = "676e-6972-6565-6e69-676e4543544f";

    private static BluetoothGattServer server;
    private static BluetoothLeAdvertiser adv;
    private static final ArrayDeque<BluetoothGattService> pending = new ArrayDeque<>();
    /** Control characteristic as the cluster would hold it. */
    private static final byte[] ctl = new byte[20];
    private static final ByteArrayOutputStream prepared = new ByteArrayOutputStream();
    private static UUID preparedFor;
    private static int reads;
    private static boolean advertising;

    private Bike() {
    }

    private static UUID u(String head) {
        return UUID.fromString(head + BASE);
    }

    private static BluetoothGattCharacteristic wr(String head) {
        return new BluetoothGattCharacteristic(u(head),
                BluetoothGattCharacteristic.PROPERTY_WRITE,
                BluetoothGattCharacteristic.PERMISSION_WRITE);
    }

    private static BluetoothGattCharacteristic rd(String head) {
        return new BluetoothGattCharacteristic(u(head),
                BluetoothGattCharacteristic.PROPERTY_READ,
                BluetoothGattCharacteristic.PERMISSION_READ);
    }

    static synchronized void forget() {
        server = null;
        adv = null;
        advertising = false;
        pending.clear();
    }

    static synchronized void start(Context c) {
        BluetoothManager bm = c.getSystemService(BluetoothManager.class);
        BluetoothAdapter a = bm.getAdapter();
        if (a == null || !a.isEnabled()) {
            Log.w(TAG, "bluetooth off, not starting");
            return;
        }
        if (server != null) {
            Log.i(TAG, "already running");
            return;
        }
        try {
            a.setName("PULSAR N250 SIM");
        } catch (Exception e) {
            Log.w(TAG, "setName: " + e);
        }
        server = bm.openGattServer(c, CB);
        if (server == null) {
            Log.w(TAG, "openGattServer returned null");
            return;
        }
        BluetoothGattService main = new BluetoothGattService(u("0010"),
                BluetoothGattService.SERVICE_TYPE_PRIMARY);
        main.addCharacteristic(wr("0110"));
        main.addCharacteristic(wr("0210"));
        main.addCharacteristic(wr("0310"));
        main.addCharacteristic(wr("0410"));
        main.addCharacteristic(wr("0510"));
        main.addCharacteristic(rd("0a10"));
        BluetoothGattService second = new BluetoothGattService(u("0020"),
                BluetoothGattService.SERVICE_TYPE_PRIMARY);
        second.addCharacteristic(wr("1020"));
        second.addCharacteristic(rd("1120"));
        pending.clear();
        pending.add(second);
        server.addService(main);
        adv = a.getBluetoothLeAdvertiser();
        Log.i(TAG, "gatt server opened, name=" + a.getName());
    }

    private static synchronized void advertise() {
        if (adv == null || advertising) {
            return;
        }
        AdvertiseSettings s = new AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_HIGH)
                .setConnectable(true).setTimeout(0).build();
        AdvertiseData ad = new AdvertiseData.Builder()
                .addServiceUuid(new ParcelUuid(u("0010"))).build();
        AdvertiseData sr = new AdvertiseData.Builder().setIncludeDeviceName(true).build();
        adv.startAdvertising(s, ad, sr, ADV);
    }

    private static synchronized void stopAdvertising() {
        if (adv != null && advertising) {
            try {
                adv.stopAdvertising(ADV);
            } catch (Exception e) {
                Log.w(TAG, "stopAdvertising: " + e);
            }
        }
        advertising = false;
        Log.i(TAG, "advertising stopped");
    }

    private static final AdvertiseCallback ADV = new AdvertiseCallback() {
        @Override
        public void onStartSuccess(AdvertiseSettings s) {
            advertising = true;
            Log.i(TAG, "advertising");
        }

        @Override
        public void onStartFailure(int code) {
            advertising = false;
            Log.w(TAG, "advertise failed " + code);
        }
    };

    static synchronized void command(Context c, Intent i) {
        String cmd = i.getStringExtra("cmd");
        if (cmd == null) {
            return;
        }
        switch (cmd) {
            case "key": {
                int idx = i.getIntExtra("idx", -1);
                if (idx > 0 && idx < ctl.length) {
                    ctl[idx]++;
                    Log.i(TAG, "KEY byte " + idx + " -> " + (ctl[idx] & 0xFF));
                }
                break;
            }
            case "vol": {
                int v = i.getIntExtra("v", 0) & 0x0F;
                ctl[0] = (byte) ((ctl[0] & ~0x1E) | (v << 1));
                Log.i(TAG, "VOL " + v);
                break;
            }
            case "set": {
                int idx = i.getIntExtra("idx", -1);
                if (idx >= 0 && idx < ctl.length) {
                    ctl[idx] = (byte) i.getIntExtra("v", 0);
                    Log.i(TAG, "SET byte " + idx + " = " + (ctl[idx] & 0xFF));
                }
                break;
            }
            case "advoff":
                stopAdvertising();
                break;
            case "advon":
                advertise();
                break;
            case "start":
                start(c);
                break;
            default:
                Log.w(TAG, "unknown cmd " + cmd);
        }
    }

    private static String shortId(UUID id) {
        return id.toString().substring(0, 4);
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) {
            sb.append(String.format("%02x", x & 0xFF));
        }
        return sb.toString();
    }

    /** Printable part of a packet, to make names easy to spot in the log. */
    private static String ascii(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) {
            int v = x & 0xFF;
            sb.append(v >= 32 && v < 127 ? (char) v : '.');
        }
        return sb.toString().replaceAll("\\.{2,}", "~");
    }

    private static final BluetoothGattServerCallback CB = new BluetoothGattServerCallback() {
        @Override
        public void onServiceAdded(int status, BluetoothGattService service) {
            Log.i(TAG, "service added " + shortId(service.getUuid()) + " status=" + status);
            synchronized (Bike.class) {
                BluetoothGattService next = pending.poll();
                if (next != null && server != null) {
                    server.addService(next);
                    return;
                }
            }
            advertise();
        }

        @Override
        public void onConnectionStateChange(BluetoothDevice d, int status, int newState) {
            Log.i(TAG, "LINK " + (newState == BluetoothProfile.STATE_CONNECTED ? "up" : "down")
                    + " status=" + status + " peer=" + d.getAddress());
            reads = 0;
            if (newState != BluetoothProfile.STATE_CONNECTED) {
                // A real cluster advertises again as soon as the phone is gone;
                // Android's advertiser does not come back by itself.
                new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> {
                    stopAdvertising();
                    advertise();
                }, 500);
            }
        }

        @Override
        public void onMtuChanged(BluetoothDevice d, int mtu) {
            Log.i(TAG, "MTU " + mtu);
        }

        @Override
        public void onCharacteristicReadRequest(BluetoothDevice d, int requestId, int offset,
                                                BluetoothGattCharacteristic ch) {
            byte[] v;
            synchronized (Bike.class) {
                v = shortId(ch.getUuid()).equals("0a10") ? ctl.clone() : new byte[] {0};
                reads++;
                if (reads == 1 || reads % 50 == 0) {
                    Log.i(TAG, "READ " + shortId(ch.getUuid()) + " #" + reads);
                }
            }
            if (offset > v.length) {
                server.sendResponse(d, requestId, BluetoothGatt.GATT_INVALID_OFFSET, offset, null);
                return;
            }
            server.sendResponse(d, requestId, BluetoothGatt.GATT_SUCCESS, offset,
                    Arrays.copyOfRange(v, offset, v.length));
        }

        @Override
        public void onCharacteristicWriteRequest(BluetoothDevice d, int requestId,
                                                 BluetoothGattCharacteristic ch, boolean prep,
                                                 boolean responseNeeded, int offset, byte[] value) {
            if (prep) {
                synchronized (Bike.class) {
                    if (offset == 0) {
                        prepared.reset();
                    }
                    preparedFor = ch.getUuid();
                    prepared.write(value, 0, value.length);
                }
            } else {
                Log.i(TAG, "W " + shortId(ch.getUuid()) + " len=" + value.length + " "
                        + hex(value) + " |" + ascii(value) + "|");
            }
            if (responseNeeded) {
                server.sendResponse(d, requestId, BluetoothGatt.GATT_SUCCESS, offset, value);
            }
        }

        @Override
        public void onExecuteWrite(BluetoothDevice d, int requestId, boolean execute) {
            synchronized (Bike.class) {
                if (execute && preparedFor != null) {
                    byte[] v = prepared.toByteArray();
                    Log.i(TAG, "W " + shortId(preparedFor) + " len=" + v.length + " "
                            + hex(v) + " |" + ascii(v) + "| (long write)");
                }
                prepared.reset();
                preparedFor = null;
            }
            server.sendResponse(d, requestId, BluetoothGatt.GATT_SUCCESS, 0, null);
        }
    };
}
