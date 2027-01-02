package com.xxinyyy.adblocker;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Build;

/**
 * Restores interception after reboot when it was left on
 * (desired_running). Root mode restarts the core directly; tunnel mode
 * restarts the VPN service, which still relies on the user's existing
 * VPN consent and reports an error if that consent is gone.
 */
public class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        if (intent == null || !Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) return;
        AdBlockEngine engine = AdBlockEngine.get(context);
        engine.ensureAutoUpdateScheduled();
        if (!engine.isDesiredRunning()) return;
        if (engine.isRootMode()) {
            engine.setEnabled(true);
        } else if (engine.isVpnMode()) {
            Intent service = new Intent(context, TunnelVpnService.class);
            try {
                if (Build.VERSION.SDK_INT >= 26) {
                    context.startForegroundService(service);
                } else {
                    context.startService(service);
                }
            } catch (Throwable t) {
                engine.reportVpnError("开机恢复隧道失败，请手动开启");
            }
        }
    }
}
