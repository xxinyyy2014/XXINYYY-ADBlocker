package com.xxinyyy.adblocker;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.res.Configuration;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

class AdBlockEngine {
    static final String RUNTIME = "/data/adb/dsh_adblock";
    private static final String BIN = RUNTIME + "/bin/mihomo";
    private static final String PID_FILE = RUNTIME + "/run/core.pid";
    // Pre-2.0.0 builds used a hardcoded controller secret. It is kept only
    // so a legacy core left running by an old version can still be stopped;
    // new configs always use a per-install random secret (controllerSecret()).
    private static final String LEGACY_SECRET = "dsh-adblock-2027";
    private static final Pattern IFACE_PATTERN = Pattern.compile("^[A-Za-z0-9_.-]{1,32}$");
    private static final String CONTROLLER = "http://127.0.0.1:19090/version";
    private static final String ASSET_BINARY = "mihomo.bin";
    private static final int AUTO_UPDATE_JOB_ID = 420001;
    private static final String OUTCOME_UPDATED = "updated";
    private static final String OUTCOME_LATEST = "latest";
    private static final String OUTCOME_FAILED = "failed";

    private static final String[] AWA_URLS = {
        "https://raw.githubusercontent.com/TG-Twilight/AWAvenue-Ads-Rule/main/Filters/AWAvenue-Ads-Rule-Clash-Classical.yaml",
        "https://gcore.jsdelivr.net/gh/TG-Twilight/AWAvenue-Ads-Rule@main/Filters/AWAvenue-Ads-Rule-Clash-Classical.yaml",
        "https://cdn.jsdelivr.net/gh/TG-Twilight/AWAvenue-Ads-Rule@main/Filters/AWAvenue-Ads-Rule-Clash-Classical.yaml",
        "https://fastly.jsdelivr.net/gh/TG-Twilight/AWAvenue-Ads-Rule@main/Filters/AWAvenue-Ads-Rule-Clash-Classical.yaml"
    };
    private static final String[] ANTI_URLS = {
        "https://anti-ad.net/domains.txt",
        "https://raw.githubusercontent.com/privacy-protection-tools/anti-AD/master/anti-ad-domains.txt",
        "https://cdn.jsdelivr.net/gh/privacy-protection-tools/anti-AD@master/anti-ad-domains.txt"
    };
    private static final String[] XBG_URLS = {
        "https://bufanche.com/xiaobaogao/rules/clash.txt",
        "https://bufanche.com/xiaobaogao/rules/v2ray.txt",
        // Mirror in this project's own repo (refreshed daily by
        // .github/workflows/mirror-xbg.yml) for networks where
        // bufanche.com is unreachable.
        "https://raw.githubusercontent.com/xxinyyy2014/XXINYYY-ADBlocker/main/rules-mirror/xbg-clash.txt",
        "https://cdn.jsdelivr.net/gh/xxinyyy2014/XXINYYY-ADBlocker@main/rules-mirror/xbg-clash.txt"
    };

    static class RuleInfo {
        String id;
        String name;
        String version = "";
        String updated = "";
        String fetched = "";
        String status = "ok";
        String error = "";
        String lastUrl = "";
        int count = 0;
        File file;
    }

