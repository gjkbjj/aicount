package com.gakiji.aiaccount;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;

import javax.net.ssl.HttpsURLConnection;

final class Plugins {
    static final String CAMPUS = "isicnu.campus";
    static final String DEEPSEEK = "deepseek.balance";
    static final int MAX_FILE = 32 * 1024;
    static final int JOB = 7401;
    private static final int KEY_SCOPE = 70;
    private static final String PREFIX = "manifest:";
    private static final java.util.concurrent.ConcurrentHashMap<String, Object> QUERY_LOCKS =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final String DEEPSEEK_JSON = """
            {"schemaVersion":1,"id":"deepseek.balance","name":"DeepSeek 余额","type":"http_balance",
             "request":{"method":"GET","url":"https://api.deepseek.com/user/balance","auth":"bearer"},
             "response":{"listPath":"balance_infos","currencyField":"currency","balanceField":"total_balance"}}
            """;
    static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss", Locale.ROOT)
            .withResolverStyle(java.time.format.ResolverStyle.STRICT);

    record Plugin(String id, String name, URI url, boolean bearer, String listPath, String currencyField,
                  String balanceField, String packageName, byte[] certificate) {
        boolean http() { return url != null; }
    }

    static Plugin parse(String json) throws Exception {
        require(json.getBytes(StandardCharsets.UTF_8).length <= MAX_FILE, "插件文件超过 32 KiB");
        JSONObject value = new JSONObject(json);
        require(value.getInt("schemaVersion") == 1, "不支持此协议版本");
        String id = value.getString("id");
        String name = value.getString("name").strip();
        require(id.matches("[a-z0-9][a-z0-9._-]{0,63}") && !id.equals(CAMPUS), "插件 ID 无效");
        require(!name.isBlank() && name.length() <= 50, "插件名称无效");
        return switch (value.getString("type")) {
            case "http_balance" -> {
                var request = value.getJSONObject("request");
                var response = value.getJSONObject("response");
                URI uri = URI.create(request.getString("url"));
                String auth = request.getString("auth");
                require("GET".equals(request.getString("method")) && (auth.equals("bearer") || auth.equals("none")),
                        "仅支持 GET 和 bearer/none 认证");
                require("https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null
                        && uri.getFragment() == null && (uri.getPort() == -1 || uri.getPort() == 443)
                        && uri.toString().length() <= 2048, "需要有效的 HTTPS 地址");
                String path = response.getString("listPath");
                String currency = response.getString("currencyField");
                String balance = response.getString("balanceField");
                require(path.matches("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)*") && path.length() <= 128
                        && currency.matches("[A-Za-z0-9_]{1,64}") && balance.matches("[A-Za-z0-9_]{1,64}"), "响应字段无效");
                yield new Plugin(id, name, uri, auth.equals("bearer"), path, currency, balance, null, null);
            }
            case "android_push" -> {
                String pkg = value.getString("packageName");
                String cert = value.getString("certificateSha256");
                require(pkg.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+") && pkg.length() <= 128
                        && cert.matches("[a-fA-F0-9]{64}"), "发送方包名或证书无效");
                yield new Plugin(id, name, null, false, "", "", "", pkg, java.util.HexFormat.of().parseHex(cert));
            }
            default -> throw new IllegalArgumentException("不支持此插件类型");
        };
    }

