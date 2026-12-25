package test.fakebike;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.os.IBinder;
import android.util.Log;

public final class Svc extends Service {
    private final BroadcastReceiver bt = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            int st = i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1);
            Log.i(Bike.TAG, "adapter state " + st);
            if (st == BluetoothAdapter.STATE_ON) {
                Bike.start(getApplicationContext());
            } else if (st == BluetoothAdapter.STATE_OFF) {
                Bike.forget();
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("b", "bike",
                NotificationManager.IMPORTANCE_LOW));
        Notification n = new Notification.Builder(this, "b")
                .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
                .setContentTitle("FakeBike running").build();
        startForeground(7, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
        registerReceiver(bt, new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
                Context.RECEIVER_EXPORTED);
        Bike.start(getApplicationContext());
    }

    @Override
    public int onStartCommand(Intent i, int flags, int id) {
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent i) {
        return null;
    }
}
