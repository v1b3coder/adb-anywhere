/*
 * Consent - the activity VpnService.prepare() needs: Android only grants the VPN
 * permission to a dialog started from an activity. The harness taps "OK" once per
 * install; after that the service can be started at any time.
 */
package cz.slush.screencast.vpn;

import android.app.Activity;
import android.content.Intent;
import android.net.VpnService;
import android.os.Bundle;

public class Consent extends Activity {
    private static final int REQUEST = 1;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Intent prepare = VpnService.prepare(this);
        if (prepare == null) {
            start();
            finish();
        } else {
            startActivityForResult(prepare, REQUEST);
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        if (request == REQUEST && result == RESULT_OK) start();
        finish();
    }

    private void start() {
        startForegroundService(new Intent(this, DemoVpn.class));
    }
}