    private final Context context;
    private final File files;
    private final File rulesDir;
    private final File logFile;
    private final File configFile;
    private final File vpnConfigFile;
    private final File coreFile;
    private final SharedPreferences prefs;
    private final StatsStore stats;
    private final ExecutorService actions = Executors.newSingleThreadExecutor();
    // Rule updates run on their own daemon threads, never on the
    // actions queue that handles the on/off switch: a dead rule source
    // must not block toggling or startup for minutes.
    private final ExecutorService updateExecutor = Executors.newFixedThreadPool(3,
            new ThreadFactory() {
                @Override public Thread newThread(Runnable r) {
                    Thread th = new Thread(r, "rule-update");
                    th.setDaemon(true);
                    return th;
                }
            });
    private volatile int updateGeneration;
    private volatile boolean updateCancelRequested;
    private final ScheduledExecutorService monitor = Executors.newSingleThreadScheduledExecutor();
    private final List<RuleInfo> rules = new ArrayList<RuleInfo>();
    private final Pattern logPattern = Pattern.compile("time=\"([^\"]+)\".*--> ([^ ]+):[0-9]+ match ([^ ]+) using REJECT");
    private final SimpleDateFormat displayFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA);

    private volatile boolean running;
    private volatile boolean busy;
    private volatile boolean updating;
    private volatile String busyText = "";
    private volatile String error = "";
    private volatile String coreVersion = "";
    private volatile boolean initialized;
    private volatile boolean shutDown;
    private volatile long lastCollected;
    private volatile boolean vpnStopQueued;
    private volatile boolean ifaceRestartQueued;
    private volatile String rootIface = "";
    private volatile boolean wasRunning;
    private volatile boolean rootRecoveryQueued;
    private volatile int rootRecoveryAttempts;
    // Watchdog state (monitor thread): consecutive controller health
    // failures while the root core should be running. Recovery requires
    // several failures spanning >=10s plus root-shell confirmation that
    // the PID is actually dead — a single 700ms timeout under load must
    // never kill a healthy core (that caused device-wide断流).
    private int healthFailCount;
    private long healthFailSince;
    private long controllerUnresponsiveSince;
    // Iface-switch guard: candidate new iface seen on consecutive checks.
    private String pendingIface = "";
    private int pendingIfaceCount;
    private volatile boolean rootChecked;
    private volatile boolean rootAvailable;
    // Deduplicated merged-rule total (domains + IP-CIDR), cached in prefs
    // so state polls never re-merge 116k lines.
    private volatile int mergedTotalCount;
    private volatile List<String> mergedIpRules = java.util.Collections.emptyList();
    // Attribution for merged-provider hits, rebuilt whenever merged rules
    // are regenerated (init/update/rollback); null until first merge.
    private volatile RuleLogic.AttributionIndex attributionIndex;
    // Diagnostics for the most recent httpGet call (update thread only):
    // a short human-readable failure reason for the rule log, and whether
    // the failure looked transient (worth one retry).
    private final ThreadLocal<String> lastDownloadError = new ThreadLocal<String>();
    private final ThreadLocal<Boolean> lastDownloadTransient = new ThreadLocal<Boolean>();
    private long logOffset;
    private boolean syncing;
    private static AdBlockEngine shared;

    static synchronized AdBlockEngine get(Context context) {
        if (shared == null) shared = new AdBlockEngine(context.getApplicationContext());
        return shared;
    }

    AdBlockEngine(Context context) {
        this.context = context.getApplicationContext();
        this.files = this.context.getFilesDir();
        this.rulesDir = new File(files, "rules");
        this.logFile = new File(files, "core.log");
        this.configFile = new File(files, "config.yaml");
        this.vpnConfigFile = new File(files, "vpn-config.yaml");
        this.coreFile = new File(files, "mihomo.bin");
        this.prefs = this.context.getSharedPreferences("adblock", Context.MODE_PRIVATE);
        this.stats = new StatsStore(this.context);
        this.stats.setLogsEnabled(isStoreLogs());
        this.mergedTotalCount = prefs.getInt("merged_total_count", 0);
        this.logOffset = prefs.getLong("log_offset", 0L);
        this.lastCollected = prefs.getLong("last_collected", 0L);
        rules.add(newRule("awa", "AWAvenue", "awa.yaml"));
        rules.add(newRule("anti", "anti-AD", "anti.txt"));
        rules.add(newRule("xbg", "小报告", "xbg.txt"));
        actions.execute(new Runnable() {
            @Override public void run() { initialize(); }
        });
        final Runnable[] monitorTask = new Runnable[1];
        monitorTask[0] = new Runnable() {
            @Override public void run() {
                if (shutDown) return;
                try {
                try { syncLog(); } catch (Throwable ignored) {}
                maybeRefreshKeepAliveNotification(false);
                if (!busy) checkCore();
                // Watchdog: only after >=3 consecutive health failures
                // spanning >=10s do we even check whether the core PID
                // died. Transient controller slowness is not death.
                if (running) {
                    healthFailCount = 0;
                    healthFailSince = 0;
                    controllerUnresponsiveSince = 0;
                } else if (isRootMode() && isDesiredRunning() && wasRunning
                        && !busy && !updating && !isVpnActive()) {
                    long now = System.currentTimeMillis();
                    if (healthFailCount == 0) healthFailSince = now;
                    healthFailCount++;
                    if (healthFailCount >= 3 && now - healthFailSince >= 10000
                            && !rootRecoveryQueued) {
                        rootRecoveryQueued = true;
                        healthFailCount = 0;
                        healthFailSince = 0;
                        actions.execute(new Runnable() {
                            @Override public void run() { checkRootCoreHealth(); }
                        });
                    }
                } else if (!isDesiredRunning()) {
                    healthFailCount = 0;
                    healthFailSince = 0;
                    controllerUnresponsiveSince = 0;
                }
                wasRunning = running || wasRunning && isDesiredRunning() && isRootMode();
                if (!isVpnMode() && !busy && running && !vpnStopQueued && isVpnActive()) {
                    vpnStopQueued = true;
                    actions.execute(new Runnable() {
                        @Override public void run() {
                            vpnStopQueued = false;
                            if (running && isVpnActive() && !busy) {
                                setDesiredRunning(false);
                                stopCore();
                                if (!running) {
                                    error = "检测到其他 VPN，已自动关闭拦截";
                                    toast(error);
                                    try { stats.addLog("app", "自动关闭拦截", "检测到其他 VPN", "", "成功"); } catch (Throwable ignored) {}
                                }
                            }
                        }
                    });
                }
                if (isRootMode() && running && !busy && !updating && !ifaceRestartQueued
                        && !isVpnActive()) {
                    final String active = activeIface();
                    final String configured = rootIface;
                    if (isValidIface(active) && !configured.isEmpty()
                            && !active.equals(configured)) {
                        // Require the same new iface on 2 consecutive
                        // checks; flapping networks must not restart-loop.
                        if (active.equals(pendingIface)) pendingIfaceCount++;
                        else { pendingIface = active; pendingIfaceCount = 1; }
                    } else {
                        pendingIface = "";
                        pendingIfaceCount = 0;
                    }
                    if (pendingIfaceCount >= 2 && !rootRecoveryQueued) {
                        pendingIface = "";
                        pendingIfaceCount = 0;
                        ifaceRestartQueued = true;
                        actions.execute(new Runnable() {
                            @Override public void run() {
                                if (!isRootMode() || !running || busy || updating || isVpnActive()) {
                                    ifaceRestartQueued = false;
                                    return;
                                }
                                String now = activeIface();
                                if (now.isEmpty() || now.equals(rootIface)) {
                                    ifaceRestartQueued = false;
                                    return;
                                }
                                try {
                                    stopCoreQuiet();
                                    startCoreQuiet();
                                    if (running) {
                                        error = "";
                                        try {
                                            stats.addLog("app", "网络切换", "自动重启核心，网卡 " + now, "", "成功");
                                        } catch (Throwable ignored) {}
                                    }
                                } finally {
                                    ifaceRestartQueued = false;
                                }
                            }
                        });
                    }
                }
                } catch (Throwable ignored) {
                } finally {
                    // Fixed-delay: next pass is scheduled only after this
                    // one completes, so slow checks cannot queue up
                    // back-to-back runs. Adaptive interval preserved.
                    if (!shutDown) {
                        try {
                            monitor.schedule(monitorTask[0],
                                    (running || busy) ? 2 : 15, TimeUnit.SECONDS);
                        } catch (Throwable ignored) {}
                    }
                }
            }
        };
        monitor.schedule(monitorTask[0], 1, TimeUnit.SECONDS);
    }

    private RuleInfo newRule(String id, String name, String filename) {
        RuleInfo r = new RuleInfo();
        r.id = id; r.name = name; r.file = new File(rulesDir, filename);
        return r;
    }

    void shutdown() {
        shutDown = true;
        monitor.shutdownNow();
        actions.shutdownNow();
        updateExecutor.shutdownNow();
    }

    private String themeMode() {
        return prefs.getString("theme_mode", "auto");
    }

    String mode() {
        return prefs.getString("mode", "");
    }

    boolean isVpnMode() {
        return "vpn".equals(mode());
    }

    boolean isRootMode() {
        return "root".equals(mode());
    }

    boolean isDesiredRunning() {
        return prefs.getBoolean("desired_running", false);
    }

    void setDesiredRunning(boolean desired) {
        prefs.edit().putBoolean("desired_running", desired).apply();
    }

    /**
     * Per-install random secret for the mihomo external controller, so
     * other local apps cannot drive the core or read its connections.
     */
    private String controllerSecret() {
        String secret = prefs.getString("controller_secret", "");
        if (secret == null || secret.length() < 32 || LEGACY_SECRET.equals(secret)) {
            byte[] raw = new byte[32];
            new SecureRandom().nextBytes(raw);
            StringBuilder hex = new StringBuilder(raw.length * 2);
            for (byte b : raw) hex.append(String.format(Locale.ROOT, "%02x", b & 0xff));
            secret = hex.toString();
            prefs.edit().putString("controller_secret", secret).commit();
        }
        return secret;
    }

    private boolean isValidIface(String iface) {
        return RuleLogic.isValidOutboundIface(iface);
    }

    void addRunLog(String title, String detail, String result) {
        try { stats.addLog("app", title, detail, "", result); } catch (Throwable ignored) {}
    }

    /** True only when root shell confirms our recorded core PID is gone
     *  (or was reused by an unrelated process). */
    private boolean isCorePidDead() {
        String out = RootShell.run("D=" + RUNTIME + "; "
                + "pid=$(cat $D/run/core.pid 2>/dev/null); "
                + "if [ -n \"$pid\" ] && grep -aq \"$D/bin/mihomo\" /proc/$pid/cmdline 2>/dev/null; "
                + "then echo CORE_ALIVE; else echo CORE_DEAD; fi");
        return out.contains("CORE_DEAD");
    }

    /**
     * Watchdog confirmation step (actions thread). PID dead -> recover.
     * PID alive but controller silent -> log once and leave it alone;
     * only after 90s of silence do a full stop-then-start.
     */
    private void checkRootCoreHealth() {
        try {
            if (!isRootMode() || !isDesiredRunning() || busy || updating) {
                rootRecoveryQueued = false;
                return;
            }
            checkCore();
            if (running) {
                controllerUnresponsiveSince = 0;
                rootRecoveryQueued = false;
                return;
            }
            if (isCorePidDead()) {
                addRunLog("内核恢复", "健康检查连续失败且核心进程已退出，开始恢复", "失败");
                recoverRootCore();
                return;
            }
            long now = System.currentTimeMillis();
            if (controllerUnresponsiveSince == 0) {
                controllerUnresponsiveSince = now;
                addRunLog("内核健康", "控制器无响应但核心进程存活，暂不重启", "失败");
                rootRecoveryQueued = false;
                return;
            }
            if (now - controllerUnresponsiveSince >= 90000) {
                controllerUnresponsiveSince = 0;
                addRunLog("内核恢复", "控制器持续无响应超过90秒，完整重启核心", "失败");
                recoverRootCore();
                return;
            }
            rootRecoveryQueued = false;
        } catch (Throwable t) {
            rootRecoveryQueued = false;
        }
    }

    /** Poll the controller until the core answers or the deadline passes. */
    private boolean waitCoreRunning(int seconds) {
        for (int i = 0; i < seconds * 2; i++) {
            checkCore();
            if (running) return true;
            try { Thread.sleep(500); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return running;
            }
        }
        checkCore();
        return running;
    }

    /**
     * Root core exited while it was supposed to run. Restart it with
     * backoff; if that keeps failing, clean up routing and tell the user
     * rather than leaving traffic blackholed.
     */
    private void recoverRootCore() {
        boolean markedBusy = false;
        try {
            if (!isRootMode() || !isDesiredRunning() || busy || updating) return;
            setBusy(true, "正在恢复内核");
            markedBusy = true;
            for (int attempt = 1; attempt <= 3; attempt++) {
                rootRecoveryAttempts = attempt;
                try { Thread.sleep(1000L << (attempt - 1)); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (!isDesiredRunning()) return;
                // Full stop (waits for exit + unconditional route
                // cleanup) before probing iface / starting, so the old
                // core can never delete the new core's TUN or routes.
                stopCoreQuiet();
                startCoreQuiet();
                if (waitCoreRunning(6)) {
                    rootRecoveryAttempts = 0;
                    error = "";
                    try { stats.addLog("app", "内核恢复", "核心异常退出后已自动重启", "", "成功"); } catch (Throwable ignored) {}
                    return;
                }
            }
            stopCoreQuiet();
            setDesiredRunning(false);
            error = "内核多次异常退出，已自动关闭拦截以恢复网络";
            toast(error);
            try { stats.addLog("app", "内核恢复", error, "", "失败"); } catch (Throwable ignored) {}
        } finally {
            rootRecoveryAttempts = 0;
            rootRecoveryQueued = false;
            if (markedBusy) setBusy(false, "");
        }
    }

    boolean isRootAvailable() {
        return rootAvailable;
    }

    boolean isRootChecked() {
        return rootChecked;
    }

    void refreshRootAvailability() {
        rootAvailable = RootShell.isAvailable();
        rootChecked = true;
    }

    String setMode(String newMode) {
        if (!"vpn".equals(newMode) && !"root".equals(newMode)) return "invalid";
        String current = mode();
        if (newMode.equals(current)) return "ok";
        if ("root".equals(newMode)) {
            refreshRootAvailability();
            if (!rootAvailable) return "no_root";
        }
        if (current.isEmpty()) checkCore();
        boolean active = running || busy || TunnelVpnService.isActive();
        if (active) {
            if ("vpn".equals(newMode)) {
                // One-time import from the pre-mode versions: stop the legacy root core
                // before switching to the VPN tunnel.
                if (current.isEmpty()) {
                    if (running) {
                        refreshRootAvailability();
                        if (rootAvailable) {
                            try {
                                RootShell.run(stopScript());
                                Thread.sleep(300);
                                running = false;
                                rootIface = "";
                            } catch (Throwable ignored) {
                            }
                        } else if (!stopLegacyCoreRootless()) {
                            return "legacy";
                        }
                    }
                } else {
                    return "running";
                }
            } else if (!current.isEmpty() || TunnelVpnService.isActive()) {
                return "running";
            }
        }
        if ("vpn".equals(newMode)) {
            // A failed root core can leave table-2022 routes / mihomo0
            // behind even though nothing is "running"; that stale state
            // then breaks the tunnel too. Clean our own root state
            // before switching (no-op when root is unavailable).
            try {
                refreshRootAvailability();
                if (rootAvailable) {
                    RootShell.run(stopScript());
                    running = false;
                    rootIface = "";
                    addRunLog("模式切换", "已清理 Root 模式残留路由/TUN", "成功");
                }
            } catch (Throwable ignored) {
            }
        }
        prefs.edit().putString("mode", newMode).apply();
        return "ok";
    }

    /**
     * Older versions had no mode preference but could leave their root mihomo
     * process running after an app update or reinstall. Without root access we
     * cannot kill it, but its own controller can re-exec it. Give it an invalid
     * config so the re-exec fails and the old process exits (and cleans up TUN).
     */
    private boolean stopLegacyCoreRootless() {
        try {
            byte[] invalid = "invalid: [\n".getBytes(StandardCharsets.UTF_8);
            for (File file : new File[]{configFile, vpnConfigFile}) {
                try (FileOutputStream out = new FileOutputStream(file, false)) {
                    out.write(invalid);
                }
            }
            boolean restarted = false;
            for (String secret : new String[]{LEGACY_SECRET, controllerSecret()}) {
                HttpURLConnection c = null;
                try {
                    c = (HttpURLConnection) new URL("http://127.0.0.1:19090/restart").openConnection();
                    c.setConnectTimeout(1000);
                    c.setReadTimeout(1000);
                    c.setRequestMethod("POST");
                    c.setRequestProperty("Authorization", "Bearer " + secret);
                    c.setDoOutput(true);
                    c.getOutputStream().close();
                    int code = c.getResponseCode();
                    if (code >= 200 && code < 300) { restarted = true; break; }
                } catch (Throwable ignored) {
                } finally {
                    if (c != null) c.disconnect();
                }
            }
            if (!restarted) return false;
        } catch (Throwable ignored) {
            return false;
        }
        for (int i = 0; i < 20; i++) {
            try { Thread.sleep(150); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            checkCore();
            if (!running) {
                rootIface = "";
                return true;
            }
        }
        return false;
    }

    void setThemeMode(String mode) {
        if (!"auto".equals(mode) && !"light".equals(mode) && !"dark".equals(mode)) mode = "auto";
        prefs.edit().putString("theme_mode", mode).apply();
    }

    void setAmoled(boolean on) {
        prefs.edit().putBoolean("theme_amoled", on).apply();
    }

    private String themeAccent() {
        return prefs.getString("theme_accent", "system");
    }

    void setAccent(String accent) {
        if (accent == null || accent.isEmpty()) accent = "system";
        prefs.edit().putString("theme_accent", accent).apply();
    }

    boolean isAutoUpdateEnabled() {
        return prefs.getBoolean("auto_update", true);
    }

    void setAutoUpdate(boolean enabled) {
        prefs.edit().putBoolean("auto_update", enabled).apply();
        scheduleAutoUpdate(enabled);
        toast(enabled ? "自动更新已开启" : "自动更新已关闭");
    }

    boolean isHideRecents() {
        return prefs.getBoolean("hide_recents", false);
    }

    void setHideRecents(boolean enabled) {
        prefs.edit().putBoolean("hide_recents", enabled).apply();
    }

    boolean isKeepAlive() {
        return prefs.getBoolean("keep_alive", false);
    }

    boolean isKeepAliveShowToday() {
        return prefs.getBoolean("keep_alive_show_today", false);
    }

    void setKeepAliveShowToday(boolean enabled) {
        prefs.edit().putBoolean("keep_alive_show_today", enabled).apply();
        lastKeepAliveNotifyAt = 0L;
        lastKeepAliveNotifyText = "";
        maybeRefreshKeepAliveNotification(true);
    }

    // Keepalive notification refresh is throttled to once per minute
    // and only when the displayed text actually changed, piggybacking on
    // the existing monitor pass: no extra polling, no wake locks.
    private long lastKeepAliveNotifyAt = 0L;
    private String lastKeepAliveNotifyText = "";

    void maybeRefreshKeepAliveNotification(boolean force) {
        try {
            if (!isKeepAlive()) return;
            long now = System.currentTimeMillis();
            if (!force && now - lastKeepAliveNotifyAt < 60L * 1000L) return;
            String text = KeepAliveService.notificationText(context);
            if (!force && text.equals(lastKeepAliveNotifyText)) {
                lastKeepAliveNotifyAt = now;
                return;
            }
            lastKeepAliveNotifyAt = now;
            lastKeepAliveNotifyText = text;
            KeepAliveService.refresh(context);
        } catch (Throwable ignored) {
        }
    }

    long todayInterceptCount() {
        return stats.todayCount();
    }

    boolean isStoreLogs() {
        return prefs.getBoolean("store_logs", true);
    }

    void setStoreLogs(boolean enabled) {
        prefs.edit().putBoolean("store_logs", enabled).apply();
        stats.setLogsEnabled(enabled);
    }

    void setKeepAlive(boolean enabled) {
        prefs.edit().putBoolean("keep_alive", enabled).apply();
        if (enabled) maybeRefreshKeepAliveNotification(true);
    }

    boolean isBatteryUnrestricted() {
        try {
            PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isIgnoringBatteryOptimizations(context.getPackageName());
        } catch (Throwable t) {
            return false;
        }
    }

    void ensureAutoUpdateScheduled() {
        scheduleAutoUpdate(isAutoUpdateEnabled());
    }

    private void scheduleAutoUpdate(boolean enabled) {
        try {
            JobScheduler scheduler = (JobScheduler) context.getSystemService(Context.JOB_SCHEDULER_SERVICE);
            if (scheduler == null) return;
            if (!enabled) {
                scheduler.cancel(AUTO_UPDATE_JOB_ID);
                return;
            }
            if (scheduler.getPendingJob(AUTO_UPDATE_JOB_ID) != null) return;
            JobInfo job = new JobInfo.Builder(AUTO_UPDATE_JOB_ID, new ComponentName(context, AutoUpdateService.class))
                    .setPeriodic(24L * 60L * 60L * 1000L)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                    .setPersisted(true)
                    .build();
            scheduler.schedule(job);
        } catch (Throwable ignored) {}
    }

    void runAutoUpdate(final Runnable done) {
        if (updating) { done.run(); return; }
        updateExecutor.execute(new Runnable() {
            @Override public void run() {
                try {
                    if (isAutoUpdateEnabled()) doUpdate("all");
                } finally {
                    done.run();
                }
            }
        });
    }

    private boolean systemDark() {
        return (context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
    }

    private String systemAccentHex() {
        try {
            int id = context.getResources().getIdentifier("system_accent1_500", "color", "android");
            if (id == 0) id = context.getResources().getIdentifier("system_accent1_600", "color", "android");
            if (id == 0) return "";
            return String.format(Locale.ROOT, "#%06X", 0xFFFFFF & context.getColor(id));
        } catch (Throwable t) {
            return "";
        }
    }

    private void toast(final String message) {
        new Handler(Looper.getMainLooper()).post(new Runnable() {
            @Override public void run() {
                try { Toast.makeText(context, message, Toast.LENGTH_SHORT).show(); } catch (Throwable ignored) {}
            }
        });
    }

    private void initialize() {
        try {
            ensureRuleAssets();
            normalizeAntiFile();
            normalizeXbgFile();
            regenerateMergedRules();
            loadRuleMetadata();
            refreshRootAvailability();
            initialized = true;
            syncLog();
        } catch (Throwable t) {
            error = "初始化失败: " + t;
        }
    }

    private void ensureRuleAssets() throws Exception {
        if (!rulesDir.exists()) rulesDir.mkdirs();
        for (RuleInfo r : rules) {
            if (!r.file.exists() || r.file.length() < 100) {
                copyAsset("rules/" + r.file.getName(), r.file);
            }
        }
        if (!logFile.exists()) logFile.createNewFile();
    }

    private void copyAsset(String asset, File target) throws Exception {
        File parent = target.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        try (InputStream in = context.getAssets().open(asset); FileOutputStream out = new FileOutputStream(target)) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            out.flush();
            out.getFD().sync();
        }
    }

    private void loadRuleMetadata() {
        for (RuleInfo r : rules) {
            r.count = countRules(r);
            r.fetched = formatTime(prefs.getLong("fetched_" + r.id, r.file.lastModified()));
            r.status = prefs.getString("status_" + r.id, "ok");
            r.error = prefs.getString("error_" + r.id, "");
            if ("awa".equals(r.id)) {
                String version = headerValue(r.file, "#Version:");
                r.version = version;
                r.updated = cleanTime(headerValue(r.file, "#Update time:"));
            } else if ("anti".equals(r.id)) {
                String ver = headerValue(r.file, "#VER=");
                r.version = ver;
                r.updated = versionToTime(ver, 14, true);
            } else {
                String ver = headerValue(r.file, "# 清单版本 ");
                if (ver.contains("，")) ver = ver.substring(0, ver.indexOf('，'));
                ver = ver.trim();
                r.version = ver;
                r.updated = versionToTime(ver, 8, false);
            }
        }
    }

    private String headerValue(File file, String prefix) {
        try (java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            int n = 0;
            while ((line = br.readLine()) != null && n++ < 20) {
                if (line.startsWith(prefix)) {
                    String v = line.substring(prefix.length()).trim();
                    return cleanTime(v);
                }
            }
        } catch (Throwable ignored) {}
        return "";
    }

    private String versionToTime(String version, int dateLen, boolean hasTime) {
        if (version == null) return "";
        String digits = version.replaceAll("[^0-9]", "");
        if (digits.length() < dateLen) return "";
        String date = digits.substring(0, 4) + "-" + digits.substring(4, 6) + "-" + digits.substring(6, 8);
        if (hasTime && digits.length() >= 14) {
            return date + " " + digits.substring(8, 10) + ":" + digits.substring(10, 12) + ":" + digits.substring(12, 14);
        }
        return date;
    }

    private String cleanTime(String s) {
        if (s == null) return "";
        return s.replaceAll("\\s+UTC[+-]\\d+(?::\\d+)?\\s*$", "").trim();
    }

    private String formatTime(long millis) {
        if (millis <= 0) return "";
        return displayFormat.format(new Date(millis));
    }

    private int countRules(RuleInfo r) {
        if (!r.file.exists()) return 0;
        int count = 0;
        try (java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(new FileInputStream(r.file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if ("awa".equals(r.id)) {
                    if (line.matches("^\\s*-\\s*(DOMAIN|DOMAIN-SUFFIX|IP-CIDR6?),.*")) count++;
                } else if ("anti".equals(r.id)) {
                    String s = line.trim();
                    if (!s.isEmpty() && !s.startsWith("#")) count++;
                } else {
                    String s = line.trim();
                    if (!s.isEmpty() && !s.startsWith("#") && s.contains(".")) count++;
                }
            }
        } catch (Throwable ignored) {}
        return count;
    }

    private void setBusy(boolean value, String text) {
        busy = value;
        busyText = text == null ? "" : text;
    }

    private synchronized void startCore() {
        String startedIface = "";
        try {
            setBusy(true, "正在开启");
            error = "";
            if (mode().isEmpty()) {
                error = "请先选择运行模式";
                return;
            }
            if (isVpnMode()) return;
            ensureRuleAssets();
            loadRuleMetadata();
            if (!RootShell.isAvailable()) {
                error = "请在 KernelSU 中为本应用开启超级用户权限";
                toast(error);
                return;
            }
            if (isVpnActive()) {
                error = "检测到其他 VPN，请先关闭后再开启拦截";
                toast(error);
                return;
            }
            ensureBinary();
            if (!logFile.exists()) logFile.createNewFile();
            String iface = iface();
            if (!isValidIface(iface)) {
                error = "请先关闭其他 VPN/代理后重试";
                toast(error);
                return;
            }
            startedIface = iface;
            rootIface = iface;
            writeConfig(iface);
            String script = startScript(iface);
            String out = RootShell.run(script);
            if (out.contains("ROUTE_CONFLICT")) {
                error = "检测到其他代理的路由规则，请先关闭其他代理";
                addRunLog("开启拦截", "路由冲突：table 2022 被其他代理占用，网卡 " + iface, "失败");
                toast(error);
                return;
            }
            Thread.sleep(700);
            checkCore();
            if (running) setDesiredRunning(true);
            if (!running) {
                String tail = tailLog(8).replace('\n', ' ').trim();
                error = "内核启动失败";
                if (!tail.isEmpty()) error = "内核启动失败: " + tail;
            }
        } catch (Throwable t) {
            error = "启动失败: " + t;
        } finally {
            try {
                if (running && error.isEmpty()) {
                    stats.addLog("app", "开启拦截", "TUN / 网卡 " + startedIface, "", "成功");
                } else {
                    stats.addLog("app", "开启拦截", error.isEmpty() ? "启动失败" : error, "", "失败");
                }
            } catch (Throwable ignored) {}
            setBusy(false, "");
        }
    }

    private synchronized void stopCore() {
        boolean stopped = false;
        try {
            setBusy(true, "正在关闭");
            error = "";
            setDesiredRunning(false);
            String out = RootShell.run(stopScript());
            Thread.sleep(300);
            checkCore();
            if (running) {
                error = out.contains("ROOT_ERROR") ? "关闭失败: Root 命令未执行" : "关闭失败: 内核仍在运行";
            } else {
                rootIface = "";
                stopped = true;
            }
        } catch (Throwable t) {
            error = "关闭失败: " + t;
        } finally {
            try {
                if (stopped) stats.addLog("app", "关闭拦截", "", "", "成功");
                else stats.addLog("app", "关闭拦截", error.isEmpty() ? "关闭失败" : error, "", "失败");
            } catch (Throwable ignored) {}
            setBusy(false, "");
        }
    }

    private long appVersionCode() {
        try {
            PackageInfo info = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0);
            if (android.os.Build.VERSION.SDK_INT >= 28) return info.getLongVersionCode();
            return info.versionCode;
        } catch (Throwable t) {
            return -1L;
        }
    }

    /** Uncompressed asset size, or -1 when the asset is stored compressed. */
    private long assetLength(String asset) {
        android.content.res.AssetFileDescriptor fd = null;
        try {
            fd = context.getAssets().openFd(asset);
            return fd.getLength();
        } catch (Throwable t) {
            return -1L;
        } finally {
            if (fd != null) try { fd.close(); } catch (Throwable ignored) {}
        }
    }

    /**
     * Extract the bundled root core whenever it may be stale. The old
     * check (only when missing/tiny) meant app upgrades never replaced
     * the extracted binary, so a fixed APK kept running the previous
     * core from the files dir. Re-extract on size mismatch with the
     * bundled asset OR on app versionCode change since last extraction
     * (covers same-size rebuilds). Extraction is atomic (tmp + rename)
     * so a killed process never leaves a truncated core behind.
     */
    private synchronized void ensureBinary() throws Exception {
        long versionCode = appVersionCode();
        long assetSize = assetLength(ASSET_BINARY);
        long oldSize = coreFile.exists() ? coreFile.length() : 0L;
        boolean stale = !coreFile.exists() || oldSize < 1000000
                || (assetSize > 0 && assetSize != oldSize)
                || prefs.getLong("core_extracted_version", -1L) != versionCode;
        boolean extracted = false;
        if (stale) {
            File tmp = new File(files, "mihomo.bin.tmp");
            copyAsset(ASSET_BINARY, tmp);
            if (assetSize > 0 && tmp.length() != assetSize) {
                tmp.delete();
                throw new Exception("内核解压不完整: " + tmp.length() + "/" + assetSize);
            }
            tmp.setExecutable(true, false);
            if (!tmp.renameTo(coreFile)) {
                coreFile.delete();
                if (!tmp.renameTo(coreFile)) {
                    tmp.delete();
                    throw new Exception("无法替换内核文件");
                }
            }
            coreFile.setExecutable(true, false);
            prefs.edit()
                    .putLong("core_extracted_version", versionCode)
                    .putLong("core_extracted_size", coreFile.length())
                    .apply();
            extracted = true;
            addRunLog("内核更新", "已解压新版内核 " + oldSize + " -> "
                    + coreFile.length() + " 字节 (versionCode " + versionCode + ")", "成功");
        }
        long size = coreFile.length();
        // Force the runtime copy after a re-extract: a same-size rebuild
        // would otherwise pass the size check and keep the old binary.
        String cmd = "D=" + RUNTIME + "; mkdir -p $D/bin $D/run; " +
            "if [ " + (extracted ? "1" : "0") + " = 1 ] || [ ! -x $D/bin/mihomo ] || [ \"$(stat -c %s $D/bin/mihomo 2>/dev/null)\" != \"" + size + "\" ]; then " +
            "cp '" + coreFile.getAbsolutePath() + "' $D/bin/mihomo.tmp && chmod 755 $D/bin/mihomo.tmp && mv $D/bin/mihomo.tmp $D/bin/mihomo; fi; echo binary_ready";
        String out = RootShell.run(cmd);
        if (!out.contains("binary_ready")) throw new Exception("无法安装内核: " + firstLine(out));
    }

    private String iface() {
        // Prefer the system's active network interface. A plain
        // `ip route get` while our TUN is up returns mihomo0 itself;
        // binding a new core to that (soon-deleted) device blackholes
        // all traffic. The routing-mark probe bypasses table 2022 the
        // same way the core's own outbound traffic does.
        String active = activeIface();
        if (isValidIface(active)) return active.trim();
        String[] probes = {
            "ip route get 1.1.1.1 mark 16777216",
            "ip route get 1.1.1.1"
        };
        for (String probe : probes) {
            String out = RootShell.run(probe
                    + " 2>/dev/null | awk '{for(i=1;i<=NF;i++) if($i==\"dev\"){print $(i+1); exit}}'")
                    .trim();
            String first = out.split("\\s+")[0];
            if (isValidIface(first)) return first;
        }
        return "";
    }

    private boolean isVpnActive() {
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            Network active = cm.getActiveNetwork();
            NetworkCapabilities caps = active == null ? null : cm.getNetworkCapabilities(active);
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return true;
            Network[] networks = cm.getAllNetworks();
            if (networks != null) {
                for (Network network : networks) {
                    NetworkCapabilities nc = cm.getNetworkCapabilities(network);
                    if (nc != null && nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private String activeIface() {
        try {
            ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return "";
            Network network = cm.getActiveNetwork();
            if (network == null) return "";
            LinkProperties lp = cm.getLinkProperties(network);
            if (lp == null) return "";
            String name = lp.getInterfaceName();
            return name == null ? "" : name;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private File mergedRulesFile() {
        return new File(rulesDir, "merged.txt");
    }

    /**
     * Regenerate rules/merged.txt (single deduplicated domain provider)
     * from the three per-source files. Called on init, before config
     * generation, after a successful update and after rollback — never
     * from the monitor/state poll path.
     *
     * Failure policy: the previous merged.txt is left untouched (atomic
     * tmp+rename, and an empty merge is rejected). Config generation
     * then falls back to that previous merged file, or to the legacy
     * three-provider layout if no merged file exists yet, so a merge
     * failure can never block core startup. doUpdate treats a merge
     * failure after a source update as a failed update and rolls back.
     */
    private synchronized boolean regenerateMergedRules() {
        try {
            if (!rulesDir.exists()) rulesDir.mkdirs();
            RuleLogic.MergedRules merged = RuleLogic.mergeRules(
                    readRuleBytes("awa"), readRuleBytes("anti"), readRuleBytes("xbg"));
            if (merged.domainCount <= 0) return false;
            File target = mergedRulesFile();
            File tmp = new File(rulesDir, "merged.txt.tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(merged.domainData);
            }
            if (!tmp.renameTo(target)) {
                tmp.delete();
                return false;
            }
            mergedIpRules = merged.ipCidrRules;
            attributionIndex = merged.attribution;
            mergedTotalCount = merged.totalCount();
            prefs.edit()
                    .putInt("merged_total_count", mergedTotalCount)
                    .putInt("merged_domain_count", merged.domainCount)
                    .putInt("merged_ip_count", merged.ipCidrRules.size())
                    .apply();
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private byte[] readRuleBytes(String id) {
        try {
            RuleInfo r = findRule(id);
            if (r == null || !r.file.exists()) return null;
            return readBytes(r.file);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Emit rule-providers + rules. Normal path: one merged domain
     * provider plus AWA IP-CIDR entries as inline rules. Fallback (no
     * usable merged file): the legacy three providers, so startup is
     * never blocked by merge problems.
     */
    private void appendRuleConfig(StringBuilder b) {
        boolean mergedOk = regenerateMergedRules();
        File merged = mergedRulesFile();
        if (mergedOk || (merged.exists() && merged.length() > 0)) {
            List<String> ipRules = mergedOk ? mergedIpRules
                    : RuleLogic.extractIpCidrRules(readRuleBytes("awa"));
            b.append("rule-providers:\n");
            b.append("  merged:\n    type: file\n    behavior: domain\n    format: text\n    path: '")
                    .append(merged.getAbsolutePath()).append("'\n");
            b.append("rules:\n  - RULE-SET,merged,REJECT\n");
            for (String ip : ipRules) {
                b.append("  - ").append(ip).append(",REJECT,no-resolve\n");
            }
            // Reject QUIC (UDP/443): HTTP/3 over the TUN mixed/gVisor
            // stacks repeatedly stalled for Meta/Muse endpoints
            // (UDP 443 + TCP retries in 2.0.3 log); browsers/apps
            // fall back to TCP gracefully. DNS UDP/53 unaffected.
            b.append("  - AND,((NETWORK,UDP),(DST-PORT,443)),REJECT\n");
            b.append("  - MATCH,DIRECT\n");
            return;
        }
        b.append("rule-providers:\n");
        b.append("  awa:\n    type: file\n    behavior: classical\n    format: yaml\n    path: '").append(new File(rulesDir, "awa.yaml").getAbsolutePath()).append("'\n");
        b.append("  anti:\n    type: file\n    behavior: domain\n    format: text\n    path: '").append(new File(rulesDir, "anti.txt").getAbsolutePath()).append("'\n");
        b.append("  xbg:\n    type: file\n    behavior: domain\n    format: text\n    path: '").append(new File(rulesDir, "xbg.txt").getAbsolutePath()).append("'\n");
        b.append("rules:\n  - RULE-SET,awa,REJECT\n  - RULE-SET,anti,REJECT\n  - RULE-SET,xbg,REJECT\n  - AND,((NETWORK,UDP),(DST-PORT,443)),REJECT\n  - MATCH,DIRECT\n");
    }

    private void writeConfig(String iface) throws Exception {
        StringBuilder b = new StringBuilder();
        b.append("mixed-port: 0\n");
        b.append("mode: rule\n");
        b.append("log-level: info\n");
        b.append("ipv6: true\n");
        b.append("routing-mark: 16777216\n");
        b.append("external-controller: 127.0.0.1:19090\n");
        b.append("secret: \"").append(controllerSecret()).append("\"\n");
        b.append("interface-name: \"").append(iface).append("\"\n");
        b.append("profile:\n  store-selected: true\n  store-fake-ip: true\n");
        b.append("sniffer:\n  enable: true\n  force-dns-mapping: true\n  parse-pure-ip: true\n  override-destination: true\n");
        b.append("  sniff:\n    TLS:\n      ports: [443, 8443]\n    HTTP:\n      ports: [80, 8080-8880]\n    QUIC:\n      ports: [443, 8443]\n");
        appendDnsConfig(b, false);
        b.append("tun:\n  enable: true\n  stack: mixed\n  device: mihomo0\n  ipv6: true\n  auto-route: true\n  auto-detect-interface: false\n  dns-hijack:\n    - any:53\n  mtu: 9000\n");
        appendRuleConfig(b);
        try (FileOutputStream out = new FileOutputStream(configFile)) {
            out.write(b.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    /**
     * DNS via DoH only (DNSPod primary, AliDNS fallback; Cloudflare
     * DoH is unreliable from mainland networks and was removed after
     *断流 reports) so plain-DNS
     * hijacking on the local network cannot poison answers. The plain
     * IPs under default-nameserver are used by mihomo solely to resolve
     * the DoH hostnames themselves (it requires IP literals there);
     * they never answer user queries. No 114 DNS anywhere.
     */
    private void appendDnsConfig(StringBuilder b, boolean tunnel) {
        b.append("dns:\n  enable: true\n  listen: 127.0.0.1:1053\n  ipv6: false\n  enhanced-mode: fake-ip\n  fake-ip-range: 198.18.0.1/16\n");
        b.append("  fake-ip-filter:\n    - \"*.lan\"\n    - \"*.local\"\n    - \"*.localdomain\"\n    - \"localhost.ptlogin2.qq.com\"\n");
        if (tunnel) {
            // Tunnel mode: plain DNS only. The core runs under this
            // app's UID inside the VpnService; DoH bootstrap (resolving
            // doh.pub via plain DNS, then TLS out) proved fragile
            // across devices/OEM VPN handling and caused device-wide
            //断网 in 2.0.x, while pre-2.0 plain DNS worked. Root mode
            // keeps DoH. DNSPod primary, AliDNS secondary.
            b.append("  nameserver:\n    - 119.29.29.29\n    - 223.5.5.5\n");
            return;
        }
        b.append("  default-nameserver:\n    - 119.29.29.29\n    - 223.5.5.5\n");
        b.append("  nameserver:\n    - https://doh.pub/dns-query\n    - https://cloudflare-dns.com/dns-query\n");
        b.append("  proxy-server-nameserver:\n    - https://doh.pub/dns-query\n    - https://cloudflare-dns.com/dns-query\n");
        // Foreign endpoints (Meta/Muse, Google, GitHub) repeatedly
        // failed in root mode when resolved only via domestic DoH
        // (2.0.3 log: constant reconnects to hatch-api.meta.ai /
        // graph.facebook.com while other DIRECT traffic worked).
        // Resolve these suffixes via Cloudflare DoH for correct
        // foreign answers, with plain DNSPod as fallback if
        // Cloudflare is unreachable; domestic/default stays DNSPod
        // DoH primary. Bootstrap (default-nameserver) remains plain
        // DNSPod/Ali only, no 1.1.1.1.
        b.append("  nameserver-policy:\n    \"+.meta.ai,+.metaaivm.com,+.facebook.com,+.fbcdn.net,+.google.com,+.googleapis.com,+.github.com,+.githubusercontent.com\":\n      - https://cloudflare-dns.com/dns-query\n      - 119.29.29.29\n");
    }

    private void writeVpnConfig() throws Exception {
        StringBuilder b = new StringBuilder();
        b.append("mixed-port: 0\n");
        b.append("mode: rule\n");
        b.append("log-level: info\n");
        b.append("ipv6: true\n");
        b.append("external-controller: 127.0.0.1:19090\n");
        b.append("secret: \"").append(controllerSecret()).append("\"\n");
        b.append("profile:\n  store-selected: true\n  store-fake-ip: true\n");
        b.append("sniffer:\n  enable: true\n  force-dns-mapping: true\n  parse-pure-ip: true\n  override-destination: true\n");
        b.append("  sniff:\n    TLS:\n      ports: [443, 8443]\n    HTTP:\n      ports: [80, 8080-8880]\n    QUIC:\n      ports: [443, 8443]\n");
        appendDnsConfig(b, true);
        b.append("tun:\n  enable: true\n  stack: gvisor\n  file-descriptor: 100\n  ipv6: true\n  inet4-address:\n    - 198.18.0.1/30\n  inet6-address:\n    - fdfe:dcba:9876::1/126\n  auto-route: false\n  auto-detect-interface: false\n  dns-mode: hijack\n  dns-hijack:\n    - any:53\n  mtu: 1500\n");
        appendRuleConfig(b);
        try (FileOutputStream out = new FileOutputStream(vpnConfigFile)) {
            out.write(b.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    File prepareVpnConfig() throws Exception {
        // Root core creates cache.db as root; tunnel core (app UID)
        // then cannot open it. Drop an unwritable cache so fake-ip
        // persistence works in tunnel mode too.
        File cache = new File(files, "cache.db");
        if (cache.exists() && !cache.canWrite()) {
            if (cache.delete()) addRunLog("隧道启动", "已删除 Root 模式遗留的 cache.db", "信息");
        }
        ensureRuleAssets();
        normalizeAntiFile();
        normalizeXbgFile();
        loadRuleMetadata();
        writeVpnConfig();
        return vpnConfigFile;
    }

    File coreLogFile() {
        return logFile;
    }

    File vpnConfigFile() {
        return vpnConfigFile;
    }

    void resetVpnLog() {
        try (FileOutputStream out = new FileOutputStream(logFile, false)) {
            out.write(new byte[0]);
        } catch (Throwable ignored) {
        }
        logOffset = 0;
        lastCollected = 0L;
        prefs.edit().putLong("log_offset", 0L).putLong("last_collected", 0L).apply();
    }

    boolean isRunning() {
        return running;
    }

    void clearVpnError() {
        error = "";
    }

    void reportVpnError(String message) {
        error = message == null ? "" : message;
        if (error != null && !error.isEmpty()) toast(error);
    }


    /**
     * Shell fragment: kill the recorded PID only if it is still our own
     * mihomo binary (guards against PID reuse killing an unrelated process).
     * Sets OWNED=1 when a live own core or our routes marker is present.
     */
    private String killOwnCoreScript() {
        // OWNED: marker, pid file, or our TUN device all indicate table
        // 2022 state came from a previous run of this app.
        // Kill only our own binary (cmdline check guards PID reuse),
        // then WAIT for exit (up to 3s, then SIGKILL) so the old core's
        // shutdown cleanup cannot delete the new core's TUN/routes.
        return "OWNED=0; [ -f $D/run/routes-owned ] && OWNED=1; " +
            "[ -f $D/run/core.pid ] && OWNED=1; " +
            "ip link show mihomo0 >/dev/null 2>&1 && OWNED=1; " +
            "if [ -f $D/run/core.pid ]; then pid=$(cat $D/run/core.pid 2>/dev/null); " +
            "if [ -n \"$pid\" ] && grep -aq \"$D/bin/mihomo\" /proc/$pid/cmdline 2>/dev/null; then " +
            "kill $pid 2>/dev/null || true; i=0; " +
            "while [ $i -lt 30 ] && [ -d /proc/$pid ]; do sleep 0.1; i=$((i+1)); done; " +
            "if [ -d /proc/$pid ]; then kill -9 $pid 2>/dev/null || true; i=0; " +
            "while [ $i -lt 20 ] && [ -d /proc/$pid ]; do sleep 0.1; i=$((i+1)); done; fi; " +
            "fi; fi; ";
    }

    /**
     * Shell fragment: remove table-2022 routing + mihomo0. Always runs
     * on explicit stop and before start (see startScript for the narrow
     * foreign-proxy refusal).
     */
    private String cleanupRoutesScript() {
        // Unconditional: table 2022 / mihomo0 are this app's own ids.
        // Gating cleanup on marker/PID match left permanent blackholes
        // (stop could not clean either) until reboot. Foreign processes
        // are still never killed (cmdline check in killOwnCoreScript).
        return "while ip rule show 2>/dev/null | grep -q 'lookup 2022'; do p=$(ip rule show | sed -n 's/^\\([0-9][0-9]*\\):.*lookup 2022.*/\\1/p' | head -n1); [ -n \"$p\" ] || break; ip rule del pref $p lookup 2022 2>/dev/null || break; done; " +
            "for p in 8920 8995 9000 9001 9010; do ip rule del pref $p lookup 2022 2>/dev/null || true; done; " +
            "ip route flush table 2022 2>/dev/null || true; " +
            "ip link set mihomo0 down 2>/dev/null || true; ip link del mihomo0 2>/dev/null || true; " +
            "rm -f $D/run/routes-owned $D/run/core.pid; ";
    }

    private String startScript(String iface) {
        String log = logFile.getAbsolutePath();
        String cfg = configFile.getAbsolutePath();
        String home = files.getAbsolutePath();
        return "umask 022; D=" + RUNTIME + "; mkdir -p $D/run; " +
            killOwnCoreScript() +
            // Refuse only when table 2022 clearly belongs to another
            // live proxy core (mihomo/clash/sing-box process that is not
            // ours) and we have no ownership traces. Residual state
            // from our own previous run is cleaned and start proceeds.
            "FOREIGN=0; if [ \"$OWNED\" != 1 ] && ip rule show 2>/dev/null | grep -q 'lookup 2022'; then " +
            "for d in /proc/[0-9]*; do if grep -aqE 'mihomo|clash|sing-box' $d/cmdline 2>/dev/null; then FOREIGN=1; break; fi; done; fi; " +
            "if [ \"$FOREIGN\" = 1 ]; then echo ROUTE_CONFLICT; exit 0; fi; " +
            cleanupRoutesScript() +
            "echo ROUTES_CLEANED; " +
            ": > '" + log + "'; " +
            "cd '" + home + "'; nohup $D/bin/mihomo -d '" + home + "' -f '" + cfg + "' >> '" + log + "' 2>&1 & echo $! > $D/run/core.pid; " +
            "touch $D/run/routes-owned; " +
            "sleep 1.5; tail -n 20 '" + log + "'";
    }

    private String stopScript() {
        return "D=" + RUNTIME + "; " +
            killOwnCoreScript() +
            cleanupRoutesScript() +
            "echo stopped";
    }

    private String tailLog(int lines) {
        if (!logFile.exists()) return "";
        StringBuilder b = new StringBuilder();
        try (java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(new FileInputStream(logFile), StandardCharsets.UTF_8))) {
            String line;
            List<String> keep = new ArrayList<String>();
            while ((line = br.readLine()) != null) {
                keep.add(line);
                if (keep.size() > lines) keep.remove(0);
            }
            for (String s : keep) b.append(s).append('\n');
        } catch (Throwable ignored) {}
        return b.toString();
    }

    private String firstLine(String s) {
        if (s == null) return "";
        int i = s.indexOf('\n');
        return i >= 0 ? s.substring(0, i) : s;
    }

    /** Active controller probe; updates {@link #running}. Callers that
     *  wait for startup MUST probe themselves instead of only reading
     *  the cached flag: the monitor pass runs every 15s while idle, so
     *  a 9s wait that only reads the flag can see zero checks and kill
     *  a healthy tunnel core (OPPO tablet, 2027-01-02). */
    boolean probeController() {
        checkCore();
        return running;
    }

    private void checkCore() {
        if (checkCoreWithSecret(controllerSecret())) return;
        // Migration: a core left running by a pre-2.0.0 build still uses
        // the old hardcoded secret. Detect it so it can be stopped, but
        // never write that secret into a new config.
        checkCoreWithSecret(LEGACY_SECRET);
    }

    private boolean checkCoreWithSecret(String secret) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(CONTROLLER).openConnection();
            c.setConnectTimeout(700);
            c.setReadTimeout(700);
            c.setRequestProperty("Authorization", "Bearer " + secret);
            int code = c.getResponseCode();
            if (code == 200) {
                try (InputStream in = c.getInputStream()) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    String body = out.toString("UTF-8");
                    running = true;
                    int idx = body.indexOf("\"version\"");
                    if (idx >= 0) {
                        int a = body.indexOf('"', idx + 9);
                        int b = body.indexOf('"', a + 1);
                        if (a > 0 && b > a) coreVersion = body.substring(a + 1, b);
                    }
                }
                return true;
            }
            running = false;
        } catch (Throwable ignored) {
            running = false;
        } finally {
            if (c != null) c.disconnect();
        }
        return false;
    }

    void setEnabled(final boolean enabled) {
        if (mode().isEmpty() || isVpnMode()) return;
        // Toggle takes precedence over any in-flight rule update: ask
        // it to stop before its restart phase and run the toggle now
        // on the actions queue (updates live on updateExecutor).
        if (updating) {
            updateCancelRequested = true;
            updateGeneration++;
        }
        actions.execute(new Runnable() {
            @Override public void run() {
                if (enabled) startCore(); else stopCore();
            }
        });
    }

    void updateRules(final String target) {
        if (updating) return;
        updateExecutor.execute(new Runnable() {
            @Override public void run() {
                doUpdate(target);
            }
        });
    }

    void clearStats() {
        actions.execute(new Runnable() {
            @Override public void run() {
                stats.clear();
                prefs.edit().putLong("stats_reset_at", System.currentTimeMillis()).apply();
                try {
                    logOffset = logFile.length();
                    prefs.edit().putLong("log_offset", logOffset).apply();
                } catch (Throwable ignored) {}
            }
        });
    }

    void clearLogs(final String kind) {
        actions.execute(new Runnable() {
            @Override public void run() {
                try {
                    stats.clearLogs(kind);
                    toast("日志已清空");
                } catch (Throwable t) {
                    toast("清空日志失败");
                }
            }
        });
    }

    // Update time budgets: a dead source must fail fast, keep old
    // rules, and never hold the app hostage. Per source 25s across all
    // its URLs/retries; whole update-all 60s (sources run in parallel,
    // so one dead source cannot starve the others).
    private static final long SOURCE_UPDATE_BUDGET_MS = 25000;
    private static final long OVERALL_UPDATE_BUDGET_MS = 60000;

    private void doUpdate(String target) {
        if (updating) return;
        updating = true;
        updateCancelRequested = false;
        final int generation = ++updateGeneration;
        final long overallDeadline = System.currentTimeMillis() + OVERALL_UPDATE_BUDGET_MS;
        int updatedCount = 0, latestCount = 0, failedCount = 0;
        final List<String> updatedIds = new ArrayList<String>();
        boolean rolledBack = false;
        try {
            ensureRuleAssets();
            final String[][] jobs = {
                {"awa", null}, {"anti", null}, {"xbg", null}
            };
            List<Future<String>> futures = new ArrayList<Future<String>>();
            List<String> jobIds = new ArrayList<String>();
            for (String[] job : jobs) {
                final String id = job[0];
                if (!"all".equals(target) && !id.equals(target)) continue;
                final String[] urls = "awa".equals(id) ? AWA_URLS
                        : "anti".equals(id) ? ANTI_URLS : XBG_URLS;
                jobIds.add(id);
                futures.add(updateExecutor.submit(new Callable<String>() {
                    @Override public String call() {
                        long deadline = Math.min(overallDeadline,
                                System.currentTimeMillis() + SOURCE_UPDATE_BUDGET_MS);
                        return updateOne(findRule(id), urls, id, deadline, generation);
                    }
                }));
            }
            for (int i = 0; i < futures.size(); i++) {
                String id = jobIds.get(i);
                String outcome;
                long remaining = overallDeadline - System.currentTimeMillis();
                try {
                    outcome = futures.get(i).get(Math.max(1, remaining),
                            TimeUnit.MILLISECONDS);
                } catch (TimeoutException e) {
                    futures.get(i).cancel(true);
                    RuleInfo r = findRule(id);
                    if (r != null) {
                        r.status = "fail";
                        r.error = "更新超时（超过总预算），已保留旧文件";
                        prefs.edit().putString("status_" + id, "fail")
                                .putString("error_" + id, r.error).apply();
                    }
                    outcome = OUTCOME_FAILED;
                } catch (Throwable e) {
                    outcome = OUTCOME_FAILED;
                }
                updatedCount += OUTCOME_UPDATED.equals(outcome) ? 1 : 0;
                if (OUTCOME_UPDATED.equals(outcome)) updatedIds.add(id);
                latestCount += OUTCOME_LATEST.equals(outcome) ? 1 : 0;
                failedCount += OUTCOME_FAILED.equals(outcome) ? 1 : 0;
                logRuleResult(id, outcome);
            }
            loadRuleMetadata();
            // Regenerate the merged provider from the (possibly new)
            // per-source files before any core restart picks it up. A
            // merge failure after a source update counts as a failed
            // update below and triggers rollback.
            boolean mergedOk = updatedCount == 0 || regenerateMergedRules();
            if (!mergedOk && !running) {
                // Keep serving the previous merged file; regeneration is
                // retried on next start/config write.
                error = "规则合并失败，已保留旧合并规则";
            }
            if (updateCancelRequested || generation != updateGeneration) {
                // User toggled during update: toggle already took
                // effect; do not restart the core under them. New rule
                // files (if any) apply on next start.
                try { stats.addLog("rule", "规则更新",
                        "用户开关操作优先，已跳过更新后重启", "", "成功"); } catch (Throwable ignored) {}
            } else if (updatedCount > 0 && running && !mode().isEmpty()) {
                if (!mergedOk || !restartCoreAndWait()) {
                    rolledBack = true;
                    // New rules broke the core: restore the backups,
                    // regenerate merged rules from the rolled-back files
                    // and bring the core back on the previous rule set.
                    boolean restored = restoreRuleBackups(updatedIds);
                    loadRuleMetadata();
                    boolean remerged = regenerateMergedRules();
                    boolean recovered = restored && remerged && restartCoreAndWait();
                    error = recovered ? "新规则导致内核启动失败，已回滚旧规则"
                            : "新规则导致内核启动失败，回滚后仍无法启动";
                    toast(error);
                    try { stats.addLog("rule", "规则回滚", error, "", recovered ? "成功" : "失败"); } catch (Throwable ignored) {}
                    if (!recovered && isRootMode()) {
                        stopCoreQuiet();
                        setDesiredRunning(false);
                    }
                }
            }
            String message;
            if (rolledBack) {
                message = error;
            } else if ("all".equals(target)) {
                if (failedCount > 0) {
                    message = (updatedCount + latestCount > 0) ? "部分规则更新失败" : "规则更新失败";
                } else if (updatedCount > 0) {
                    message = "规则已更新 " + updatedCount + " 项" + (latestCount > 0 ? "，其余已是最新" : "");
                } else {
                    message = "规则已是最新";
                }
            } else {
                RuleInfo only = findRule(target);
                String name = only == null ? "规则" : only.name;
                if (failedCount > 0) message = name + " 更新失败";
                else if (updatedCount > 0) message = name + " 已更新";
                else message = name + " 已是最新";
            }
            toast(message);
        } catch (Throwable t) {
            toast("规则更新失败");
            try { stats.addLog("rule", "规则更新", "更新出错: " + t, "", "失败"); } catch (Throwable ignored) {}
        } finally {
            updating = false;
        }
    }

    /** Restart whichever core is active and wait until it answers. */
    private boolean restartCoreAndWait() {
        if (isVpnMode()) {
            TunnelVpnService.restartCore();
        } else {
            stopCoreQuiet();
            startCoreQuiet();
        }
        return waitCoreRunning(9);
    }

    private boolean restoreRuleBackups(List<String> ids) {
        boolean restoredAny = false;
        for (String id : ids) {
            RuleInfo r = findRule(id);
            if (r == null) continue;
            File bak = new File(rulesDir, r.file.getName() + ".bak");
            if (!bak.exists()) continue;
            try {
                byte[] data = readBytes(bak);
                File tmp = new File(rulesDir, r.file.getName() + ".tmp");
                try (FileOutputStream out = new FileOutputStream(tmp)) { out.write(data); }
                if (!tmp.renameTo(r.file)) {
                    try (FileOutputStream out = new FileOutputStream(r.file)) { out.write(data); }
                    tmp.delete();
                }
                restoredAny = true;
            } catch (Throwable ignored) {}
        }
        return restoredAny;
    }

    private void logRuleResult(String id, String outcome) {
        RuleInfo r = findRule(id);
        if (r == null) return;
        try {
            String result;
            String detail;
            if (OUTCOME_UPDATED.equals(outcome)) {
                result = "已更新";
                detail = "规则数量 " + countRules(r);
            } else if (OUTCOME_LATEST.equals(outcome)) {
                result = "已是最新";
                detail = "云端与本地一致，已跳过";
            } else {
                result = "失败";
                detail = r.error.isEmpty() ? "未知错误，已保留旧规则" : r.error;
            }
            stats.addLog("rule", r.name, detail, r.lastUrl, result);
        } catch (Throwable ignored) {
        }
    }

    private String downloadError() {
        String e = lastDownloadError.get();
        return e == null ? "" : e;
    }

    private RuleInfo findRule(String id) {
        for (RuleInfo r : rules) if (r.id.equals(id)) return r;
        return null;
    }

    private String updateOne(RuleInfo r, String[] urls, String id,
                             long deadlineMs, int generation) {
        if (r == null) return OUTCOME_FAILED;
        List<String> failures = new ArrayList<String>();
        for (String u : urls) {
            if (System.currentTimeMillis() >= deadlineMs) {
                failures.add("总预算耗尽（25秒），跳过剩余镜像");
                break;
            }
            if (updateCancelRequested || generation != updateGeneration) {
                failures.add("用户开关操作优先，更新已取消");
                break;
            }
            r.lastUrl = u;
            String label = u.substring(u.lastIndexOf('/') + 1);
            try {
                byte[] data = httpGet(id, u, deadlineMs);
                if (data == null || data.length == 0) {
                    failures.add(label + "：" + (downloadError().isEmpty()
                            ? "下载失败" : downloadError()));
                    continue;
                }
                String invalid = validateError(id, data);
                if (invalid != null) {
                    failures.add(label + "：" + invalid);
                    continue;
                }
                if ("anti".equals(id)) data = normalizeAntiData(data);
                if ("xbg".equals(id)) data = RuleLogic.normalizeXbgData(data);
                // Reject a rule set that shrank drastically: that is a
                // truncated or hijacked mirror, not a legitimate update.
                int newCount = RuleLogic.countData(id, data);
                int oldCount = countRules(r);
                if (!RuleLogic.acceptableCount(newCount, oldCount)) {
                    failures.add(label + "：条数异常缩水（新 " + newCount
                            + " / 旧 " + oldCount + "）");
                    continue;
                }
                if (System.currentTimeMillis() >= deadlineMs
                        || updateCancelRequested || generation != updateGeneration) {
                    failures.add(label + "：下载完成但已超时/取消，未写入");
                    break;
                }
                byte[] old = r.file.exists() ? readBytes(r.file) : null;
                boolean same = old != null && Arrays.equals(old, data);
                if (!same && old != null) {
                    // Keep the previous rules so a bad update that breaks
                    // the core can be rolled back (see doUpdate).
                    try (FileOutputStream bak = new FileOutputStream(
                            new File(rulesDir, r.file.getName() + ".bak"))) {
                        bak.write(old);
                    } catch (Throwable ignored) {}
                }
                if (!same) {
                    File tmp = new File(rulesDir, r.file.getName() + ".tmp");
                    try (FileOutputStream out = new FileOutputStream(tmp)) { out.write(data); }
                    if (!tmp.renameTo(r.file)) {
                        try (FileOutputStream out = new FileOutputStream(r.file)) { out.write(data); }
                        tmp.delete();
                    }
                }
                r.status = "ok";
                r.error = "";
                r.fetched = formatTime(System.currentTimeMillis());
                prefs.edit().putLong("fetched_" + id, System.currentTimeMillis())
                        .putString("status_" + id, "ok").putString("error_" + id, "").apply();
                return same ? OUTCOME_LATEST : OUTCOME_UPDATED;
            } catch (Throwable t) {
                failures.add(label + "：" + describeError(t));
            }
        }
        r.status = "fail";
        r.error = failures.isEmpty() ? "下载或校验失败，已保留旧文件"
                : "已保留旧文件（" + joinFailures(failures) + "）";
        prefs.edit().putString("status_" + id, "fail").putString("error_" + id, r.error).apply();
        return OUTCOME_FAILED;
    }

    private byte[] readBytes(File file) throws Exception {
        byte[] data = new byte[(int) file.length()];
        try (FileInputStream in = new FileInputStream(file)) {
            int pos = 0;
            while (pos < data.length) {
                int n = in.read(data, pos, data.length - pos);
                if (n < 0) break;
                pos += n;
            }
        }
        return data;
    }

    private byte[] normalizeAntiData(byte[] data) {
        String text = new String(data, StandardCharsets.UTF_8);
        boolean needs = false;
        for (String l : text.split("\n", -1)) {
            String s = l.trim();
            if (!s.isEmpty() && !s.startsWith("#") && !s.startsWith("+.") && !s.startsWith(".")) {
                needs = true;
                break;
            }
        }
        if (!needs) return data;
        StringBuilder out = new StringBuilder(text.length() + 1024);
        for (String l : text.split("\n", -1)) {
            String s = l.trim();
            if (s.isEmpty() || s.startsWith("#")) {
                out.append(l).append('\n');
            } else if (s.startsWith("+.") || s.startsWith(".")) {
                out.append(s).append('\n');
            } else {
                out.append("+.").append(s).append('\n');
            }
        }
        return out.toString().getBytes(StandardCharsets.UTF_8);
    }

    private void normalizeAntiFile() {
        normalizeRuleFile("anti");
    }

    private void normalizeXbgFile() {
        normalizeRuleFile("xbg");
    }

    /** Rewrite a built-in rule file in place if its format needs converting. */
    private void normalizeRuleFile(String id) {
        try {
            RuleInfo r = findRule(id);
            if (r == null || !r.file.exists()) return;
            byte[] data = readBytes(r.file);
            byte[] normalized = "anti".equals(id) ? normalizeAntiData(data)
                    : RuleLogic.normalizeXbgData(data);
            if (normalized != data) {
                try (FileOutputStream out = new FileOutputStream(r.file)) { out.write(normalized); }
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Download one rule file with anti-hijack hardening: manual redirect
     * handling (max 3 hops), every hop must be https on a per-source
     * allowlisted host, per-source size cap, and the platform default
     * TLS certificate/hostname verification (no custom trust managers).
     */
    private byte[] httpGet(String id, String url, long deadlineMs) {
        byte[] data = httpGetOnce(id, url, deadlineMs);
        if (data == null && Boolean.TRUE.equals(lastDownloadTransient.get())
                && System.currentTimeMillis() + 3000 < deadlineMs) {
            // One retry for transient IO failures (timeout, reset, DNS
            // hiccup). HTTP status / allowlist / size rejections are not
            // retried: repeating them would not change the answer.
            try { Thread.sleep(800); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
            data = httpGetOnce(id, url, deadlineMs);
        }
        return data;
    }

    private byte[] httpGetOnce(String id, String url, long deadlineMs) {
        int maxBytes = RuleLogic.maxBytesFor(id);
        lastDownloadError.set("");
        lastDownloadTransient.set(false);
        String current = url;
        for (int hop = 0; hop <= 3; hop++) {
            HttpURLConnection c = null;
            try {
                URL u = new URL(current);
                if (!"https".equalsIgnoreCase(u.getProtocol())) {
                    lastDownloadError.set("拒绝非 https 地址");
                    return null;
                }
                if (!RuleLogic.isAllowedRuleHost(id, u.getHost())) {
                    lastDownloadError.set("域名不在白名单：" + u.getHost());
                    return null;
                }
                long remaining = deadlineMs - System.currentTimeMillis();
                if (remaining <= 0) {
                    lastDownloadError.set("更新超时（总预算耗尽）");
                    lastDownloadTransient.set(false);
                    return null;
                }
                c = (HttpURLConnection) u.openConnection();
                c.setInstanceFollowRedirects(false);
                // Fail fast on dead sources: 5s connect / 8s read,
                // further bounded by the per-source deadline.
                c.setConnectTimeout((int) Math.min(5000, remaining));
                c.setReadTimeout((int) Math.min(8000, remaining));
                // Conventional browser-like headers: some rule hosts sit
                // behind Cloudflare bot checks that reject bare library
                // user agents. Identity encoding avoids compression
                // quirks on small text payloads.
                c.setRequestProperty("User-Agent",
                        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 "
                                + "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile "
                                + "Safari/537.36 DSH-AdBlock/2.1.2");
                c.setRequestProperty("Accept", "text/plain,*/*");
                c.setRequestProperty("Accept-Encoding", "identity");
                c.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9");
                int code = c.getResponseCode();
                if (code >= 300 && code < 400) {
                    String location = c.getHeaderField("Location");
                    if (location == null || location.isEmpty()) {
                        lastDownloadError.set("重定向缺少 Location（HTTP " + code + "）");
                        return null;
                    }
                    if (hop == 3) {
                        lastDownloadError.set("重定向次数过多（HTTP " + code + "）");
                        return null;
                    }
                    current = new URL(u, location).toString();
                    continue;
                }
                if (code != 200) {
                    lastDownloadError.set("HTTP " + code);
                    lastDownloadTransient.set(code >= 500);
                    return null;
                }
                if (c.getContentLengthLong() > maxBytes) {
                    lastDownloadError.set("文件过大（" + c.getContentLengthLong()
                            + " 字节，上限 " + maxBytes + "）");
                    return null;
                }
                try (InputStream in = c.getInputStream()) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buf = new byte[1 << 15];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        if (System.currentTimeMillis() >= deadlineMs) {
                            lastDownloadError.set("更新超时（总预算耗尽）");
                            lastDownloadTransient.set(false);
                            return null;
                        }
                        if (out.size() + n > maxBytes) {
                            lastDownloadError.set("文件过大（超过上限 " + maxBytes + " 字节）");
                            return null;
                        }
                        out.write(buf, 0, n);
                    }
                    if (out.size() == 0) {
                        lastDownloadError.set("返回内容为空");
                        lastDownloadTransient.set(true);
                        return null;
                    }
                    return out.toByteArray();
                }
            } catch (Throwable t) {
                lastDownloadError.set(describeError(t));
                lastDownloadTransient.set(t instanceof java.io.IOException);
                return null;
            } finally {
                if (c != null) c.disconnect();
            }
        }
        lastDownloadError.set("重定向次数过多");
        return null;
    }

    /** Short "ExceptionClass: message" for logs; never includes payloads. */
    private static String describeError(Throwable t) {
        String msg = t.getMessage();
        if (msg == null) msg = "";
        msg = msg.replaceAll("\\s+", " ").trim();
        if (msg.length() > 120) msg = msg.substring(0, 120) + "…";
        return t.getClass().getSimpleName() + (msg.isEmpty() ? "" : "：" + msg);
    }

    private static String joinFailures(List<String> failures) {
        StringBuilder out = new StringBuilder();
        for (String f : failures) {
            if (out.length() > 0) out.append("；");
            out.append(f);
        }
        return out.toString();
    }

    private boolean validate(String id, byte[] bytes) {
        return validateError(id, bytes) == null;
    }

    /** Null when the payload is acceptable, else a short Chinese reason. */
    private String validateError(String id, byte[] bytes) {
        if (RuleLogic.looksLikeHtml(bytes)) {
            return "返回内容像 HTML 拦截页（" + bytes.length + " 字节）";
        }
        String text = new String(bytes, StandardCharsets.UTF_8);
        if ("awa".equals(id)) {
            int count = 0;
            for (String l : text.split("\n")) if (l.trim().startsWith("- DOMAIN,")) count++;
            if (!text.contains("payload:")) return "校验失败：缺少 payload（" + bytes.length + " 字节）";
            if (count < 500) return "校验失败：DOMAIN 条数 " + count + " < 500";
            return null;
        }
        if ("anti".equals(id)) {
            int count = 0;
            for (String l : text.split("\n")) {
                String s = l.trim();
                if (!s.isEmpty() && !s.startsWith("#")) count++;
            }
            if (text.toLowerCase(Locale.ROOT).contains("<html")) {
                return "返回内容像 HTML 拦截页（" + bytes.length + " 字节）";
            }
            if (count < 50000) return "校验失败：条数 " + count + " < 50000";
            return null;
        }
        int plus = 0, v2 = 0;
        for (String l : text.split("\n")) {
            if (l.startsWith("+.")) plus++;
            if (l.startsWith("domain:") || l.startsWith("full:")) v2++;
        }
        if (plus + v2 < 150) {
            return "校验失败：有效条数 " + (plus + v2) + " < 150（" + bytes.length + " 字节）";
        }
        return null;
    }

    private synchronized void stopCoreQuiet() {
        try { RootShell.run(stopScript()); Thread.sleep(300); } catch (Throwable ignored) {}
        running = false;
        rootIface = "";
    }

    /** Start root core; every failure path is logged (was silent). */
    private synchronized boolean startCoreQuiet() {
        try {
            ensureBinary();
            if (!logFile.exists()) logFile.createNewFile();
            String iface = iface();
            if (!isValidIface(iface)) {
                addRunLog("内核启动", "未找到可用物理网卡（探测结果为空或为隧道设备）", "失败");
                return false;
            }
            rootIface = iface;
            writeConfig(iface);
            String out = RootShell.run(startScript(iface));
            if (out.contains("ROUTE_CONFLICT")) {
                addRunLog("内核启动", "路由冲突：table 2022 被其他代理占用，网卡 " + iface, "失败");
                return false;
            }
            Thread.sleep(700);
            checkCore();
            if (running) {
                addRunLog("内核启动", "已启动，网卡 " + iface, "成功");
            } else {
                String tail = tailLog(5).replace('\n', ' ').trim();
                addRunLog("内核启动", "启动后无响应，网卡 " + iface
                        + (tail.isEmpty() ? "" : "：" + tail), "失败");
            }
            return running;
        } catch (Throwable t) {
            addRunLog("内核启动", "启动异常：" + t, "失败");
            return false;
        }
    }

    /**
     * Map a core log match back to the per-source label statistics have
     * always used. The merged provider reports RuleSet(merged) for every
     * domain hit; attribution resolves it with the old first-match
     * priority (awa > anti > xbg) so a domain both AWA and anti-AD could
     * hit is still credited to AWA, exactly as in the three-provider
     * layout. Inline IP-CIDR rules come from AWA. Anything unresolved
     * keeps the original match text; events are never dropped.
     */
    private String attributeMatch(String domain, String match) {
        if (match == null) return "";
        if (match.startsWith("IP-CIDR")) return "RuleSet(awa)";
        if (!"RuleSet(merged)".equals(match)) return match;
        RuleLogic.AttributionIndex index = attributionIndex;
        if (index == null) index = ensureAttributionIndex();
        if (index == null) return match;
        String source = index.attribute(domain);
        return source == null ? match : "RuleSet(" + source + ")";
    }

    /**
     * Build the attribution index once if a merged hit arrives before
     * initialize() regenerated merged rules (monitor starts in the
     * constructor). Normal rebuilds happen in regenerateMergedRules().
     */
    private synchronized RuleLogic.AttributionIndex ensureAttributionIndex() {
        if (attributionIndex != null) return attributionIndex;
        try {
            RuleLogic.AttributionIndex built = RuleLogic.buildAttributionIndex(
                    readRuleBytes("awa"), readRuleBytes("anti"), readRuleBytes("xbg"));
            if (built.entryCount() > 0) attributionIndex = built;
        } catch (Throwable ignored) {}
        return attributionIndex;
    }

    private void syncLog() {
        if (syncing) return;
        syncing = true;
        try {
            if (!logFile.exists()) return;
            long len = logFile.length();
            if (len < logOffset) {
                logOffset = 0;
                prefs.edit().putLong("log_offset", logOffset).apply();
            }
            if (len <= logOffset) return;
            RandomAccessFile raf = new RandomAccessFile(logFile, "r");
            try {
                raf.seek(logOffset);
                int available = (int) Math.min(len - logOffset, 4 * 1024 * 1024);
                byte[] buf = new byte[available];
                int read = raf.read(buf);
                if (read <= 0) return;
                int lastNl = -1;
                for (int i = read - 1; i >= 0; i--) if (buf[i] == '\n') { lastNl = i; break; }
                if (lastNl < 0) return;
                String text = new String(buf, 0, lastNl + 1, StandardCharsets.UTF_8);
                List<StatsStore.Event> events = new ArrayList<StatsStore.Event>();
                for (String line : text.split("\n")) {
                    Matcher m = logPattern.matcher(line);
                    if (!m.find()) continue;
                    long ts = System.currentTimeMillis();
                    try {
                        ts = OffsetDateTime.parse(m.group(1)).toInstant().toEpochMilli();
                    } catch (Throwable ignored) {}
                    String domain = m.group(2).toLowerCase(Locale.ROOT);
                    events.add(new StatsStore.Event(ts, domain,
                            attributeMatch(domain, m.group(3))));
                }
                stats.addEvents(events);
                lastCollected = System.currentTimeMillis();
                prefs.edit().putLong("last_collected", lastCollected).apply();
                logOffset += lastNl + 1;
                prefs.edit().putLong("log_offset", logOffset).apply();
            } finally {
                raf.close();
            }
        } catch (Throwable ignored) {
        } finally {
            syncing = false;
        }
    }

    String getStateJson() {
        try {
            JSONObject root = new JSONObject();
            root.put("version", appVersion());
            root.put("running", running);
            root.put("busy", busy);
            root.put("busyText", busyText);
            root.put("updating", updating);
            root.put("error", error);
            root.put("coreVersion", coreVersion);
            root.put("ruleLogs", stats.recentLogsJson("rule", 8));
            root.put("lastCollected", formatTime(lastCollected));
            root.put("lastReset", formatTime(prefs.getLong("stats_reset_at", 0L)));
            root.put("autoUpdate", isAutoUpdateEnabled());
            root.put("hideRecents", isHideRecents());
            root.put("keepAlive", isKeepAlive());
            root.put("keepAliveShowToday", isKeepAliveShowToday());
            root.put("storeLogs", isStoreLogs());
            root.put("batteryUnrestricted", isBatteryUnrestricted());
            root.put("mode", mode());
            root.put("rootAvailable", rootAvailable);
            root.put("rootChecked", rootChecked);

            JSONObject theme = new JSONObject();
            theme.put("mode", themeMode());
            theme.put("amoled", prefs.getBoolean("theme_amoled", false));
            theme.put("accent", themeAccent());
            theme.put("systemDark", systemDark());
            theme.put("systemAccent", systemAccentHex());
            root.put("theme", theme);

            JSONArray arr = new JSONArray();
            for (RuleInfo r : rules) {
                JSONObject o = new JSONObject();
                o.put("id", r.id);
                o.put("name", r.name);
                o.put("version", r.version);
                o.put("updated", r.updated);
                o.put("fetched", r.fetched);
                o.put("status", r.status);
                o.put("error", r.error);
                o.put("count", r.count);
                arr.put(o);
            }
            root.put("rules", arr);
            // Deduplicated union (+ IP-CIDR), not the per-source sum:
            // the sources overlap heavily. Cached at merge time.
            root.put("totalRuleCount", mergedTotalCount);
            root.put("stats", stats.summaryJson());
            return root.toString();
        } catch (Throwable t) {
            return "{\"error\":\"state: " + t.toString().replace("\"", "'") + "\"}";
        }
    }

    private String appVersion() {
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            return info.versionName == null ? "" : info.versionName;
        } catch (Throwable t) {
            return "";
        }
    }


    /**
     * Build a plain-text diagnostic bundle for GitHub issues: version,
     * mode, device, app/rule logs and core log tail. Secrets are
     * redacted; rule contents are not included.
     */
    String exportLogsText() {
        StringBuilder sb = new StringBuilder();
        sb.append("XXINYYY ADBlocker diagnostic log\n");
        sb.append("version: ").append(appVersion()).append("\n");
        sb.append("mode: ").append(mode()).append(" running=").append(running)
          .append(" desired=").append(isDesiredRunning()).append("\n");
        sb.append("device: ").append(android.os.Build.MANUFACTURER).append(" ")
          .append(android.os.Build.MODEL).append(" Android ")
          .append(android.os.Build.VERSION.RELEASE).append(" (SDK ")
          .append(android.os.Build.VERSION.SDK_INT).append(")\n");
        sb.append("time: ").append(formatTime(System.currentTimeMillis())).append("\n\n");
        try {
            sb.append("== app/rule logs ==\n");
            org.json.JSONArray logs = stats.recentLogsJson("all", 300);
            for (int i = logs.length() - 1; i >= 0; i--) {
                org.json.JSONObject o = logs.optJSONObject(i);
                if (o == null) continue;
                sb.append(o.optString("time")).append(" [").append(o.optString("kind"))
                  .append("] ").append(o.optString("title")).append(" ")
                  .append(o.optString("detail")).append(" ")
                  .append(o.optString("result")).append("\n");
            }
        } catch (Throwable ignored) {}
        sb.append("\n== core.log tail ==\n");
        try {
            byte[] data = readBytes(logFile);
            int from = Math.max(0, data.length - 64 * 1024);
            sb.append(new String(data, from, data.length - from, StandardCharsets.UTF_8));
        } catch (Throwable ignored) {}
        String secret = prefs.getString("controller_secret", "");
        String out = sb.toString();
        if (secret != null && secret.length() >= 8) out = out.replace(secret, "<redacted>");
        out = out.replace(LEGACY_SECRET, "<redacted>");
        return out;
    }

    String getLogsJson(String kind, int limit) {
        try {
            return stats.recentLogsJson(kind, limit).toString();
        } catch (Throwable t) {
            return "[]";
        }
    }

    String getHistoryJson(String range) {
        try {
            return stats.historyJson(range).toString();
        } catch (Throwable t) {
            return "{}";
        }
    }
}
