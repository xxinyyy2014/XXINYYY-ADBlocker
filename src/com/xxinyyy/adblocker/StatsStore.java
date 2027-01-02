package com.xxinyyy.adblocker;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

class StatsStore {
    static class Event {
        final long ts;
        final String domain;
        final String rule;
        Event(long ts, String domain, String rule) {
            this.ts = ts; this.domain = domain; this.rule = rule;
        }
    }

    private static final long DAY = 24L * 60L * 60L * 1000L;
    private static final int BLOCK_LOG_DAYS = 3;
    private static final int APP_LOG_DAYS = 30;
    private static final int BLOCK_LOG_LIMIT = 50000;
    private static final int APP_LOG_LIMIT = 2000;

    private final Helper helper;
    private final SimpleDateFormat timeFormat = new SimpleDateFormat("MM-dd HH:mm", Locale.CHINA);
    private final SimpleDateFormat fullFormat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA);
    private long lastPrune;
    private JSONObject cachedSummary;
    private long cachedSummaryAt;
    private volatile boolean logsEnabled = true;

    StatsStore(Context context) {
        helper = new Helper(context.getApplicationContext());
        try {
            SQLiteDatabase db = helper.getWritableDatabase();
            // Existing installs predate this index; create it once here
            // (IF NOT EXISTS makes repeat calls cheap no-ops).
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_logs_kind_ts ON logs(kind, ts)");
            maybePrune(db);
        } catch (Throwable ignored) {}
    }

    void setLogsEnabled(boolean enabled) {
        logsEnabled = enabled;
    }

    private static class Helper extends SQLiteOpenHelper {
        Helper(Context context) {
            super(context, "adblock_stats.db", null, 2);
        }
        @Override public void onCreate(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE events (id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER NOT NULL, domain TEXT NOT NULL, rule TEXT NOT NULL)");
            db.execSQL("CREATE INDEX idx_events_ts ON events(ts)");
            db.execSQL("CREATE INDEX idx_events_domain ON events(domain)");
            createLogs(db);
        }
        @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
            if (oldVersion < 2) createLogs(db);
        }
        private void createLogs(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE IF NOT EXISTS logs (id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER NOT NULL, kind TEXT NOT NULL, title TEXT NOT NULL, detail TEXT NOT NULL, url TEXT NOT NULL, result TEXT NOT NULL)");
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_logs_ts ON logs(ts)");
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_logs_kind ON logs(kind, id)");
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_logs_kind_ts ON logs(kind, ts)");
        }
    }

    synchronized void addEvents(List<Event> events) {
        if (events == null || events.isEmpty()) return;
        cachedSummary = null;
        boolean saveLogs = logsEnabled;
        SQLiteDatabase db = helper.getWritableDatabase();
        db.beginTransaction();
        try {
            for (Event e : events) {
                ContentValues v = new ContentValues();
                v.put("ts", e.ts);
                v.put("domain", e.domain);
                v.put("rule", e.rule);
                db.insert("events", null, v);
                if (saveLogs) {
                    ContentValues l = new ContentValues();
                    l.put("ts", e.ts);
                    l.put("kind", "block");
                    l.put("title", e.domain);
                    l.put("detail", e.rule);
                    l.put("url", "");
                    l.put("result", "拒绝");
                    db.insert("logs", null, l);
                }
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        maybePrune(db);
    }

    synchronized void addLog(String kind, String title, String detail, String url, String result) {
        if (!logsEnabled) return;
        SQLiteDatabase db = helper.getWritableDatabase();
        ContentValues l = new ContentValues();
        l.put("ts", System.currentTimeMillis());
        l.put("kind", kind);
        l.put("title", title == null ? "" : title);
        l.put("detail", detail == null ? "" : detail);
        l.put("url", url == null ? "" : url);
        l.put("result", result == null ? "" : result);
        db.insert("logs", null, l);
        maybePrune(db);
    }

    private void maybePrune(SQLiteDatabase db) {
        long now = System.currentTimeMillis();
        if (now - lastPrune < 60000L) return;
        lastPrune = now;
        try {
            db.beginTransaction();
            try {
                db.delete("logs", "kind = ? AND ts < ?", new String[]{"block", String.valueOf(now - BLOCK_LOG_DAYS * DAY)});
                pruneToLimit(db, "kind = ?", new String[]{"block"}, BLOCK_LOG_LIMIT);
                db.delete("logs", "kind IN ('app','rule') AND ts < ?", new String[]{String.valueOf(now - APP_LOG_DAYS * DAY)});
                pruneToLimit(db, "kind IN ('app','rule')", new String[]{}, APP_LOG_LIMIT);
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Keep only the newest {@code limit} rows matching {@code where}.
     * Finds the id of the oldest row to keep via the (kind, id) index
     * (one index walk, no materialized NOT IN list over 50k rows),
     * then batch-deletes everything older in a single statement.
     */
    private void pruneToLimit(SQLiteDatabase db, String where, String[] args, int limit) {
        Cursor c = db.rawQuery(
                "SELECT id FROM logs WHERE " + where + " ORDER BY id DESC LIMIT 1 OFFSET " + (limit - 1), args);
        long keepFromId;
        try {
            if (!c.moveToFirst()) return;
            keepFromId = c.getLong(0);
        } finally { c.close(); }
        String[] delArgs = new String[args.length + 1];
        System.arraycopy(args, 0, delArgs, 0, args.length);
        delArgs[args.length] = String.valueOf(keepFromId);
        db.delete("logs", where + " AND id < ?", delArgs);
    }

    synchronized void clear() {
        cachedSummary = null;
        helper.getWritableDatabase().delete("events", null, null);
    }

    synchronized void clearLogs(String kind) {
        SQLiteDatabase db = helper.getWritableDatabase();
        if (kind == null || kind.isEmpty() || "all".equals(kind)) {
            db.delete("logs", null, null);
        } else {
            db.delete("logs", "kind = ?", new String[]{kind});
        }
    }

    private static long dayStart(int daysAgo) {
        Calendar c = Calendar.getInstance();
        c.set(Calendar.HOUR_OF_DAY, 0);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        c.add(Calendar.DAY_OF_YEAR, -daysAgo);
        return c.getTimeInMillis();
    }

    private static long monthStartMillis() {
        Calendar c = Calendar.getInstance();
        c.set(Calendar.DAY_OF_MONTH, 1);
        c.set(Calendar.HOUR_OF_DAY, 0);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c.getTimeInMillis();
    }

    private long count(String where, String[] args) {
        Cursor c = helper.getReadableDatabase().rawQuery("SELECT COUNT(*) FROM events" + (where == null ? "" : " WHERE " + where), args);
        try { return c.moveToFirst() ? c.getLong(0) : 0L; } finally { c.close(); }
    }

    synchronized long todayCount() {
        try {
            return count("ts >= ? AND ts < ?",
                    new String[]{String.valueOf(dayStart(0)), String.valueOf(dayStart(-1))});
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    synchronized JSONObject summaryJson() throws Exception {
        // The UI polls state every few seconds; serving a short-lived
        // cache keeps that from turning into dozens of SQL queries.
        long now = System.currentTimeMillis();
        if (cachedSummary != null && now - cachedSummaryAt < 5000L) return cachedSummary;
        JSONObject result = buildSummaryJson();
        cachedSummary = result;
        cachedSummaryAt = now;
        return result;
    }

    private JSONObject buildSummaryJson() throws Exception {
        long todayStart = dayStart(0);
        long tomorrowStart = dayStart(-1);
        long weekStart = dayStart(6);
        long monthStart = monthStartMillis();

        JSONObject s = new JSONObject();
        s.put("today", count("ts >= ? AND ts < ?", new String[]{String.valueOf(todayStart), String.valueOf(tomorrowStart)}));
        s.put("total", count(null, null));
        s.put("month", count("ts >= ? AND ts < ?", new String[]{String.valueOf(monthStart), String.valueOf(tomorrowStart)}));
        long weekCount = count("ts >= ?", new String[]{String.valueOf(weekStart)});
        s.put("week", weekCount);
        s.put("avg", Math.round(weekCount / 7.0));

        // One GROUP BY query for the last 30 days instead of 37 COUNTs.
        HashMap<String, Long> byDay = new HashMap<String, Long>();
        Cursor dc = helper.getReadableDatabase().rawQuery(
                "SELECT strftime('%Y-%m-%d', ts / 1000, 'unixepoch', 'localtime') AS d, COUNT(*) AS c "
                        + "FROM events WHERE ts >= ? AND ts < ? GROUP BY d",
                new String[]{String.valueOf(dayStart(29)), String.valueOf(tomorrowStart)});
        try {
            while (dc.moveToNext()) byDay.put(dc.getString(0), dc.getLong(1));
        } finally { dc.close(); }
        SimpleDateFormat dateKey = new SimpleDateFormat("yyyy-MM-dd", Locale.CHINA);
        SimpleDateFormat dateLabel = new SimpleDateFormat("MM-dd", Locale.CHINA);

        JSONArray days = new JSONArray();
        for (int i = 6; i >= 0; i--) {
            long a = dayStart(i);
            JSONObject d = new JSONObject();
            d.put("label", dateLabel.format(new Date(a)));
            Long n = byDay.get(dateKey.format(new Date(a)));
            d.put("count", n == null ? 0L : n);
            days.put(d);
        }
        s.put("days", days);

        JSONArray days30 = new JSONArray();
        for (int i = 29; i >= 0; i--) {
            long a = dayStart(i);
            JSONObject d = new JSONObject();
            d.put("date", dateKey.format(new Date(a)));
            d.put("label", dateLabel.format(new Date(a)));
            Long n = byDay.get(dateKey.format(new Date(a)));
            d.put("count", n == null ? 0L : n);
            days30.put(d);
        }
        s.put("days30", days30);

        JSONArray top = new JSONArray();
        Cursor tc = helper.getReadableDatabase().rawQuery(
                "SELECT domain, COUNT(*) c FROM events GROUP BY domain ORDER BY c DESC LIMIT 10", null);
        try {
            while (tc.moveToNext()) {
                JSONObject o = new JSONObject();
                o.put("domain", tc.getString(0));
                o.put("count", tc.getLong(1));
                top.put(o);
            }
        } finally { tc.close(); }
        s.put("top", top);

        s.put("topToday", topDomains(todayStart, tomorrowStart));
        s.put("topMonth", topDomains(monthStart, tomorrowStart));

        LinkedHashMap<String, long[]> ruleMap = new LinkedHashMap<String, long[]>();
        ruleMap.put("AWAvenue", new long[3]);
        ruleMap.put("anti-AD", new long[3]);
        ruleMap.put("小报告", new long[3]);
        collectRuleCounts(ruleMap, "ts >= ? AND ts < ?", new String[]{String.valueOf(todayStart), String.valueOf(tomorrowStart)}, 0);
        collectRuleCounts(ruleMap, "ts >= ? AND ts < ?", new String[]{String.valueOf(monthStart), String.valueOf(tomorrowStart)}, 1);
        collectRuleCounts(ruleMap, null, null, 2);
        JSONArray byRule = new JSONArray();
        for (Map.Entry<String, long[]> e : ruleMap.entrySet()) {
            JSONObject o = new JSONObject();
            o.put("name", e.getKey());
            o.put("today", e.getValue()[0]);
            o.put("month", e.getValue()[1]);
            o.put("total", e.getValue()[2]);
            byRule.put(o);
        }
        s.put("byRule", byRule);

        JSONArray recent = new JSONArray();
        Cursor rc = helper.getReadableDatabase().rawQuery(
                "SELECT ts, domain, rule FROM events ORDER BY ts DESC LIMIT 12", null);
        try {
            while (rc.moveToNext()) {
                JSONObject o = new JSONObject();
                o.put("time", timeFormat.format(new Date(rc.getLong(0))));
                o.put("domain", rc.getString(1));
                o.put("rule", rc.getString(2));
                recent.put(o);
            }
        } finally { rc.close(); }
        s.put("recent", recent);
        return s;
    }

    synchronized JSONObject historyJson(String range) throws Exception {
        int days = "month".equals(range) ? 30 : ("year".equals(range) ? 365 : 7);
        long start = dayStart(days - 1);
        long end = dayStart(-1);
        HashMap<String, Long> counts = new HashMap<String, Long>();
        Cursor c = helper.getReadableDatabase().rawQuery(
                "SELECT strftime('%Y-%m-%d', ts / 1000, 'unixepoch', 'localtime') AS d, COUNT(*) AS c FROM events WHERE ts >= ? AND ts < ? GROUP BY d",
                new String[]{String.valueOf(start), String.valueOf(end)});
        try {
            while (c.moveToNext()) {
                counts.put(c.getString(0), c.getLong(1));
            }
        } finally { c.close(); }
        SimpleDateFormat dateKey = new SimpleDateFormat("yyyy-MM-dd", Locale.CHINA);
        SimpleDateFormat dateLabel = new SimpleDateFormat("MM-dd", Locale.CHINA);
        JSONArray points = new JSONArray();
        long total = 0;
        for (int i = days - 1; i >= 0; i--) {
            long a = dayStart(i);
            String key = dateKey.format(new Date(a));
            Long n = counts.get(key);
            long count = n == null ? 0L : n;
            total += count;
            JSONObject p = new JSONObject();
            p.put("date", key);
            p.put("label", dateLabel.format(new Date(a)));
            p.put("count", count);
            points.put(p);
        }
        JSONObject result = new JSONObject();
        result.put("range", days == 7 ? "week" : (days == 30 ? "month" : "year"));
        result.put("days", days);
        result.put("total", total);
        result.put("avg", Math.round(total / (double) days));
        result.put("points", points);
        return result;
    }

    private JSONArray topDomains(long from, long to) throws Exception {
        JSONArray arr = new JSONArray();
        Cursor c = helper.getReadableDatabase().rawQuery(
                "SELECT domain, COUNT(*) c FROM events WHERE ts >= ? AND ts < ? GROUP BY domain ORDER BY c DESC LIMIT 10",
                new String[]{String.valueOf(from), String.valueOf(to)});
        try {
            while (c.moveToNext()) {
                JSONObject o = new JSONObject();
                o.put("domain", c.getString(0));
                o.put("count", c.getLong(1));
                arr.put(o);
            }
        } finally { c.close(); }
        return arr;
    }

    private void collectRuleCounts(Map<String, long[]> map, String where, String[] args, int period) {
        Cursor c = helper.getReadableDatabase().rawQuery(
                "SELECT rule, COUNT(*) c FROM events" + (where == null ? "" : " WHERE " + where) + " GROUP BY rule", args);
        try {
            while (c.moveToNext()) {
                String name = ruleLabel(c.getString(0));
                long[] values = map.get(name);
                if (values == null) { values = new long[3]; map.put(name, values); }
                values[period] += c.getLong(1);
            }
        } finally { c.close(); }
    }

    private String ruleLabel(String rule) {
        if (rule == null) return "其他";
        if (rule.contains("awa")) return "AWAvenue";
        if (rule.contains("anti")) return "anti-AD";
        if (rule.contains("xbg")) return "小报告";
        return rule;
    }

    synchronized JSONArray recentLogsJson(String kind, int limit) throws Exception {
        if (limit <= 0 || limit > 600) limit = 300;
        SQLiteDatabase db = helper.getReadableDatabase();
        Cursor c;
        if (kind == null || kind.isEmpty() || "all".equals(kind)) {
            c = db.rawQuery("SELECT ts, kind, title, detail, url, result FROM logs ORDER BY id DESC LIMIT " + limit, null);
        } else {
            c = db.rawQuery("SELECT ts, kind, title, detail, url, result FROM logs WHERE kind = ? ORDER BY id DESC LIMIT " + limit,
                    new String[]{kind});
        }
        JSONArray arr = new JSONArray();
        try {
            while (c.moveToNext()) {
                JSONObject o = new JSONObject();
                o.put("time", fullFormat.format(new Date(c.getLong(0))));
                o.put("kind", c.getString(1));
                o.put("title", c.getString(2));
                o.put("detail", c.getString(3));
                o.put("url", c.getString(4));
                o.put("result", c.getString(5));
                arr.put(o);
            }
        } finally { c.close(); }
        return arr;
    }
}
