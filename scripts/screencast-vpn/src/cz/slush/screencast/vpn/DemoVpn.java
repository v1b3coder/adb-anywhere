/*
 * DemoVpn - a VPN that owns one address and nothing else.
 *
 * The pairing screencast needs a phone with a VPN up, because the app binds its
 * developer listener to the VPN address and shows "not available yet" without
 * one. A real tunnel is not needed for that: VpnService.Builder assigns the
 * address, ConnectivityManager reports a VPN transport, and the daemon binds it.
 */
package cz.slush.screencast.vpn;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Intent;
import android.net.VpnService;
import android.os.ParcelFileDescriptor;

public class DemoVpn extends VpnService {
    /** A carrier-grade NAT address, the shape a Tailscale or WireGuard peer has. */
    static final String ADDRESS = "100.88.42.7";
    private static final String CHANNEL = "vpn";

    private ParcelFileDescriptor tun;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (tun == null) {
            try {
                tun = new Builder()
                        .setSession("Homelab VPN")
                        .addAddress(ADDRESS, 32)
                        .setMtu(1400)
                        .establish();
            } catch (Exception e) {
                stopSelf();
                return START_NOT_STICKY;
            }
        }
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(
                new NotificationChannel(CHANNEL, "VPN", NotificationManager.IMPORTANCE_LOW));
        Notification notification = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle("Homelab VPN")
                .setContentText("Connected as " + ADDRESS)
                .setOngoing(true)
                .build();
        startForeground(1, notification);
        return START_STICKY;
    }
}
