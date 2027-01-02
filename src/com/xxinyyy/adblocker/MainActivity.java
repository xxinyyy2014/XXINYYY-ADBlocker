package com.xxinyyy.adblocker;

import android.app.Activity;
import android.app.ActivityManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.Manifest;
import android.view.View;
import android.view.WindowInsetsController;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.ValueCallback;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.List;

public class MainActivity extends Activity {
    private static final int REQUEST_VPN = 1001;
    private static final int REQUEST_EXPORT_LOGS = 1003;
    private WebView webView;
    private boolean pageLoaded;
    private boolean pendingAutoUpdateCheck;
    // Set on the first MainActivity creation in this process. A static
    // flag survives rotation/recreation within the process, so those do
    // not count as cold starts; process death resets it.
    private static boolean coldStartUpdateCheckDone;
    private AdBlockEngine engine;

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // Match the saved theme before the WebView paints, so startup
        // does not flash the default dark-green background.
        String initialBg = initialBackgroundColor();
        getWindow().setBackgroundDrawable(new ColorDrawable(Color.parseColor(initialBg)));
        getWindow().setStatusBarColor(Color.parseColor(initialBg));
        getWindow().setNavigationBarColor(Color.parseColor(initialBg));
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        }

        engine = AdBlockEngine.get(this);
        engine.ensureAutoUpdateScheduled();
        if (engine.isKeepAlive()) startKeepAlive();
        applyRecentsPreference();
        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor(initialBg));
        webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setTextZoom(100);
        s.setMediaPlaybackRequiresUserGesture(false);
        webView.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView view, String url) {
                pageLoaded = true;
                if (pendingAutoUpdateCheck) {
                    pendingAutoUpdateCheck = false;
                    runAutoUpdateCheck();
                }
            }
        });
        webView.addJavascriptInterface(new Bridge(), "AndroidApp");
        setContentView(webView);
        webView.loadUrl("file:///android_asset/ui/index.html");
        // Every cold start checks for an update, in addition to the
        // daily first-open check in onResume.
        if (!coldStartUpdateCheckDone) {
            coldStartUpdateCheckDone = true;
            maybeAutoUpdateCheck(true);
        }
    }

    @Override protected void onDestroy() {
        if (webView != null) {
            webView.removeJavascriptInterface("AndroidApp");
            webView.destroy();
        }
        super.onDestroy();
    }

    @Override protected void onPause() {
        super.onPause();
        applyRecentsPreference();
    }

    @Override protected void onResume() {
        super.onResume();
        // Manually opening the app refreshes the keepalive
        // notification count immediately instead of waiting for the
        // next 1-minute tick.
        if (engine != null) engine.maybeRefreshKeepAliveNotification(true);
        maybeAutoUpdateCheck(false);
        if (engine != null && engine.mode().isEmpty() && !engine.isRootAvailable()) {
            new Thread(new Runnable() {
                @Override public void run() { engine.refreshRootAvailability(); }
            }).start();
        }
    }

    @Override protected void onStop() {
        super.onStop();
        applyRecentsPreference();
    }

    @Override public void onBackPressed() {
        if (webView == null) {
            finish();
            return;
        }
        webView.evaluateJavascript("window.dshHandleBack ? window.dshHandleBack() : false",
                new ValueCallback<String>() {
                    @Override public void onReceiveValue(String value) {
                        if (!"true".equals(value)) finish();
                    }
                });
    }

    // Auto update check: on every cold start, plus the first manual
    // open of each calendar day (onResume). A cold-start check also
    // records today's date so the following onResume does not repeat
    // it; warm re-entries on the same day do not re-check. The JS
    // side stays silent unless an update exists, and a dismissed
    // ("稍后") version is not re-shown that day. Manual check in
    // About stays available anytime.
    private void maybeAutoUpdateCheck(boolean coldStart) {
        try {
            android.content.SharedPreferences prefs =
                    getSharedPreferences("adblock", MODE_PRIVATE);
            String today = new java.text.SimpleDateFormat("yyyy-MM-dd",
                    java.util.Locale.US).format(new java.util.Date());
            if (!coldStart
                    && today.equals(prefs.getString("daily_update_last_date", ""))) return;
            prefs.edit().putString("daily_update_last_date", today).apply();
            if (pageLoaded) runAutoUpdateCheck();
            else pendingAutoUpdateCheck = true;
        } catch (Throwable ignored) {
        }
    }

    private void runAutoUpdateCheck() {
        if (webView == null) return;
        webView.evaluateJavascript(
                "window.dshDailyUpdateCheck && window.dshDailyUpdateCheck();", null);
    }

    private String initialBackgroundColor() {
        try {
            android.content.SharedPreferences prefs =
                    getSharedPreferences("adblock", MODE_PRIVATE);
            String mode = prefs.getString("theme_mode", "auto");
            boolean dark;
            if ("dark".equals(mode)) dark = true;
            else if ("light".equals(mode)) dark = false;
            else {
                int night = getResources().getConfiguration().uiMode
                        & android.content.res.Configuration.UI_MODE_NIGHT_MASK;
                dark = night == android.content.res.Configuration.UI_MODE_NIGHT_YES;
            }
            if (dark && prefs.getBoolean("theme_amoled", false)) return "#000000";
            return dark ? "#0E1512" : "#F5FAF6";
        } catch (Throwable ignored) {
            return "#0E1512";
        }
    }

    private String currentVersionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static int compareVersions(String left, String right) {
        String[] a = String.valueOf(left == null ? "" : left).replaceFirst("^[vV]", "").split("[^0-9]+");
        String[] b = String.valueOf(right == null ? "" : right).replaceFirst("^[vV]", "").split("[^0-9]+");
        int n = Math.max(a.length, b.length);
        for (int i = 0; i < n; i++) {
            int x = 0, y = 0;
            try { x = i < a.length && !a[i].isEmpty() ? Integer.parseInt(a[i]) : 0; } catch (Throwable ignored) {}
            try { y = i < b.length && !b[i].isEmpty() ? Integer.parseInt(b[i]) : 0; } catch (Throwable ignored) {}
            if (x != y) return x < y ? -1 : 1;
        }
        return 0;
    }

    private void applyRecentsPreference() {
        try {
            ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
            if (am == null) return;
            List<ActivityManager.AppTask> tasks = am.getAppTasks();
            if (tasks == null) return;
            boolean hide = engine != null && engine.isHideRecents();
            for (ActivityManager.AppTask task : tasks) {
                task.setExcludeFromRecents(hide);
            }
        } catch (Throwable ignored) {
        }
    }

    private void startKeepAlive() {
        try {
            startForegroundService(new Intent(this, KeepAliveService.class));
        } catch (Throwable ignored) {
        }
    }

    private void stopKeepAlive() {
        try {
            stopService(new Intent(this, KeepAliveService.class));
        } catch (Throwable ignored) {
        }
    }

    private void requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 1002);
        }
    }

    private void startVpnFlow() {
        if (!engine.isVpnMode()) return;
        prepareVpnAndStart();
    }

    private void prepareVpnAndStart() {
        if (!engine.isVpnMode()) return;
        try {
            Intent consent = VpnService.prepare(this);
            if (consent != null) {
                startActivityForResult(consent, REQUEST_VPN);
                return;
            }
        } catch (Throwable t) {
            Toast.makeText(this, "无法请求 VPN 授权", Toast.LENGTH_SHORT).show();
            return;
        }
        startTunnelService();
    }

    private void startTunnelService() {
        try {
            engine.clearVpnError();
            startForegroundService(new Intent(this, TunnelVpnService.class));
        } catch (Throwable t) {
            engine.reportVpnError("无法启动隧道服务");
        }
    }

    private void stopTunnelService() {
        try {
            Intent stop = new Intent(this, TunnelVpnService.class);
            stop.setAction(TunnelVpnService.ACTION_STOP);
            startService(stop);
        } catch (Throwable ignored) {
        }
    }

    private void openBatteryUnrestrictedSettings() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            if (pm != null && pm.isIgnoringBatteryOptimizations(getPackageName())) {
                // Already exempt: exemption cannot be revoked programmatically,
                // so open the system list where the user can change it.
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                return;
            }
            Intent intent = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName()));
            startActivity(intent);
        } catch (Throwable t) {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Throwable ignored) {
                Toast.makeText(this, "无法打开电池优化设置", Toast.LENGTH_SHORT).show();
            }
        }
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 1002 && grantResults.length > 0
                && grantResults[0] != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "未授予通知权限，后台锁定通知不会显示", Toast.LENGTH_LONG).show();
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQUEST_EXPORT_LOGS) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                final android.net.Uri uri = data.getData();
                new Thread(new Runnable() {
                    @Override public void run() {
                        boolean ok = false;
                        try (java.io.OutputStream out = getContentResolver().openOutputStream(uri)) {
                            if (out != null) {
                                out.write(engine.exportLogsText().getBytes("UTF-8"));
                                ok = true;
                            }
                        } catch (Throwable ignored) {
                        }
                        final boolean done = ok;
                        runOnUiThread(new Runnable() {
                            @Override public void run() {
                                Toast.makeText(MainActivity.this,
                                        done ? "日志已导出" : "日志导出失败",
                                        Toast.LENGTH_LONG).show();
                            }
                        });
                    }
                }).start();
            }
            return;
        }
        if (requestCode == REQUEST_VPN) {
            if (resultCode == RESULT_OK) {
                startTunnelService();
            } else {
                Toast.makeText(this, "未授权 VPN，隧道模式无法开启", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private class Bridge {
        @JavascriptInterface public String getState() {
            return engine.getStateJson();
        }
        @JavascriptInterface public String setEnabled(boolean enabled) {
            if (engine.isVpnMode()) {
                if (enabled) {
                    runOnUiThread(new Runnable() {
                        @Override public void run() { startVpnFlow(); }
                    });
                } else {
                    runOnUiThread(new Runnable() {
                        @Override public void run() { stopTunnelService(); }
                    });
                }
                return "{}";
            }
            engine.setEnabled(enabled);
            return "{}";
        }
        @JavascriptInterface public String setMode(String mode) {
            String result = engine.setMode(mode);
            if ("no_root".equals(result)) {
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        Toast.makeText(MainActivity.this, "未检测到 Root 权限，请在 KernelSU 中授权后重新检测", Toast.LENGTH_LONG).show();
                    }
                });
            } else if ("running".equals(result)) {
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        Toast.makeText(MainActivity.this, "请先关闭拦截，再切换运行模式", Toast.LENGTH_SHORT).show();
                    }
                });
            } else if ("legacy".equals(result)) {
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        Toast.makeText(MainActivity.this, "检测到旧版核心仍在运行，请重启手机后再试", Toast.LENGTH_LONG).show();
                    }
                });
            }
            return result;
        }
        @JavascriptInterface public String refreshRootCheck() {
            new Thread(new Runnable() {
                @Override public void run() { engine.refreshRootAvailability(); }
            }).start();
            return "{}";
        }
        @JavascriptInterface public String updateRules(String target) {
            engine.updateRules(target);
            return "{}";
        }
        @JavascriptInterface public String clearStats() {
            engine.clearStats();
            return "{}";
        }
        @JavascriptInterface public String clearLogs(String kind) {
            engine.clearLogs(kind);
            return "{}";
        }
        @JavascriptInterface public String setAutoUpdate(boolean enabled) {
            engine.setAutoUpdate(enabled);
            return "{}";
        }
        @JavascriptInterface public String setThemeMode(String mode) {
            engine.setThemeMode(mode);
            return "{}";
        }
        @JavascriptInterface public String setAmoled(boolean on) {
            engine.setAmoled(on);
            return "{}";
        }
        @JavascriptInterface public String setAccent(String accent) {
            engine.setAccent(accent);
            return "{}";
        }
        @JavascriptInterface public String getLogs(String kind, int limit) {
            return engine.getLogsJson(kind, limit);
        }
        @JavascriptInterface public String getHistory(String range) {
            return engine.getHistoryJson(range);
        }
        @JavascriptInterface public String setHideRecents(final boolean enabled) {
            engine.setHideRecents(enabled);
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    applyRecentsPreference();
                    Toast.makeText(MainActivity.this, enabled ? "后台隐藏已开启" : "后台隐藏已关闭", Toast.LENGTH_SHORT).show();
                }
            });
            return "{}";
        }
        @JavascriptInterface public String setKeepAlive(final boolean enabled) {
            engine.setKeepAlive(enabled);
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    if (enabled) {
                        requestNotificationPermissionIfNeeded();
                        startKeepAlive();
                        Toast.makeText(MainActivity.this, "后台锁定已开启", Toast.LENGTH_SHORT).show();
                    } else {
                        stopKeepAlive();
                        Toast.makeText(MainActivity.this, "后台锁定已关闭", Toast.LENGTH_SHORT).show();
                    }
                }
            });
            return "{}";
        }
        @JavascriptInterface public String setKeepAliveShowToday(boolean enabled) {
            engine.setKeepAliveShowToday(enabled);
            return "{}";
        }
        @JavascriptInterface public String requestBatteryUnrestricted() {
            runOnUiThread(new Runnable() {
                @Override public void run() { openBatteryUnrestrictedSettings(); }
            });
            return "{}";
        }
        @JavascriptInterface public String exportLogs() {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try {
                        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
                        intent.addCategory(Intent.CATEGORY_OPENABLE);
                        intent.setType("text/plain");
                        String stamp = new java.text.SimpleDateFormat(
                                "yyyyMMdd-HHmmss", java.util.Locale.CHINA)
                                .format(new java.util.Date());
                        intent.putExtra(Intent.EXTRA_TITLE,
                                "xxinyyy-adblocker-log-" + stamp + ".txt");
                        startActivityForResult(intent, REQUEST_EXPORT_LOGS);
                    } catch (Throwable ignored) {
                        Toast.makeText(MainActivity.this, "无法打开文件选择器", Toast.LENGTH_SHORT).show();
                    }
                }
            });
            return "{}";
        }
        @JavascriptInterface public String setStoreLogs(boolean enabled) {
            engine.setStoreLogs(enabled);
            return "{}";
        }
        @JavascriptInterface public void openUrl(final String url) {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try {
                        Uri uri = Uri.parse(url == null ? "" : url);
                        if (!"https".equals(uri.getScheme()) || !"github.com".equals(uri.getHost())) {
                            Toast.makeText(MainActivity.this, "不支持的链接", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        startActivity(new Intent(Intent.ACTION_VIEW, uri));
                    } catch (Throwable ignored) {
                        Toast.makeText(MainActivity.this, "无法打开浏览器", Toast.LENGTH_SHORT).show();
                    }
                }
            });
        }
        @JavascriptInterface public void checkAppUpdate() {
            checkAppUpdateInternal(false);
        }
        @JavascriptInterface public void checkAppUpdateAuto() {
            checkAppUpdateInternal(true);
        }
        private void checkAppUpdateInternal(final boolean auto) {
            new Thread(new Runnable() {
                @Override public void run() {
                    final String current = currentVersionName();
                    JSONObject result = new JSONObject();
                    try {
                        result.put("current", current);
                        result.put("auto", auto);
                        HttpURLConnection c = null;
                        try {
                            c = (HttpURLConnection) new URL(
                                    "https://api.github.com/repos/xxinyyy2014/XXINYYY-ADBlocker/releases/latest").openConnection();
                            c.setConnectTimeout(5000);
                            c.setReadTimeout(8000);
                            c.setRequestProperty("Accept", "application/vnd.github+json");
                            c.setRequestProperty("User-Agent", "XXINYYY-ADBlocker/" + current);
                            int code = c.getResponseCode();
                            if (code != 200) throw new Exception("HTTP " + code);
                            StringBuilder body = new StringBuilder();
                            try (BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), "UTF-8"))) {
                                String line;
                                while ((line = br.readLine()) != null) body.append(line).append('\n');
                            }
                            JSONObject release = new JSONObject(body.toString());
                            String tag = release.optString("tag_name", "");
                            String latest = tag.replaceFirst("^[vV]", "");
                            String releaseUrl = release.optString("html_url", "");
                            String apkUrl = "";
                            JSONArray assets = release.optJSONArray("assets");
                            if (assets != null) {
                                for (int i = 0; i < assets.length(); i++) {
                                    JSONObject asset = assets.optJSONObject(i);
                                    if (asset == null) continue;
                                    String name = asset.optString("name", "");
                                    if ("XXINYYY-ADBlocker.apk".equals(name)) {
                                        apkUrl = asset.optString("browser_download_url", "");
                                        break;
                                    }
                                    if (apkUrl.isEmpty() && name.endsWith(".apk")) {
                                        apkUrl = asset.optString("browser_download_url", "");
                                    }
                                }
                            }
                            result.put("latest", latest);
                            result.put("releaseUrl", releaseUrl);
                            result.put("apkUrl", apkUrl);
                            result.put("available", !latest.isEmpty() && compareVersions(latest, current) > 0);
                            String notes = release.optString("body", "");
                            if (notes.length() > 600) notes = notes.substring(0, 600) + "…";
                            result.put("notes", notes);
                            result.put("error", "");
                        } finally {
                            if (c != null) c.disconnect();
                        }
                    } catch (Throwable t) {
                        try {
                            result.put("current", current);
                            result.put("latest", "");
                            result.put("available", false);
                            result.put("error", "检查更新失败");
                        } catch (Throwable ignored) {
                        }
                    }
                    final String payload = result.toString();
                    runOnUiThread(new Runnable() {
                        @Override public void run() {
                            if (webView == null) return;
                            webView.evaluateJavascript(
                                    "window.dshUpdateResult && window.dshUpdateResult(" + JSONObject.quote(payload) + ");",
                                    null);
                        }
                    });
                }
            }).start();
        }
        @JavascriptInterface public void setSystemBars(final String bg, final String nav, final boolean lightIcons) {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    try {
                        int bgColor = Color.parseColor(bg);
                        int navColor = Color.parseColor(nav);
                        getWindow().setStatusBarColor(bgColor);
                        getWindow().setNavigationBarColor(navColor);
                        getWindow().setBackgroundDrawable(new ColorDrawable(bgColor));
                        if (webView != null) webView.setBackgroundColor(bgColor);
                        if (Build.VERSION.SDK_INT >= 30) {
                            WindowInsetsController controller = getWindow().getInsetsController();
                            if (controller != null) {
                                int appearance = lightIcons
                                        ? WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                                        : 0;
                                int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                                controller.setSystemBarsAppearance(appearance, mask);
                            }
                        } else {
                            getWindow().getDecorView().setSystemUiVisibility(lightIcons
                                    ? View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                                    : 0);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
        }
    }
}
