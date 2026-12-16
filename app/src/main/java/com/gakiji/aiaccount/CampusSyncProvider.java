package com.gakiji.aiaccount;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;

import org.json.JSONArray;
import org.json.JSONException;

import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.HashSet;

public final class CampusSyncProvider extends ContentProvider {
    static final String SOURCE = "com.gakiji.isicnu";
    static final long MAX_CENTS = 99_999_999_999L;
    private static final String PERMISSION = "com.gakiji.aiaccount.permission.CAMPUS_SYNC";
    private static final String CHANNEL = "campus_sync";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")
            .withResolverStyle(ResolverStyle.STRICT);

    @Override public boolean onCreate() { return true; }

    @Override public Bundle call(String method, String key, Bundle data) {
        Context context = getContext();
        context.enforceCallingPermission(PERMISSION, "Campus sync requires the app signature");
        if (!SOURCE.equals(getCallingPackage())) throw new SecurityException("Unexpected campus sync caller");
        if (!Plugins.enabled(context, Plugins.CAMPUS)) throw new SecurityException("Campus plugin is disabled");
        if (key == null || !key.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("Invalid wallet key");

        Ledger ledger = Ledger.get(context);
        Bundle result = new Bundle();
        if ("checkpoint_v1".equals(method)) {
            result.putString("month", ledger.campusMonth(key));
            return result;
        }
        if (!"import_v1".equals(method) || data == null) throw new IllegalArgumentException("Invalid campus sync request");

        String month = YearMonth.parse(data.getString("month", "")).toString();
        String from = YearMonth.parse(data.getString("from", "")).toString();
        long balance = data.getLong("balance", Long.MIN_VALUE);
        int skipped = data.getInt("skipped", -1);
        String payload = data.getString("rows", "");
        if (from.compareTo(month) > 0 || balance < -MAX_CENTS || balance > MAX_CENTS
                || skipped < 0 || payload.length() > 300_000) {
            throw new IllegalArgumentException("Invalid campus snapshot");
        }

        var rows = new ArrayList<Ledger.CampusRow>();
        var ids = new HashSet<String>();
        try {
            var input = new JSONArray(payload);
            for (int i = 0; i < input.length(); i++) {
                var row = input.getJSONObject(i);
                String id = row.getString("id");
                String title = row.getString("title");
                String time = row.getString("time");
                String tradeMonth = YearMonth.from(LocalDateTime.parse(time, TIME)).toString();
                long cents = row.getLong("cents");
                String kind = row.getString("kind");
                int direction = switch (kind) {
                    case "expense" -> -1;
                    // 圈存是从别的账户转到一卡通，钱离开转出账户、进一卡通。
                    case "recharge" -> -1;
                    case "income", "refund" -> 1;
                    default -> throw new IllegalArgumentException("Invalid campus transaction type");
                };
                if (!id.matches("[A-Za-z0-9_-]{1,128}") || !ids.add(id)
                        || title.isBlank() || title.length() > 256 || cents < 1 || cents > MAX_CENTS
                        || tradeMonth.compareTo(from) < 0 || tradeMonth.compareTo(month) > 0) {
                    throw new IllegalArgumentException("Invalid campus transaction");
                }
                var bill = new Bill(SOURCE, key + ":" + id, cents, direction, title,
                        "recharge".equals(kind) ? "" : "一卡通", "", time, false);
                String category = switch (kind) {
                    case "expense" -> "food";
                    case "refund" -> Categories.REFUND;
                    // 圈存的转出账户要在待确认里由用户补，先不猜。
                    case "recharge" -> Categories.TRANSFER;
                    default -> Categories.fallback(direction);
                };
                rows.add(new Ledger.CampusRow(bill, category));
            }
        } catch (JSONException error) {
            throw new IllegalArgumentException("Invalid campus transactions", error);
        }

        int imported;
        synchronized (Plugins.class) {
            if (!Plugins.enabled(context, Plugins.CAMPUS)) throw new SecurityException("Campus plugin is disabled");
            imported = ledger.importCampus(key, month, balance, rows);
        }
        long identity = android.os.Binder.clearCallingIdentity();
        try {
            BillService.changed(context);
            if (imported > 0) notifySync(context, imported, skipped);
        } finally {
            android.os.Binder.restoreCallingIdentity(identity);
        }
        result.putInt("imported", imported);
        return result;
    }

    private static void notifySync(Context context, int count, int skipped) {
        var manager = context.getSystemService(NotificationManager.class);
        if (!manager.areNotificationsEnabled()) return;
        manager.createNotificationChannel(new NotificationChannel(CHANNEL, "一卡通同步", NotificationManager.IMPORTANCE_LOW));
        var notification = new Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_ledger)
                .setContentTitle("一卡通已同步 " + count + " 笔")
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .setAutoCancel(true);
        if (skipped > 0) notification.setContentText(skipped + " 笔交易未识别，未入账");
        try {
            manager.notify(CHANNEL, 1, notification.build());
        } catch (SecurityException ignored) {
            // Notification permission can be revoked after the ledger transaction commits.
        }
    }

    @Override public String getType(Uri uri) { return null; }
    @Override public Cursor query(Uri uri, String[] columns, String selection, String[] args, String order) {
        throw new UnsupportedOperationException();
    }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) {
        throw new UnsupportedOperationException();
    }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
}
