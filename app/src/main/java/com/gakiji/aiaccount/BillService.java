package com.gakiji.aiaccount;

import android.Manifest;
import android.accessibilityservice.AccessibilityService;
import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.Looper;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.ArrayList;

public final class BillService extends AccessibilityService {
    static final String CHANGED = "com.gakiji.aiaccount.LEDGER_CHANGED";
    static final String CHANNEL = "booked";
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Handler completion = new Handler(Looper.getMainLooper());
    private long pendingAt;
    private long lastScan;
    private String pendingSource;
    private AccessibilityEvent pendingEvent;
    private final Runnable readPending = () -> {
        var event = pendingEvent;
        pendingEvent = null;
        pendingAt = 0;
        lastScan = android.os.SystemClock.uptimeMillis();
        scan(pendingSource, 0, event);
    };
    private String lastFingerprint = "";
    private int lastWindow = -1;
    private long lastObserved;
    private final java.util.concurrent.ExecutorService writer =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private boolean processing;
    private boolean destroyed;

    private PageInspector inspector;
    private boolean inspecting;
    private final android.content.SharedPreferences.OnSharedPreferenceChangeListener inspectorSetting =
            (prefs, key) -> {
                if (PageInspector.ENABLED.equals(key) || PageInspector.INDICATOR.equals(key)) refreshInspector();
                if ("capture".equals(key) || Bill.WECHAT.equals(key) || Bill.ALIPAY.equals(key) || key == null
                        || RuleSync.CHANGE.equals(key) || key.startsWith("rules.source.")) {
                    updateForeground();
                    refreshInspector();
                }
            };
    private final android.content.BroadcastReceiver inspectorRefresh = new android.content.BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) { refreshInspector(); }
    };

    static void trace(String message) {
        if (android.util.Log.isLoggable("AIAccountScan", android.util.Log.DEBUG)) {
            android.util.Log.d("AIAccountScan", message);
        }
    }

    @Override protected void onServiceConnected() {
        super.onServiceConnected();
        RuleSync.start(this,false,null);
        var config = getServiceInfo();
        if (config != null) trace("connected flags=" + config.flags + " packages="
                + java.util.Arrays.toString(config.packageNames) + " capture=" + allowed(this, Bill.WECHAT));
        if (inspector == null) {
            inspector = new PageInspector(this);
            Cloud.prefs(this).registerOnSharedPreferenceChangeListener(inspectorSetting);
            registerReceiver(inspectorRefresh, new android.content.IntentFilter(PageInspector.REFRESH),
                    Context.RECEIVER_NOT_EXPORTED);
        }
        refreshInspector();
        updateForeground();
    }

    private void updateForeground() {
        if (destroyed || !anyAllowed(this)) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            return;
        }
        var manager = getSystemService(NotificationManager.class);
        var channel = new NotificationChannel("capture_running", "账单读取服务", NotificationManager.IMPORTANCE_LOW);
        channel.setSound(null, null);
        manager.createNotificationChannel(channel);
        var open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_IMMUTABLE);
        var notice = new Notification.Builder(this, channel.getId())
                .setSmallIcon(R.drawable.ic_ledger).setContentTitle("自动记账已开启")
                .setContentText("在本机识别打开的账单，可在设置中暂停")
                .setOngoing(true).setShowWhen(false).setOnlyAlertOnce(true).setContentIntent(open).build();
        try {
            startForeground(23, notice, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } catch (IllegalStateException | SecurityException denied) {
            // 厂商可能不允许后台提升服务，保留系统绑定的无障碍读取。
            trace("foreground unavailable " + denied.getClass().getSimpleName());
        }
    }

    /** 悬浮窗被系统回收并补回后，重新对齐调试模式的服务配置。 */
    void refreshInspector() {
        if (inspector == null) return;
        boolean enabled = inspector.refresh();
        var info = getServiceInfo();
        String[] packages = enabled ? null : Rules.current.sources.keySet().stream()
                .filter(pkg -> allowed(this,pkg)).toArray(String[]::new);
        // 空包名列表在系统中表示不过滤，全部暂停时只接收本应用的事件。
        if (packages != null && packages.length == 0) packages = new String[]{getPackageName()};
        if (info == null || (enabled == inspecting && java.util.Arrays.equals(packages,info.packageNames))) return;
        inspecting = enabled;
        int flags = android.accessibilityservice.AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
        info.packageNames = packages;
        if (enabled) info.flags |= flags;
        else info.flags &= ~flags;
        setServiceInfo(info);
    }

    private void closeInspector() {
        if (inspector == null) return;
        stopForeground(STOP_FOREGROUND_REMOVE);
        inspector.dispose();
        inspector = null;
        Cloud.prefs(this).unregisterOnSharedPreferenceChangeListener(inspectorSetting);
        unregisterReceiver(inspectorRefresh);
        inspecting = false;
    }

    static void changed(Context context) {
        context.sendBroadcast(new Intent(CHANGED).setPackage(context.getPackageName()));
    }

    static boolean allowed(Context context, String source) {
        var preferences = Cloud.prefs(context);
        var item = Rules.current.sources.get(source);
        return item != null && preferences.getBoolean("capture",false)
                && preferences.getBoolean(item.key(),item.defaultEnabled());
    }

    static boolean anyAllowed(Context context) {
        return Rules.current.sources.keySet().stream().anyMatch(pkg -> allowed(context,pkg));
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        if (inspecting && !android.provider.Settings.canDrawOverlays(this)) refreshInspector();
        if (inspector != null) inspector.observe(event);
        if (event.getPackageName() == null) return;
        String source = event.getPackageName().toString();
        if (Bill.WECHAT.equals(source)) trace("event type=" + event.getEventType()
                + " window=" + event.getWindowId() + " texts=" + event.getText().size()
                + " lag=" + (android.os.SystemClock.uptimeMillis() - event.getEventTime()));
        // 调试时也会收到悬浮窗和系统界面的事件，不能让它们打断账单读取。
        if (destroyed || !allowed(this, source)) return;
        long now = android.os.SystemClock.uptimeMillis();
        boolean wechat = Bill.WECHAT.equals(source);
        boolean newWindow = !source.equals(pendingSource) || (pendingEvent != null
                && pendingEvent.getWindowId() != event.getWindowId());
        pendingSource = source;
        if (!wechat || event.isPassword()) pendingEvent = null;
        else if (newWindow || pendingEvent == null || event.getEventType() == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            pendingEvent = new AccessibilityEvent(event);
        }
        long due = scanDeadline(now, newWindow ? 0 : pendingAt, lastScan, wechat);
        if (!newWindow && pendingAt == due) return;
        handler.removeCallbacksAndMessages(null);
        pendingAt = due;
        handler.postAtTime(readPending, due);
    }

    // 只更新待处理的事件，不让持续的内容刷新把扫描不断往后推。
    static long scanDeadline(long now, long pending, long last, boolean wechat) {
        if (pending != 0) return pending;
        return wechat ? Math.max(now + 40, last + 120) : now + 220;
    }

    void resumeAfterInspection() {
        if (destroyed || pendingAt != 0) return;
        handler.postDelayed(() -> {
            if (destroyed || pendingAt != 0) return;
            var root = getRootInActiveWindow();
            if (root != null && root.getPackageName() != null && allowed(this, root.getPackageName().toString())) {
                scan(root.getPackageName().toString(), 0, null);
            }
        }, 100);
    }

    static boolean hasTree(CharSequence className, boolean visible, boolean hasBounds, int children) {
        return children > 0 || (className != null && className.length() > 0 && visible && hasBounds);
    }

    static boolean hasTree(AccessibilityNodeInfo root) {
        if (root == null) return false;
        var bounds = new android.graphics.Rect();
        root.getBoundsInScreen(bounds);
        return hasTree(root.getClassName(), root.isVisibleToUser(), !bounds.isEmpty(), root.getChildCount());
    }

    record PageRead(AccessibilityNodeInfo root, String failure) {
        AccessibilityNodeInfo readableRoot() {
            return failure == null ? root : null;
        }
    }

    static String layoutFailure(boolean hasRoot, CharSequence pkg, String expected, boolean readable) {
        if (!hasRoot) return "系统未返回窗口根节点";
        if (pkg == null || pkg.length() == 0) return "根节点缺少包名";
        if (expected != null && !expected.contentEquals(pkg)) return "当前窗口包名已变化";
        return readable ? null : "根节点没有子节点，且缺少类名、可见区域或可见状态";
    }

    private static String layoutFailure(AccessibilityNodeInfo root, String source) {
        return layoutFailure(root != null, root == null ? null : root.getPackageName(), source, hasTree(root));
    }

    PageRead activePage(String source) {
        var root = getRootInActiveWindow();
        String failure = layoutFailure(root, source);
        if (failure == null) return new PageRead(root, null);
        if (root != null && root.getPackageName() != null && root.getPackageName().length() > 0
                && source != null && !source.contentEquals(root.getPackageName())) {
            return new PageRead(root, failure);
        }
        for (var window : getWindows()) {
            if (window.getType() != AccessibilityWindowInfo.TYPE_APPLICATION || !window.isActive()) continue;
            var candidate = window.getRoot();
            if (candidate == null) continue;
            root = candidate;
            failure = layoutFailure(candidate, source);
            if (failure == null) return new PageRead(candidate, null);
        }
        return new PageRead(root, failure);
    }

    static final String WECHAT_EMPTY = "微信页面重试后仍为空，请查看「账单识别诊断」。";

    static boolean emptyWechatWindow(String source, CharSequence pkg, int attempt) {
        return Bill.WECHAT.equals(source) && pkg != null && Bill.WECHAT.contentEquals(pkg)
                && retryDelay(source, attempt) == 0;
    }

    static long retryDelay(String source, int attempt) {
        if (!Bill.WECHAT.equals(source)) return attempt < 2 ? 250L << attempt : 0;
        return switch (attempt) {
            case 0 -> 100;
            case 1 -> 240;
            case 2 -> 520;
            case 3 -> 1000;
            default -> 0;
        };
    }

    static boolean matchesWechatEvent(CharSequence pkg, int window, int eventWindow) {
        return pkg != null && Bill.WECHAT.contentEquals(pkg) && window >= 0 && window == eventWindow;
    }

    // 事件可能在合并等待期间过期。只读取与当前微信窗口一致、仍有效的来源节点。
    static AccessibilityNodeInfo eventRoot(AccessibilityEvent event, AccessibilityNodeInfo current) {
        if (event == null || current == null || event.isPassword()
                || event.getPackageName() == null || !Bill.WECHAT.contentEquals(event.getPackageName())
                || !matchesWechatEvent(current.getPackageName(), current.getWindowId(), event.getWindowId())) return null;
        var node = event.getSource();
        if (node == null || !node.refresh() || node.isPassword() || node.isEditable()
                || !matchesWechatEvent(node.getPackageName(), node.getWindowId(), current.getWindowId())) return null;
        return hasTree(node) ? node : null;
    }

    private void retryEmptyPage(String source, int attempt, AccessibilityEvent event) {
        long delay = retryDelay(source, attempt);
        if (delay > 0) handler.postDelayed(() -> scan(source, attempt + 1, event), delay);
    }

    private void scan(String source, int attempt, AccessibilityEvent event) {
        if (destroyed || !allowed(this, source) || getSystemService(KeyguardManager.class).isKeyguardLocked()) return;
        boolean alipay = source.equals(Bill.ALIPAY);
        if (!alipay && attempt > 0) clearCache();
        PageRead page = activePage(source);
        if (!alipay) trace("scan attempt=" + attempt + " window="
                + (page.root() == null ? -1 : page.root().getWindowId()) + " failure=" + page.failure());
        AccessibilityNodeInfo root = page.readableRoot();
        if (root == null) root = eventRoot(event, page.root());
        boolean fromEvent = root != null && page.readableRoot() == null;
        if (root == null) {
            if (page.root() != null && emptyWechatWindow(source, page.root().getPackageName(), attempt)) {
                int count = event == null ? 0 : event.getText().size();
                String detail = "窗口根节点为空，未取得可用来源节点，事件文字 " + count + " 条";
                Cloud.prefs(this).edit().putBoolean("wechat_empty", true)
                        .putString("wechat_empty_detail", detail).apply();
            }
            diagnostic(source, page.failure(), 0);
            retryEmptyPage(source, attempt, event);
            return;
        }
        String route = fromEvent ? "事件来源 · " : "";
        int scannedWindow = root.getWindowId();
        var fields = new ArrayList<String>();
        var positioned = new ArrayList<ScreenText>();
        int[] budget = {alipay ? 1400 : PLAIN_NODES};
        int[] depthLimit = {alipay ? 50 : PLAIN_DEPTH};
        if (!collect(root, fields, positioned, budget, depthLimit, 0, alipay)) {
            diagnostic(source, route + "页面扫描中止", fields.size());
            return;
        }
        Bill parsed = parseFields(source, fields, positioned);
        // 有些窗口只提供标题。来源子树独立解析，避免把两个不完整的结果拼成账单。
        if (!alipay && !fromEvent && parsed == null && fields.size() <= 3) {
            var candidate = eventRoot(event, root);
            if (candidate != null && !candidate.equals(root)) {
                var other = new ArrayList<String>();
                var locations = new ArrayList<ScreenText>();
                if (collect(candidate, other, locations, new int[]{WEB_NODES}, new int[]{WEB_DEPTH}, 0, false)) {
                    Bill alternative = parseFields(source, other, locations);
                    if (alternative != null || other.size() > fields.size()) {
                        root = candidate;
                        fields = other;
                        parsed = alternative;
                        fromEvent = true;
                        route = "事件来源 · ";
                    }
                }
            }
        }
        if (fromEvent && inspector != null && (parsed != null || fields.size() > 3)) inspector.rememberReadable(event);
        // 切到设置时的窗口变化不应覆盖空节点提示，读到微信文字后再解除。
        if (Bill.WECHAT.equals(source) && !fields.isEmpty() && Cloud.prefs(this).getBoolean("wechat_empty", false)) {
            Cloud.prefs(this).edit().remove("wechat_empty").remove("wechat_empty_detail").apply();
        }
        if (parsed == null) {
            diagnostic(source, route + (fields.isEmpty() ? "页面未提供可读文字" : "已读到文字，未匹配成功账单"), fields.size());
            boolean web = depthLimit[0] == WEB_DEPTH || (event != null && isWebContainer(event.getClassName()));
            if (fields.isEmpty() || (!alipay && (web || fromEvent
                    || fields.stream().anyMatch(BillService::billLabel)))) {
                retryEmptyPage(source, attempt, event);
            }
            return;
        }
        Bill bill = parsed;

        String fingerprint = bill.fingerprint();
        long observed = android.os.SystemClock.uptimeMillis();
        if (lastWindow == scannedWindow && lastFingerprint.equals(fingerprint) && observed - lastObserved < 5000) {
            lastObserved = observed;
            return;
        }
        if (processing) {
            handler.postDelayed(() -> scan(source, 0, event), 250);
            return;
        }
        lastWindow = scannedWindow;
        lastFingerprint = fingerprint;
        lastObserved = observed;
        Ledger ledger = Ledger.get(this);
        diagnostic(source, route + "已识别账单", fields.size());
        if (Bill.WECHAT.equals(source)) {
            var stamp = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("MM-dd HH:mm:ss"));
            Cloud.prefs(this).edit().putString("wechat_last_match",
                    stamp + " · " + (fromEvent ? "事件来源" : "窗口布局") + " · " + fields.size() + " 个文字节点").apply();
        }
        // 支付弹窗可能被系统随即收起，事后读不到，只能在识别当时留下节点快照。
        String dump = nodeDump(root, source);
        processing = true;
        long generation = ledger.generation();
        status(this, "解析中", 0, false);
        writer.execute(() -> {
            long id = 0;
            String result = "记账失败";
            try {
                synchronized (ledger) {
                    if (ledger.generation() == generation && allowed(this, source)) {
                        id = ledger.addCaptured(bill, dump);
                        result = id < 0 ? "已重复" : ledger.entry(id).state() == Ledger.POSTED
                                ? bill.transfer() ? "转账 " + bill.transferTo() : signed(bill.cents(), bill.direction())
                                : "待确认";
                    }
                }
            } catch (android.database.SQLException unavailable) {
                // Report a failed write without showing a completed amount.
            }
            long entry = id;
            String title = result;
            boolean posted = entry > 0 && !title.equals("待确认");
            completion.postAtTime(() -> {
                processing = false;
                if (destroyed || generation != Ledger.get(this).generation()) return;
                if (entry > 0) {
                    changed(this);
                    // 转账没有分类可判，不占用 AI 请求。
                    if (posted && bill.fixedCategory().isEmpty() && !bill.transfer()) Cloud.enrich(this, entry);
                }
                if (allowed(this, source)) status(this, title, entry, posted);
                else getSystemService(NotificationManager.class).cancel(CHANNEL, 1);
                // A new payment may have appeared during the previous database write.
                if (pendingAt == 0) {
                    AccessibilityNodeInfo current = getRootInActiveWindow();
                    if (current != null && current.getPackageName() != null
                            && (current.getWindowId() != scannedWindow || !source.contentEquals(current.getPackageName()))) {
                        scan(current.getPackageName().toString(), 0, null);
                    }
                }
            }, observed + 450);
        });
    }

    @Override public void onDestroy() {
        destroyed = true;
        closeInspector();
        onInterrupt();
        getSystemService(NotificationManager.class).cancel(CHANNEL, 1);
        writer.shutdown();
        super.onDestroy();
    }

    static String signed(long cents, int direction) {
        return (direction < 0 ? "-" : "+") + java.math.BigDecimal.valueOf(cents, 2).toPlainString();
    }

    private static Bill parseFields(String source, ArrayList<String> fields, ArrayList<ScreenText> positioned) {
        Bill parsed = Bill.parse(source, fields);
        if (parsed == null && !positioned.isEmpty()) {
            positioned.sort(java.util.Comparator.comparingInt(ScreenText::top).thenComparingInt(ScreenText::left));
            parsed = Bill.parse(source, positioned.stream().map(ScreenText::text).toList());
        }
        return parsed;
    }

    private record ScreenText(String text, int top, int left) {}

    /** 普通应用窗口的节点预算；小程序与 H5 页面在 WebView 内另用更宽的预算。 */
    static final int PLAIN_DEPTH = 28;
    private static final int PLAIN_NODES = 450;
    private static final int WEB_DEPTH = 60;
    private static final int WEB_NODES = 1200;

    static boolean billLabel(String text) {
        return switch (text) {
            case "账单详情", "交易详情", "当前状态", "交易单号", "转账单号", "支付时间", "支付方式", "转账时间" -> true;
            default -> false;
        };
    }

    static boolean isWebContainer(CharSequence className) {
        if (className == null) return false;
        String name = className.toString();
        return name.contains("WebView") || name.contains("XWeb");
    }

    private boolean collect(AccessibilityNodeInfo node, ArrayList<String> fields, ArrayList<ScreenText> positioned,
                            int[] budget, int[] depthLimit, int depth, boolean alipay) {
        if (node.isPassword()) return false;
        if (isWebContainer(node.getClassName()) && depthLimit[0] < WEB_DEPTH) {
            // 小程序交易详情页的标签行位于 WebView 内 30 层以上，普通预算会整段截断。
            depthLimit[0] = Math.max(depthLimit[0], WEB_DEPTH);
            budget[0] = Math.max(budget[0], WEB_NODES);
        }
        if (--budget[0] < 0 || depth > depthLimit[0]) return alipay;
        if (node.isVisibleToUser()) {
            CharSequence text = node.getText();
            CharSequence description = node.getContentDescription();
            add(fields, positioned, text, node, alipay);
            if (text == null || text.length() == 0 || (alipay && description != null && !description.toString().contentEquals(text))) {
                add(fields, positioned, description, node, alipay);
            }
        } else if (depth > 0 && !alipay && depthLimit[0] <= PLAIN_DEPTH) return true;
        for (int index = 0; index < node.getChildCount(); index++) {
            if (alipay && budget[0] <= 0) break;
            AccessibilityNodeInfo child = node.getChild(index);
            if (child != null && !collect(child, fields, positioned, budget, depthLimit, depth + 1, alipay)) return false;
        }
        return true;
    }

    private void add(ArrayList<String> fields, ArrayList<ScreenText> positioned, CharSequence value,
                     AccessibilityNodeInfo node, boolean alipay) {
        if (value == null || value.length() == 0 || value.length() > (alipay ? 4096 : 512)) return;
        String text = value.toString();
        fields.add(text);
        var bounds = new android.graphics.Rect();
        node.getBoundsInScreen(bounds);
        positioned.add(new ScreenText(text, bounds.centerY(), bounds.left));
    }

    /** 待确认草稿保存的页面快照上限：能看清支付弹窗结构，又不至于写大数据库。 */
    private static final int DUMP_NODES = 600;
    private static final int DUMP_CHARS = 24_000;

    /**
     * 识别成功时给当前页面的无障碍节点树留一份快照。
     * 支付弹窗、二级浮层常被系统即时收起，事后读不到，只能在采集当时记录。
     */
    static String nodeDump(AccessibilityNodeInfo root, String source) {
        if (root == null) return "";
        var report = new StringBuilder("来源: ").append(source)
                .append("\n观察时间: ").append(java.time.LocalDateTime.now().format(
                        java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")))
                .append("\n根布局: ").append(root.getClassName())
                .append("\n窗口 ID: ").append(root.getWindowId());
        var window = root.getWindow();
        if (window != null && window.getTitle() != null) {
            report.append("\n窗口标题: ").append(PageInspector.safeText(window.getTitle().toString()));
        }
        report.append("\n\n无障碍节点树\n");
        int[] count = {0};
        appendDump(root, report, count, 0);
        if (count[0] >= DUMP_NODES || report.length() >= DUMP_CHARS) report.append("\n[已截断]");
        return report.toString();
    }

    private static void appendDump(AccessibilityNodeInfo node, StringBuilder report, int[] count, int depth) {
        if (count[0] >= DUMP_NODES || report.length() >= DUMP_CHARS || depth > 40) return;
        count[0]++;
        var bounds = new android.graphics.Rect();
        node.getBoundsInScreen(bounds);
        report.append("  ".repeat(depth)).append(node.getClassName()).append(' ').append(bounds.toShortString());
        if (node.getViewIdResourceName() != null) report.append(" id=").append(node.getViewIdResourceName());
        if (node.isPassword() || node.isEditable()) {
            report.append(" [敏感节点已跳过]\n");
            return;
        }
        if (!node.isVisibleToUser()) report.append(" [不可见]");
        if (node.isAccessibilityDataSensitive()) report.append(" [数据敏感]");
        if (node.isClickable()) report.append(" [可点击]");
        if (node.getText() != null) report.append(" text=").append(PageInspector.safeText(node.getText().toString()));
        if (node.getContentDescription() != null) {
            report.append(" desc=").append(PageInspector.safeText(node.getContentDescription().toString()));
        }
        report.append('\n');
        for (int index = 0; index < node.getChildCount() && count[0] < DUMP_NODES
                && report.length() < DUMP_CHARS; index++) {
            AccessibilityNodeInfo child = node.getChild(index);
            if (child != null) appendDump(child, report, count, depth + 1);
        }
    }

    private void diagnostic(String source, String result, int count) {
        if (Bill.WECHAT.equals(source)) trace("result=" + result + " count=" + count);
        String status = result + "（" + count + " 个文字节点）";
        var settings = Cloud.prefs(this);
        if (!Bill.WECHAT.equals(source) && !Bill.ALIPAY.equals(source)) return;
        String key = source.equals(Bill.ALIPAY) ? "alipay_diagnostic" : "wechat_diagnostic";
        if (!status.equals(settings.getString(key, ""))) {
            settings.edit().putString(key, status).apply();
        }
    }

    @Override public void onInterrupt() {
        handler.removeCallbacksAndMessages(null);
        pendingAt = 0;
        pendingEvent = null;
    }

    @Override public boolean onUnbind(Intent intent) {
        closeInspector();
        onInterrupt();
        return super.onUnbind(intent);
    }

    static void status(Context context, String title, long id, boolean canUndo) {
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) return;
        var manager = context.getSystemService(NotificationManager.class);
        var channel = new NotificationChannel(CHANNEL, "自动记账状态", NotificationManager.IMPORTANCE_LOW);
        channel.setSound(null, null);
        channel.enableVibration(false);
        manager.createNotificationChannel(channel);

        boolean ongoing = title.equals("解析中");
        boolean promote = Cloud.prefs(context).getBoolean("live", false) && manager.canPostPromotedNotifications();
        var builder = new Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_ledger).setContentTitle(title)
                .setVisibility(Notification.VISIBILITY_SECRET).setShowWhen(false)
                .setOnlyAlertOnce(true).setTimeoutAfter(ongoing ? 10000 : 5000)
                .setOngoing(ongoing || promote);
        if (promote) {
            builder.setShortCriticalText(title);
            var extras = new android.os.Bundle();
            extras.putBoolean("android.requestPromotedOngoing", true);
            builder.addExtras(extras);
        }
        if (id > 0) {
            var open = new Intent(context, MainActivity.class).setData(entryUri(id))
                    .setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            int flags = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
            builder.setContentIntent(PendingIntent.getActivity(context, 0, open, flags));
            if (canUndo) {
                var undo = new Intent(context, UndoReceiver.class).setData(entryUri(id));
                builder.addAction(new Notification.Action.Builder(null, "撤销",
                        PendingIntent.getBroadcast(context, 0, undo, flags)).build());
            }
        }
        var extras = new android.os.Bundle();
        extras.putLong("ledger_entry", id);
        builder.addExtras(extras);
        manager.notify(CHANNEL, 1, builder.build());
    }

    private static android.net.Uri entryUri(long id) {
        return android.net.Uri.parse("aiaccount://entry/" + id);
    }

    static long entryId(Intent intent) {
        if (intent.getData() == null || !"aiaccount".equals(intent.getData().getScheme())
                || !"entry".equals(intent.getData().getHost())) return 0;
        try {
            return Long.parseLong(intent.getData().getLastPathSegment());
        } catch (NumberFormatException invalid) {
            return 0;
        }
    }
}
