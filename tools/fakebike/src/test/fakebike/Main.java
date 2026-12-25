package test.fakebike;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.widget.TextView;

public final class Main extends Activity {
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        TextView t = new TextView(this);
        t.setText("FakeBike: simulated Pulsar cluster");
        setContentView(t);
        startForegroundService(new Intent(this, Svc.class));
    }
}
