package com.gakiji.aiaccount;

import android.app.Notification;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 通知监听：按用户配置的规则读取其他应用的通知，命中关键词后按金额生成账单。
 * 自动扣款类支付往往同时来自应用与支付应用，去重交给 {@link Ledger#addFromNotify}。
 */
public final class NotifyService extends NotificationListenerService {
    private static final long FRESH = 5 * 60_000L;
    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss", java.util.Locale.ROOT);
    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    @Override public void onNotificationPosted(StatusBarNotification posted) {
        if (posted == null || posted.getNotification() == null) return;
        if (!Cloud.prefs(this).getBoolean("notify", false)) return;
        Notification notification = posted.getNotification();
        if ((notification.flags & Notification.FLAG_GROUP_SUMMARY) != 0) return;
        long posted_at = posted.getPostTime();
        if (posted_at <= 0 || System.currentTimeMillis() - posted_at > FRESH) return;
        String pkg = posted.getPackageName();
        if (pkg == null || pkg.equals(getPackageName())) return;
        String title = text(notification.extras == null ? null
                : notification.extras.getCharSequence(Notification.EXTRA_TITLE));
        String body = text(notification);
        if (body.isBlank()) return;
        worker.execute(() -> apply(pkg, title, body, posted_at));
    }

    private void apply(String pkg, String title, String body, long posted_at) {
        NotifyRule rule = null;
        for (NotifyRule candidate : Ledger.get(this).notifyRules()) {
            if (candidate.enabled() && candidate.pkg().equals(pkg) && candidate.accepts(body)) {
                rule = candidate;
                break;
            }
        }
        if (rule == null) return;
        long cents = NotifyRules.cents(rule, body);
        if (cents <= 0) return;
        String merchant = !rule.merchant().isBlank() ? rule.merchant()
                : !title.isBlank() ? title : pkg;
        Ledger ledger = Ledger.get(this);
        long account = rule.account() != 0 ? rule.account()
                : ledger.merchantAccount(merchant, rule.direction());
        var bill = new Bill(pkg, "", cents, rule.direction(), merchant, rule.payment(), "",
                Instant.ofEpochMilli(posted_at).atZone(ZoneId.systemDefault()).format(TIME), false);
        Ledger.Notify result = ledger.addFromNotify(bill, account, rule.category());
        if (result.id() <= 0) return;
        BillService.changed(this);
        // 同一笔支付的其他应用通知只做合并，不再重复提示。
        if (!result.created() && !result.promoted()) return;
        Ledger.Entry entry = ledger.entry(result.id());
        boolean posted = entry != null && entry.state() == Ledger.POSTED;
        BillService.status(this, posted ? BillService.signed(cents, rule.direction()) : "待确认",
                result.id(), posted);
    }

    @Override public void onDestroy() {
        worker.shutdownNow();
        super.onDestroy();
    }

    private static String text(Notification notification) {
        if (notification.extras == null) return "";
        var parts = new ArrayList<String>();
        add(parts, notification.extras.getCharSequence(Notification.EXTRA_TITLE));
        add(parts, notification.extras.getCharSequence(Notification.EXTRA_TEXT));
        add(parts, notification.extras.getCharSequence(Notification.EXTRA_BIG_TEXT));
        add(parts, notification.extras.getCharSequence(Notification.EXTRA_SUB_TEXT));
        CharSequence[] lines = notification.extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES);
        if (lines != null) for (CharSequence line : lines) add(parts, line);
        return String.join(" ", parts);
    }

    private static String text(CharSequence value) {
        return value == null ? "" : value.toString().strip();
    }

    private static void add(ArrayList<String> parts, CharSequence value) {
        String text = text(value);
        if (!text.isEmpty() && !parts.contains(text)) parts.add(text);
    }
}
