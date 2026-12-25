package test.fakebike;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** adb shell am broadcast -n test.fakebike/.Rx --es cmd key --ei idx 1 */
public final class Rx extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        Bike.command(c.getApplicationContext(), i);
    }
}
