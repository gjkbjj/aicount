package com.gakiji.aiaccount;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;

import org.json.JSONObject;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;

public final class PluginProvider extends ContentProvider {
    @Override public boolean onCreate() { return true; }

    @Override public Bundle call(String method, String id, Bundle data) {
        if (!"ingest_v1".equals(method) || id == null || !id.matches("[a-z0-9][a-z0-9._-]{0,63}")) {
            throw new IllegalArgumentException("Invalid plugin call");
        }
        var context = getContext();
        String caller = getCallingPackage();
        try {
            Plugins.Plugin plugin = Plugins.find(context, id);
            if (plugin == null || plugin.http() || !Plugins.enabled(context, id) || caller == null
                    || !caller.equals(plugin.packageName())
                    || !context.getPackageManager().hasSigningCertificate(caller, plugin.certificate(),
                        PackageManager.CERT_INPUT_SHA256)) {
                throw new SecurityException("Plugin is not authorized");
            }
            String binding = id + ":" + caller + ":" + java.util.HexFormat.of().formatHex(plugin.certificate());
            String payload = data == null ? "" : data.getString("payload", "");
            Plugins.require(payload.length() <= 100_000, "Plugin payload exceeds size limit");
            var message = new JSONObject(payload);
            Plugins.require("CNY".equals(message.getString("currency")), "Only CNY is supported");
            Long balance = message.has("balanceCents") ? cents(message, "balanceCents", true) : null;
            var input = message.getJSONArray("transactions");
            Plugins.require(input.length() <= 500, "Too many transactions");
            var rows = new ArrayList<Ledger.CampusRow>();
            var ids = new HashSet<String>();
            for (int i = 0; i < input.length(); i++) {
                var row = input.getJSONObject(i);
                String rowId = row.getString("id");
                String merchant = row.getString("merchant").strip();
                String time = row.getString("time");
                LocalDateTime.parse(time, Plugins.TIME);
                int direction = switch (row.getString("direction")) {
                    case "income" -> 1;
                    case "expense" -> -1;
                    default -> throw new IllegalArgumentException("Invalid direction");
                };
                String category = row.optString("category", Categories.fallback(direction));
                Plugins.require(!merchant.isBlank() && merchant.length() <= 80 && !rowId.isBlank()
                        && rowId.length() <= 128 && ids.add(rowId)
                        && Categories.forDirection(direction).containsKey(category), "Invalid plugin transaction");
                var bill = new Bill("plugin:" + binding, "tx:" + rowId, cents(row, "cents", false),
                        direction, merchant, "", "", time, false);
                rows.add(new Ledger.CampusRow(bill, category));
            }
            int imported;
            long identity = Binder.clearCallingIdentity();
            try {
                synchronized (Plugins.class) {
                    if (!Plugins.enabled(context, id)) throw new SecurityException("Plugin is disabled");
                    imported = Ledger.get(context).ingestPlugin(binding, plugin.name(), balance, "", "", rows);
                    Plugins.prefs(context).edit().putString("status:" + id,
                            "已导入 " + imported + " 笔 · " + LocalDateTime.now().format(Plugins.TIME)).apply();
                }
                BillService.changed(context);
            } finally {
                Binder.restoreCallingIdentity(identity);
            }
            Bundle result = new Bundle();
            result.putInt("imported", imported);
            return result;
        } catch (SecurityException | IllegalArgumentException error) {
            throw error;
        } catch (Exception error) {
            throw new IllegalArgumentException("Invalid plugin data", error);
        }
    }

    private static long cents(JSONObject row, String key, boolean balance) throws Exception {
        Object raw = row.get(key);
        Plugins.require(raw instanceof Integer || raw instanceof Long, "Expected integer amount");
        long amount = ((Number) raw).longValue();
        Plugins.require(amount >= (balance ? -CampusSyncProvider.MAX_CENTS : 1)
                && amount <= CampusSyncProvider.MAX_CENTS, "Amount out of range");
        return amount;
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
