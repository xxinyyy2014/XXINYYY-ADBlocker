package com.xxinyyy.adblocker;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.concurrent.TimeUnit;

final class RootShell {
    private static final String[] PATHS = {
        "/system/bin/su", "/system/xbin/su", "/sbin/su", "/debug_ramdisk/su",
        "/vendor/bin/su", "/data/adb/ksu/bin/su", "/data/adb/magisk/su", "/su/bin/su"
    };
    private static final long DEFAULT_TIMEOUT_SECONDS = 60;

    private RootShell() {}

    static String run(String command) {
        return run(command, DEFAULT_TIMEOUT_SECONDS);
    }

    /**
     * Run a root command with a hard timeout. Output is drained on a
     * separate thread so a chatty command cannot deadlock on a full pipe,
     * and a su prompt nobody answers cannot block the caller forever.
     * Failures are reported in-band as a trailing "ROOT_ERROR ..." line,
     * which existing callers already check for.
     */
    static String run(String command, long timeoutSeconds) {
        Process process = null;
        for (String path : PATHS) {
            try {
                process = new ProcessBuilder(path, "-c", command)
                        .redirectErrorStream(true).start();
                break;
            } catch (Throwable ignored) {
            }
        }
        if (process == null) {
            return "ROOT_ERROR no su executable found";
        }
        final Process running = process;
        final StringBuilder out = new StringBuilder();
        Thread reader = new Thread(new Runnable() {
            @Override public void run() {
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(running.getInputStream()))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        synchronized (out) { out.append(line).append('\n'); }
                    }
                } catch (Throwable ignored) {
                }
            }
        }, "root-shell-reader");
        reader.setDaemon(true);
        reader.start();
        try {
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                reader.join(1000);
                synchronized (out) {
                    out.append("ROOT_ERROR timeout after ").append(timeoutSeconds).append("s\n");
                    return out.toString();
                }
            }
            reader.join(2000);
            int exit = process.exitValue();
            synchronized (out) {
                if (exit != 0) out.append("ROOT_ERROR exit ").append(exit).append('\n');
                return out.toString();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
            synchronized (out) {
                out.append("ROOT_ERROR interrupted\n");
                return out.toString();
            }
        } catch (Throwable t) {
            synchronized (out) {
                out.append("ROOT_ERROR ").append(t).append('\n');
                return out.toString();
            }
        }
    }

    static boolean isAvailable() {
        String out = run("id", 30);
        return out.contains("uid=0");
    }
}
