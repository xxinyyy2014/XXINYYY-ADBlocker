package com.xxinyyy.adblocker;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.ConnectivityManager;
import android.net.LocalSocket;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.LocalSocketAddress;
import android.net.VpnService;
import android.os.Build;
import android.os.ParcelFileDescriptor;

import java.io.File;
import java.io.FileDescriptor;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class TunnelVpnService extends VpnService {
    static final String ACTION_STOP = "com.xxinyyy.adblocker.action.STOP_TUNNEL";
    private static final String CHANNEL_ID = "adblock_tunnel";
    private static final int NOTIFICATION_ID = 1002;

    private static volatile TunnelVpnService active;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private volatile ParcelFileDescriptor tunFd;
    private volatile Process coreProcess;
    private volatile boolean starting;
    private volatile boolean intentionalStop;
    private volatile int restartAttempts;
    private AdBlockEngine engine;

    static boolean isActive() {
        return active != null;
    }

    static void restartCore() {
        final TunnelVpnService service = active;
        if (service == null || service.tunFd == null) return;
        service.io.execute(new Runnable() {
            @Override public void run() { service.restartHelper(); }
        });
    }

    @Override public void onCreate() {
        super.onCreate();
        active = this;
        engine = AdBlockEngine.get(this);
        ensureChannel();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            io.execute(new Runnable() {
                @Override public void run() { stopTunnel(true, "用户/通知停止"); }
            });
            return START_NOT_STICKY;
        }
        if (!engine.isVpnMode()) {
            stopSelf();
            return START_NOT_STICKY;
        }
        engine.setDesiredRunning(true);
        intentionalStop = false;
        startForeground(notification());
        if (tunFd != null || starting) return START_STICKY;
        starting = true;
        io.execute(new Runnable() {
            @Override public void run() { startTunnel(); }
        });
        return START_STICKY;
    }

    private void startTunnel() {
        try {
            engine.clearVpnError();
            engine.prepareVpnConfig();
            engine.resetVpnLog();
            if (tunFd != null) return;
            Builder builder = new Builder()
                    .setSession("XXINYYY ADBlocker")
                    .setMtu(1500)
                    .addAddress("198.18.0.1", 32)
                    .addRoute("0.0.0.0", 0)
                    .addAddress("fdfe:dcba:9876::1", 126)
                    .addRoute("::", 0)
                    .addDnsServer("223.5.5.5")
                    .addDnsServer("119.29.29.29")
                    .setBlocking(false);
            if (Build.VERSION.SDK_INT >= 29) builder.setMetered(false);
            // The core runs under this app's UID; it MUST bypass the
            // TUN or its own outbound traffic loops back in and the
            // whole device loses network. If exclusion fails, abort
            // instead of establishing a blackhole tunnel.
            try {
                builder.addDisallowedApplication(getPackageName());
            } catch (Throwable t) {
                engine.addRunLog("隧道启动", "无法将自身排除出 VPN，已中止以避免断网: " + shortMessage(t), "失败");
                engine.reportVpnError("隧道启动失败：无法排除自身流量");
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
                return;
            }
            // Pin the VPN to the current physical network so the
            // system routes core/app traffic correctly on OEM ROMs.
            try {
                ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
                if (cm != null) {
                    java.util.List<Network> underlying = new java.util.ArrayList<Network>();
                    Network[] networks = cm.getAllNetworks();
                    if (networks != null) {
                        for (Network n : networks) {
                            NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                            if (nc != null && !nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                                    && nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                                underlying.add(n);
                            }
                        }
                    }
                    if (!underlying.isEmpty()) {
                        builder.setUnderlyingNetworks(underlying.toArray(new Network[0]));
                    }
                    engine.addRunLog("隧道启动", "底层网络 " + underlying.size()
                            + " 个，DNS 明文 119.29.29.29/223.5.5.5，MTU 1500", "信息");
                }
            } catch (Throwable ignored) {
            }
            ParcelFileDescriptor fd = builder.establish();
            if (fd == null) {
                engine.reportVpnError("VPN 授权失败，请重试");
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
                return;
            }
            tunFd = fd;
            launchHelper();
            if (waitForController()) {
                restartAttempts = 0;
                engine.addRunLog("隧道启动", "内核控制器已响应", "成功");
            } else {
                engine.reportVpnError("隧道内核未启动，请查看日志");
                stopTunnel(false, "控制器等待超时");
            }
        } catch (Throwable t) {
            engine.reportVpnError("隧道启动失败: " + shortMessage(t));
            stopTunnel(false, "启动异常: " + shortMessage(t));
        } finally {
            starting = false;
        }
    }

    private void launchHelper() throws Exception {
        File nativeDir = new File(getApplicationInfo().nativeLibraryDir);
        File helper = new File(nativeDir, "libvpnhelper.so");
        File mihomo = new File(nativeDir, "libmihomo.so");
        File socket = new File(getFilesDir(), "vpn-tun.sock");
        if (!helper.exists() || !mihomo.exists()) {
            throw new Exception("缺少隧道内核文件");
        }
        if (socket.exists() && !socket.delete()) {
            // best effort; the helper removes it before binding
        }
        ProcessBuilder pb = new ProcessBuilder(
                helper.getAbsolutePath(),
                socket.getAbsolutePath(),
                mihomo.getAbsolutePath(),
                getFilesDir().getAbsolutePath(),
                engine.vpnConfigFile().getAbsolutePath());
        pb.redirectErrorStream(true);
        pb.redirectOutput(ProcessBuilder.Redirect.appendTo(engine.coreLogFile()));
        Process process = pb.start();
        coreProcess = process;

        LocalSocket client = new LocalSocket();
        boolean connected = false;
        for (int i = 0; i < 100; i++) {
            try {
                client.connect(new LocalSocketAddress(socket.getAbsolutePath(), LocalSocketAddress.Namespace.FILESYSTEM));
                connected = true;
                break;
            } catch (Throwable ignored) {
                if (!process.isAlive()) break;
                Thread.sleep(30);
            }
        }
        if (!connected) {
            throw new Exception("隧道 fd 通道连接失败");
        }
        try {
            client.setSoTimeout(4000);
            client.setFileDescriptorsForSend(new FileDescriptor[]{tunFd.getFileDescriptor()});
            OutputStream out = client.getOutputStream();
            out.write(1);
            out.flush();
            InputStream in = client.getInputStream();
            int ack = in.read();
            if (ack < 0) throw new Exception("隧道 fd 传递失败");
        } finally {
            try { client.close(); } catch (Throwable ignored) {
            }
        }
        watchCoreProcess(process);
    }

    /**
     * If the helper/mihomo process dies while the TUN interface is up,
     * traffic would be blackholed. Restart it with backoff; after repeated
     * failures tear the tunnel down so the network works again.
     */
    private void watchCoreProcess(final Process process) {
        Thread watcher = new Thread(new Runnable() {
            @Override public void run() {
                try { process.waitFor(); } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (intentionalStop || coreProcess != process || tunFd == null) return;
                engine.addRunLog("隧道内核", "核心进程异常退出，开始恢复", "失败");
                io.execute(new Runnable() {
                    @Override public void run() { recoverCore(); }
                });
            }
        }, "vpn-core-watcher");
        watcher.setDaemon(true);
        watcher.start();
    }

    private void recoverCore() {
        if (intentionalStop || tunFd == null) return;
        for (int attempt = 1; attempt <= 3; attempt++) {
            restartAttempts = attempt;
            try { Thread.sleep(1000L << (attempt - 1)); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (intentionalStop || tunFd == null) return;
            try {
                coreProcess = null;
                launchHelper();
                if (waitForController()) {
                    restartAttempts = 0;
                    engine.clearVpnError();
                    return;
                }
            } catch (Throwable ignored) {
            }
            killCore();
        }
        restartAttempts = 0;
        engine.reportVpnError("隧道内核多次异常退出，已自动关闭以恢复网络");
        stopTunnel(false, "核心多次异常退出恢复失败");
    }

    private boolean waitForController() {
        // Probe actively every 300ms for up to 15s. Reading only the
        // cached running flag was the bug: the engine monitor checks
        // every 15s while idle, so a healthy core could be declared
        // dead and killed ~9s after start.
        for (int i = 0; i < 50; i++) {
            if (tunFd == null) return false;
            if (engine.probeController()) return true;
            Process process = coreProcess;
            if (process != null && !process.isAlive()) {
                engine.addRunLog("隧道内核", "等待控制器期间核心进程已退出", "失败");
                return false;
            }
            try { Thread.sleep(300); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return engine.probeController();
            }
        }
        engine.addRunLog("隧道内核", "15秒内控制器无响应，核心进程存活="
                + (coreProcess != null && coreProcess.isAlive()), "失败");
        return engine.probeController();
    }

    private void restartHelper() {
        if (tunFd == null) return;
        try {
            killCore();
            launchHelper();
            if (!waitForController()) {
                engine.reportVpnError("隧道内核未启动，请查看日志");
                stopTunnel(false, "重启后控制器等待超时");
            }
        } catch (Throwable t) {
            engine.reportVpnError("隧道重启失败: " + shortMessage(t));
            stopTunnel(false, "重启异常: " + shortMessage(t));
        }
    }

    private void killCore() {
        Process process = coreProcess;
        // Detach first so the watcher treats this exit as intentional.
        coreProcess = null;
        if (process == null) return;
        try { process.destroy(); } catch (Throwable ignored) {
        }
        try {
            for (int i = 0; i < 20 && process.isAlive(); i++) Thread.sleep(50);
            if (process.isAlive()) process.destroyForcibly();
        } catch (Throwable ignored) {
        }
    }

    private void stopTunnel(boolean userInitiated, String reason) {
        engine.addRunLog("隧道停止", reason + (userInitiated ? "（用户）" : ""), "信息");
        intentionalStop = true;
        if (userInitiated) engine.setDesiredRunning(false);
        killCore();
        ParcelFileDescriptor fd = tunFd;
        tunFd = null;
        if (fd != null) {
            try { fd.close(); } catch (Throwable ignored) {
            }
        }
        try { stopForeground(STOP_FOREGROUND_REMOVE); } catch (Throwable ignored) {
        }
        stopSelf();
    }

    @Override public void onRevoke() {
        engine.reportVpnError("VPN 权限已被系统撤销");
        io.execute(new Runnable() {
            @Override public void run() { stopTunnel(false, "系统撤销VPN权限"); }
        });
        super.onRevoke();
    }

    @Override public void onDestroy() {
        try { engine.addRunLog("隧道停止", "服务 onDestroy", "信息"); } catch (Throwable ignored) {}
        if (active == this) active = null;
        intentionalStop = true;
        killCore();
        ParcelFileDescriptor fd = tunFd;
        tunFd = null;
        if (fd != null) {
            try { fd.close(); } catch (Throwable ignored) {
            }
        }
        io.shutdownNow();
        super.onDestroy();
    }

    private void ensureChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                    "隧道模式", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("XXINYYY ADBlocker 隧道模式运行中");
            channel.setShowBadge(false);
            nm.createNotificationChannel(channel);
        }
    }

    private Notification notification() {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("XXINYYY ADBlocker")
                .setContentText("隧道模式运行中")
                .setContentIntent(pi)
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setShowWhen(false);
        Intent stop = new Intent(this, TunnelVpnService.class);
        stop.setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        builder.addAction(0, "停止", stopPi);
        return builder.build();
    }

    private void startForeground(Notification notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private String shortMessage(Throwable t) {
        String s = t == null ? "" : String.valueOf(t.getMessage());
        if (s.length() > 120) s = s.substring(0, 120);
        return s.isEmpty() ? String.valueOf(t) : s;
    }
}
