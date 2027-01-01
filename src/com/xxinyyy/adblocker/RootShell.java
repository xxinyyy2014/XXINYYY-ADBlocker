package com.xxinyyy.adblocker;

import java.io.BufferedReader;
import java.io.InputStreamReader;

final class RootShell {
    private static final String[] PATHS = {
        "/system/bin/su", "/system/xbin/su", "/sbin/su", "/debug_ramdisk/su",
        "/vendor/bin/su", "/data/adb/ksu/bin/su", "/data/adb/magisk/su", "/su/bin/su"
    };

    private RootShell() {}

    static String run(String command) {
        StringBuilder out = new StringBuilder();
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
        try {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
                String line;
                while ((line = reader.readLine()) != null) out.append(line).append('\n');
            }
            process.waitFor();
        } catch (Throwable t) {
            out.append("ROOT_ERROR ").append(t).append('\n');
        }
        return out.toString();
    }

    static boolean isAvailable() {
        String out = run("id");
        return out.contains("uid=0");
    }
}