    static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences("plugins", Context.MODE_PRIVATE);
    }

    static Plugin find(Context context, String id) throws Exception {
        String json = DEEPSEEK.equals(id) ? DEEPSEEK_JSON : prefs(context).getString(PREFIX + id, null);
        return json == null ? null : parse(json);
    }

    static List<Plugin> installed(Context context) {
        var items = new ArrayList<Plugin>();
        try { items.add(parse(DEEPSEEK_JSON)); } catch (Exception invalid) { throw new IllegalStateException(invalid); }
        for (String key : new TreeSet<>(prefs(context).getAll().keySet())) {
            if (!key.startsWith(PREFIX)) continue;
            try { items.add(parse(prefs(context).getString(key, ""))); }
            catch (Exception invalid) { android.util.Log.w("Plugins", "Invalid stored plugin"); }
        }
        return items;
    }

    static synchronized void install(Context context, Plugin plugin, String json) throws Exception {
        require(find(context, plugin.id()) == null, "此插件 ID 已安装");
        if (!prefs(context).edit().putString(PREFIX + plugin.id(), json).commit()) throw new IOException("无法保存插件");
    }

    static boolean enabled(Context context, String id) {
        return prefs(context).getBoolean("enabled:" + id, CAMPUS.equals(id));
    }

    static synchronized void enableCampus(Context context, boolean value) {
        prefs(context).edit().putBoolean("enabled:" + CAMPUS, value).apply();
    }

    static String schedule(Context context, String id) { return prefs(context).getString("schedule:" + id, ""); }

    static synchronized void configure(Context context, Plugin plugin, boolean enabled, String key, String times) throws Exception {
        var edit = prefs(context).edit();
        String id = plugin.id();
        String slots = plugin.http() ? normalizeTimes(times) : "";
        if (plugin.bearer() && !key.isBlank()) {
            require(key.matches("[!-~]{1,512}"), "API Key 格式无效");
            String old = prefs(context).getString("key:" + id, "");
            if (!key.equals(Cloud.decryptSecret(KEY_SCOPE, old))) {
                Ledger.get(context).resetPluginBaseline(id);
                edit.putString("key:" + id, Cloud.encryptSecret(KEY_SCOPE, key));
            }
        } else if (enabled && plugin.bearer()) {
            require(prefs(context).contains("key:" + id), "请输入 API Key");
        }
        if (!edit.putBoolean("enabled:" + id, enabled).putString("schedule:" + id, slots).commit()) {
            throw new IOException("无法保存设置");
        }
        registerJob(context);
    }

    static void registerJob(Context context) {
        var jobs = context.getSystemService(JobScheduler.class);
        boolean scheduled = installed(context).stream().anyMatch(p -> p.http() && enabled(context, p.id())
                && !schedule(context, p.id()).isBlank());
        if (!scheduled) jobs.cancel(JOB);
        else if (jobs.getPendingJob(JOB) == null) {
            jobs.schedule(new JobInfo.Builder(JOB, new ComponentName(context, PluginJob.class))
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).setPersisted(true)
                    .setPeriodic(15 * 60 * 1000L).build());
        }
    }

    static String normalizeTimes(String input) {
        if (input.isBlank()) return "";
        String[] times = input.strip().split("[,，\\s]+");
        require(times.length <= 12, "每天最多设置 12 个结算时间");
        var values = new TreeSet<String>();
        for (String time : times) {
            require(time.matches("(?:[01][0-9]|2[0-3]):[0-5][0-9]"), "结算时间请用 HH:mm，例如 00:00,12:00");
            values.add(time);
        }
        return String.join(",", values);
    }

    static String due(String times, LocalDateTime now) {
        if (times.isBlank()) return "";
        String[] values = times.split(",");
        for (int i = values.length - 1; i >= 0; i--) {
            LocalTime time = LocalTime.parse(values[i]);
            if (!time.isAfter(now.toLocalTime())) return now.toLocalDate().atTime(time).format(TIME);
        }
        return now.toLocalDate().minusDays(1).atTime(LocalTime.parse(values[values.length - 1])).format(TIME);
    }

    static long readBalance(Plugin plugin, String body) throws Exception {
        JSONObject value = new JSONObject(body);
        String[] path = plugin.listPath().split("\\.");
        for (int i = 0; i < path.length - 1; i++) value = value.getJSONObject(path[i]);
        JSONArray currencies = value.getJSONArray(path[path.length - 1]);
        Long result = null;
        for (int i = 0; i < currencies.length(); i++) {
            JSONObject row = currencies.getJSONObject(i);
            if (!"CNY".equals(row.getString(plugin.currencyField()))) continue;
            require(result == null, "接口返回了多个人民币余额");
            String amount = row.getString(plugin.balanceField());
            require(amount.matches("[0-9]{1,9}(?:\\.[0-9]{1,2})?"), "余额金额格式无效");
            result = new BigDecimal(amount).movePointRight(2).longValueExact();
            require(result >= 0 && result <= CampusSyncProvider.MAX_CENTS, "余额超出范围");
        }
        if (result == null) throw new IOException("接口没有返回人民币余额");
        return result;
    }

    static String status(Context context, String id) {
        return prefs(context).getString("status:" + id, "尚未同步");
    }

    static String refresh(Context context, Plugin plugin, boolean settle) {
        synchronized (QUERY_LOCKS.computeIfAbsent(plugin.id(), ignored -> new Object())) {
            if (Thread.currentThread().isInterrupted()) return "查询已取消";
            return query(context, plugin, settle);
        }
    }

    private static String query(Context context, Plugin plugin, boolean settle) {
        String id = plugin.id();
        if (!enabled(context, id)) return "请先启用插件";
        var prefs = prefs(context);
        String encrypted = prefs.getString("key:" + id, "");
        String times = schedule(context, id);
        String slot = settle ? due(times, LocalDateTime.now()) : "";
        var ledger = Ledger.get(context);
        long generation = ledger.generation();
        if (settle && (slot.isEmpty() || slot.compareTo(ledger.pluginSlot(id)) <= 0)) return status(context, id);
        String message;
        try {
            String secret = Cloud.decryptSecret(KEY_SCOPE, encrypted);
            if (plugin.bearer() && secret.isEmpty()) throw new IOException("请先保存 API Key");
            var connection = (HttpsURLConnection) plugin.url().toURL().openConnection();
            try {
                connection.setConnectTimeout(10_000);
                connection.setReadTimeout(15_000);
                connection.setInstanceFollowRedirects(false);
                connection.setUseCaches(false);
                connection.setRequestProperty("Accept", "application/json");
                if (plugin.bearer()) connection.setRequestProperty("Authorization", "Bearer " + secret);
                int response = connection.getResponseCode();
                if (response != 200) throw new IOException("HTTP " + response);
                long balance;
                try (var in = connection.getInputStream()) {
                    byte[] bytes = in.readNBytes(128 * 1024 + 1);
                    require(bytes.length <= 128 * 1024, "响应过大");
                    balance = readBalance(plugin, new String(bytes, StandardCharsets.UTF_8));
                }
                synchronized (Plugins.class) {
                    synchronized (ledger) {
                        if (Thread.currentThread().isInterrupted() || generation != ledger.generation()
                                || !enabled(context, id) || !encrypted.equals(prefs.getString("key:" + id, ""))
                                || settle && !times.equals(schedule(context, id))) return "设置已变更，请重新刷新";
                        var now = LocalDateTime.now();
                        int count = ledger.ingestPlugin(id, plugin.name(), balance, slot, now.format(TIME), List.of());
                        message = "余额 ¥" + BigDecimal.valueOf(balance, 2) + " · " + now.format(TIME)
                                + (count > 0 ? " · 已记一笔估算消费" : "");
                        prefs.edit().putString("status:" + id, message).apply();
                    }
                }
                BillService.changed(context);
                return message;
            } finally {
                connection.disconnect();
            }
        } catch (Exception failure) {
            message = "查询失败，请检查网络、API Key 和人民币余额";
            if (enabled(context, id) && encrypted.equals(prefs.getString("key:" + id, ""))) {
                prefs.edit().putString("status:" + id, message).apply();
            }
            return message;
        }
    }

    static void require(boolean condition, String message) {
        if (!condition) throw new IllegalArgumentException(message);
    }
}
