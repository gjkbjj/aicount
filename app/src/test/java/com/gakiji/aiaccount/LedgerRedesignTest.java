package com.gakiji.aiaccount;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.TextView;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, qualifiers = "zh-rCN-w411dp-h891dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class LedgerRedesignTest {
    @org.junit.Before public void loadRules() throws Exception {
        var app = RuntimeEnvironment.getApplication();
        Cloud.prefs(app).edit().putBoolean(RuleSync.AUTO,false).apply();
        RuleSync.init(app);
        Rules.current = RuleFixture.load();
    }

    @org.junit.After public void clearRules() { Rules.current = Rules.EMPTY; }

    @Test public void ruleSettingsAreOnASeparatePage() {
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            var view = controller.get().findViewById(android.R.id.content);
            assertTrue(find(view,"设置",true).performClick());
            assertNull(find(view,"自动同步",false));
            assertTrue(find(view,"识别规则",false).performClick());
            assertNotNull(find(view,"立即同步",false));
            assertNotNull(find(view,"更新记录",false));
            assertNotNull(find(view,"自动同步",false));
            for (var source : Rules.current.sources.values()) {
                assertNotNull(find(view,source.name()+"账单（"+source.rules().size()+" 条）",false));
            }
            assertTrue(find(view,"返回设置",true).performClick());
            Rules.current = Rules.EMPTY;
            assertTrue(find(view,"识别规则",false).performClick());
            assertNotNull(find(view,"尚未下载规则",false));
            assertNotNull(find(view,"立即同步",false));
        }
    }

    @Test public void pluginSettlesOnceAndKeepsLiveBalanceSeparateFromBaseline() {
        var store = Ledger.get(RuntimeEnvironment.getApplication());
        var rows = java.util.List.<Ledger.CampusRow>of();
        String key = "test.balance";
        String name = "测试余额";
        String first = "2026-11-16 00:00:00";
        String second = "2026-11-16 12:00:00";
        assertEquals(0, store.ingestPlugin(key, name, 10_000L, first, first, rows));
        assertEquals(0, store.ingestPlugin(key, name, 9_800L, "", "2026-11-16 08:00:00", rows));
        assertEquals(first, store.pluginSlot(key));
        assertEquals(1, store.ingestPlugin(key, name, 9_600L, second, "2026-11-16 12:08:00", rows));
        assertEquals(0, store.ingestPlugin(key, name, 9_600L, second, "2026-11-16 12:20:00", rows));
        assertEquals(0, store.ingestPlugin(key, name, 12_000L, "2026-11-17 00:00:00", "2026-11-17 00:05:00", rows));
        var account = store.accounts().stream().filter(a -> name.equals(a.name())).findFirst().orElseThrow();
        assertFalse(account.includeTotal());
        assertEquals(12_000L, account.balance());
        var history = store.accountEntries(account.id());
        assertEquals(1, history.size());
        assertEquals(400L, history.get(0).cents());
        assertEquals("2026-11-16 12:08:00", history.get(0).tradeTime());
    }

    @Test public void retriesKeepTheOriginalTransactionAndWalletBalance() {
        var ledger = Ledger.get(RuntimeEnvironment.getApplication());
        String key = "a".repeat(64);
        String time = "2026-11-16 12:30:05";
        var expense = new Bill(CampusSyncProvider.SOURCE, key + ":one", 380, -1, "食堂",
                "一卡通", "", time, false);
        // 圈存是从别的账户转进一卡通：钱离开转出账户，转出账户要在待确认里补。
        var recharge = new Bill(CampusSyncProvider.SOURCE, key + ":two", 1000, -1, "校园卡充值",
                "", "", time, false);
        var rows = java.util.List.of(new Ledger.CampusRow(expense, "food"),
                new Ledger.CampusRow(recharge, Categories.TRANSFER));

        assertEquals(2, ledger.importCampus(key, "2026-11", 2400, rows));
        assertEquals(0, ledger.importCampus(key, "2026-11", 2400, rows));
        var wallet = ledger.accounts().stream().filter(a -> "一卡通".equals(a.name())).findFirst().orElseThrow();
        assertEquals(1780, wallet.opening());
        // 圈存确认前不增加余额，确认后正好补成同步回来的 2400。
        assertEquals(1400, wallet.balance());
        assertEquals("2026-11", ledger.campusMonth(key));
        var entries = ledger.accountEntries(wallet.id());
        assertEquals(1, entries.size());
        assertEquals(time, entries.get(0).tradeTime());
        assertEquals(wallet.id(), entries.get(0).account());

        var drafts = ledger.entries(Ledger.DRAFT, "校园卡充值", 0, 10);
        assertEquals(1, drafts.size());
        var draft = drafts.get(0);
        assertEquals(Categories.TRANSFER, draft.category());
        assertEquals(wallet.id(), draft.transferTo());
        assertEquals(0, draft.account());
        long from = ledger.accounts().stream().filter(a -> a.name().equals("圈存转出账户"))
                .findFirst().map(Ledger.Account::id).orElse(0L);
        if (from == 0) {
            assertTrue(ledger.saveAccount(0, "圈存转出账户", 500000, "圈存卡"));
            from = ledger.accounts().stream().filter(a -> a.name().equals("圈存转出账户"))
                    .findFirst().orElseThrow().id();
        }
        assertTrue(ledger.saveTransfer(draft, "校园卡充值", 1000, from, wallet.id()));
        var confirmed = ledger.accounts().stream().filter(a -> a.id() == wallet.id())
                .findFirst().orElseThrow();
        assertEquals(2400, confirmed.balance());
    }

    @Test public void latestFourUseTradeTimeAndUpgradeKeepsManualCategories() {
        var store = Ledger.get(RuntimeEnvironment.getApplication());
        var db = store.getWritableDatabase();
        String source = CampusSyncProvider.SOURCE;
        long newest = store.add(new Bill(source, "1", 380, -1, "排序-食堂",
                "一卡通", "", "2026年11月16日12:30:05", false), true, "other_expense");
        store.add(new Bill(source, "2", 480, -1, "排序-超市",
                "一卡通", "", "2026/11/16 9:30", false), true, "shopping");
        store.add(new Bill("", "", 580, -1, "排序-手工",
                "", "", "2026-11-16 10:30", false), true, "other_expense");
        long edited = store.add(new Bill(source, "3", 680, -1, "排序-早餐",
                "一卡通", "", "2026-11-15 08:30", false), true, "other_expense");
        assertTrue(store.save(store.entry(edited), "排序-早餐", "一卡通", 680, "other_expense", 0, false));
        long oldest = store.add(new Bill(source, "4", 780, -1, "排序-补同步",
                "一卡通", "", "2026-11-01 11:00:00", false), true, "other_expense");

        store.onUpgrade(db, 6, 7);

        assertEquals(java.util.List.of("排序-食堂", "排序-手工", "排序-超市", "排序-早餐"),
                store.entries(Ledger.POSTED, "排序-", 0, 4).stream().map(Ledger.Entry::merchant).toList());
        assertEquals("food", store.entry(newest).category());
        assertEquals("food", store.entry(oldest).category());
        assertEquals("other_expense", store.entry(edited).category());
    }

    @Test public void accountManagementMigratesOnceAndDisabledBillsPostWithoutAccounts() {
        var context = RuntimeEnvironment.getApplication();
        org.robolectric.util.ReflectionHelpers.setStaticField(Ledger.class, "instance", null);
        var store = Ledger.get(context);
        assertFalse(store.accountManagementEnabled());
        assertTrue(store.saveAccount(0, "旧账户", 0, "现金"));
        long account = store.accounts().get(0).id();
        assertFalse(store.accountManagementEnabled());
        Cloud.prefs(context).edit().remove("manage_accounts").commit();
        store.close();
        assertTrue(store.accountManagementEnabled());

        var linked = new Bill(Bill.WECHAT, "LEGACY-ACCOUNT", 123, -1, "旧流水", "现金", "", "", true);
        long previous = store.add(linked, true);
        assertEquals(account, store.entry(previous).account());
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            var view = controller.get().findViewById(android.R.id.content);
            assertNotNull(find(view, "账户", true));
            assertTrue(find(view, "设置", true).performClick());
            var setting = (android.widget.Switch) find(view, "账户管理", false);
            assertTrue(setting.isChecked());
            setting.setChecked(false);
            assertNull(find(view, "账户", true));
            assertTrue(find(view, "首页", true).performClick());
            assertTrue(find(view, "记一笔", true).performClick());
            assertNull(find(view, "账户", false));
        }
        store.close();
        assertFalse(store.accountManagementEnabled());
        var capture = new Bill(Bill.WECHAT, "DIRECT-ACCOUNT", 456, -1, "新流水", "现金", "", "", true);
        long recorded = store.addCaptured(capture, "");
        var notice = new Bill("test.notice", "", 789, -1, "通知扣款", "现金", "", "", false);
        var posted = store.entry(store.addFromNotify(notice, account, "food").id());
        assertEquals(Ledger.POSTED, posted.state());
        assertEquals(0, posted.account());
        assertEquals(Ledger.POSTED, store.entry(recorded).state());
        assertEquals(0, store.entry(recorded).account());
        assertEquals(account, store.entry(previous).account());
    }

    @Test public void homeStatisticsAndManualEntryUseTheSameLedger() throws Exception {
        var store = Ledger.get(RuntimeEnvironment.getApplication());
        store.setAccountManagementEnabled(true);
        String today = LocalDate.now().toString() + " 12:00:00";
        assertTrue(store.saveAccount(0, "中国银行", 700000, "中国银行储蓄卡(1234)"));
        assertTrue(store.saveAccount(0, "微信零钱", 28000, "零钱"));
        assertTrue(store.saveAccount(0, "亲属卡", 12000, "亲情卡、亲属卡"));
        assertTrue(store.saveAccount(0, "现金", 8600, "现金"));
        store.add(new Bill(Bill.ALIPAY, "preview-0001", 14474, -1, "城市超市",
                "中国银行储蓄卡(1234)", "1234", today, false), true);
        store.add(new Bill(Bill.WECHAT, "preview-0002", 53900, 1, "微信转账收款",
                "零钱", "", today, false), true);
        store.add(new Bill(Bill.ALIPAY, "preview-0003", 1079, -1, "出行服务",
                "亲情卡", "", today, false), true);
        store.add(new Bill(Bill.WECHAT, "preview-0004", 1800, -1, "街角咖啡",
                "亲属卡", "", today, false), false);

        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            var view = controller.get().findViewById(android.R.id.content);
            assertNotNull(find(view, "本月净收支", false));
            assertNotNull(find(view, "¥383.47", false));
            assertNotNull(find(view, "1 笔", false));
            assertNotNull(find(view, "收 539.00", false));
            assertNotNull(find(view, "支 155.53", false));
            assertNotNull(find(view, "城市超市", false));
            var amount = (TextView) find(view, "-144.74", false);
            var payment = (TextView) find((View) amount.getParent(), "中国银行", false);
            assertEquals(android.view.Gravity.END, amount.getGravity() & android.view.Gravity.RELATIVE_HORIZONTAL_GRAVITY_MASK);
            assertEquals(android.view.Gravity.END, payment.getGravity() & android.view.Gravity.RELATIVE_HORIZONTAL_GRAVITY_MASK);
            var tag = find(view, "#支付宝", false);
            assertNotNull(find((View) tag.getParent(), "其他支出", false));
            capture(view, "首页");

            var pending = find(view, "待确认账单", false);
            assertTrue(((View) pending.getParent()).performClick());
            assertNotNull(find(view, "街角咖啡", false));
            store.remove(store.entries(Ledger.DRAFT, "", 0, 1).get(0).id());
            assertTrue(find(view, "首页", true).performClick());
            assertNull(find(view, "待确认账单", false));

            assertNull(find(view, "搜索商家或支付方式", false));
            assertTrue(find(view, "更多明细  ›", false).performClick());
            assertNotNull(find(view, "搜索商家或支付方式", false));
            assertNull(find(view, "本月净收支", false));
            var detailAmount = (TextView) find(view, "-144.74", false);
            var detailTime = (TextView) find((View) detailAmount.getParent(), "12:00", false);
            assertEquals(android.view.Gravity.END, detailTime.getGravity() & android.view.Gravity.RELATIVE_HORIZONTAL_GRAVITY_MASK);
            capture(view, "流水");
            assertTrue(find(view, "收入", false).performClick());
            assertNotNull(find(view, "微信转账收款", false));
            assertNull(find(view, "城市超市", false));
            ((EditText) find(view, "搜索商家或支付方式", false)).setText("银行");
            assertNull(find(view, "微信转账收款", false));
            assertTrue(find(view, "全部", false).performClick());
            assertNotNull(find(view, "城市超市", false));

            assertTrue(find(view, "统计", true).performClick());
            assertNotNull(find(view, "¥155.53", false));
            assertNotNull(find(view, "¥539.00", false));
            assertNotNull(find(view, "净收支", false));
            assertNull(find(view, "城市超市", false));
            assertNotNull(find(view, "逐日支出", false));
            assertNotNull(find(view, "日均收入", false));
            assertNull(find(view, "按商家统计", true));
            assertNull(find(view, "日", false));
            assertTrue(find(view, "按账户统计", true).performClick());
            assertNotNull(find(view, "中国银行", false));
            assertTrue(find(view, "按分类统计", true).performClick());
            capture(view, "统计");
            var now = LocalDate.now();
            String month = java.time.YearMonth.from(now).toString();
            assertTrue(find(view, "选择统计日期，当前 " + month, true).performClick());
            var picker = org.robolectric.shadows.ShadowDialog.getLatestDialog().getWindow().getDecorView();
            assertNull(find(picker, "自定义", false));
            assertTrue(find(picker, "上一年", true).performClick());
            assertTrue(find(picker, now.getMonthValue() + "月", false).performClick());
            assertNull(find(view, "¥155.53", false));

            String previous = java.time.YearMonth.from(now.minusYears(1)).toString();
            assertTrue(find(view, "选择统计日期，当前 " + previous, true).performClick());
            picker = org.robolectric.shadows.ShadowDialog.getLatestDialog().getWindow().getDecorView();
            assertTrue(find(picker, "年账单", false).performClick());
            assertTrue(find(picker, "今年", false).performClick());
            assertNotNull(find(view, "逐月支出", false));
            assertNotNull(find(view, "¥539.00", false));
            assertTrue(find(view, "上一时段", true).performClick());
            assertNull(find(view, "¥155.53", false));
            assertTrue(find(view, "下一时段", true).performClick());
            assertNotNull(find(view, "¥155.53", false));

            assertNull(find(view, "记一笔", true));
            assertTrue(find(view, "首页", true).performClick());
            assertTrue(find(view, "记一笔", true).performClick());
            for (String label : Categories.forDirection(-1).values()) assertNotNull(find(view, label, false));
            var food = (android.widget.Button) find(view, "餐饮", false);
            assertNotNull(food.getCompoundDrawables()[1]);
            assertTrue(food.performClick());
            assertTrue(food.isSelected());
            assertNotNull(find(view, "下次自动沿用此分类", false));
            var launcher = controller.get().getDrawable(R.mipmap.ic_launcher);
            assertTrue(launcher instanceof android.graphics.drawable.AdaptiveIconDrawable);
            capture(view, "记账");
            assertTrue(find(view, "收入", false).performClick());
            for (String label : Categories.forDirection(1).values()) assertNotNull(find(view, label, false));
            ((EditText) find(view, "商家或说明", false)).setText("手动记录测试");
            for (String key : new String[]{"1", "2", ".", "3", "5", "⌫", "4", "8"}) {
                assertTrue(find(view, key, false).performClick());
            }
            assertTrue(find(view, "保存", false).performClick());
            var manual = store.entries(Ledger.POSTED, "手动记录测试", 1, 1).get(0);
            assertEquals(1234, manual.cents());
            assertEquals("other_income", manual.category());
            assertTrue(manual.tradeTime().startsWith(LocalDate.now().toString()));

            assertTrue(find(view, "账户", true).performClick());
            assertNotNull(find(view, "中国银行", false));
            assertNotNull(find(view, "亲情卡、亲属卡", false));
            capture(view, "账户");
            assertTrue(find(view, "设置", true).performClick());
            // 翻旧账单一定会入账，不再提供开关。
            assertNull(find(view, "打开旧账单时自动入账", false));
            assertNotNull(find(view, "局域网 MCP", false));
            capture(view, "设置");
            assertTrue(find(view, "插件管理", false).performClick());
            capture(view, "插件管理");
            var campus = (android.widget.Switch) find(view, "启用 iSicnu 一卡通", true);
            assertNotNull(campus);
            boolean wasEnabled = campus.isChecked();
            campus.setChecked(!wasEnabled);
            assertEquals(!wasEnabled, Plugins.enabled(controller.get(), Plugins.CAMPUS));
            campus.setChecked(wasEnabled);
            assertTrue(find(view, "添加插件", true).performClick());
            var pluginPicker = org.robolectric.Shadows.shadowOf(controller.get()).getNextStartedActivityForResult();
            assertEquals(android.content.Intent.ACTION_OPEN_DOCUMENT, pluginPicker.intent.getAction());
            controller.get().onActivityResult(pluginPicker.requestCode, android.app.Activity.RESULT_CANCELED, null);
            assertNotNull(find(view, "添加插件", true));
            assertTrue(find(view, "返回设置", true).performClick());
            assertNotNull(find(view, "自动记账", false));
        }
    }

    @Test public void homeLimitsRecentEntriesAndDailyTotalsUseTransactionDate() {
        var now = LocalDate.now();
        var store = Ledger.get(RuntimeEnvironment.getApplication());
        store.getWritableDatabase().delete("entries", null, null);
        for (int i = 0; i < 5; i++) {
            var day = i < 4 ? now.minusDays(1) : now;
            store.add(new Bill(Bill.ALIPAY, "home-limit-" + i, 120, -1, "记录" + i,
                    "现金", "", day + " 12:00:00", false), true);
        }
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            var view = controller.get().findViewById(android.R.id.content);
            assertNotNull(find(view, "支 1.20", false));
            assertNull(find(view, "记录0", false));
            for (int i = 1; i < 5; i++) assertNotNull(find(view, "记录" + i, false));
            assertTrue(find(view, "更多明细  ›", false).performClick());
            assertNotNull(find(view, "记录0", false));
        }
    }

    @Test public void dailyBackupAcceptsOnlyItsDocumentsFolderAndSkipsCompletedDates() throws Exception {
        var app = RuntimeEnvironment.getApplication();
        var documents = android.provider.DocumentsContract.buildTreeDocumentUri(DailyBackup.AUTHORITY, DailyBackup.DOCUMENTS);
        assertTrue(DailyBackup.isDestination(documents));
        assertTrue(DailyBackup.isDestination(android.provider.DocumentsContract.buildTreeDocumentUri(
                DailyBackup.AUTHORITY, "primary:Documents/AI记账")));
        assertFalse(DailyBackup.isDestination(android.provider.DocumentsContract.buildTreeDocumentUri(
                DailyBackup.AUTHORITY, "primary:Download")));
        var date = LocalDate.now();
        assertFalse(DailyBackup.saveIfDue(app, date));
        Cloud.prefs(app).edit().putString(DailyBackup.FOLDER, documents.toString())
                .putString(DailyBackup.LAST_DATE, date.toString()).commit();
        assertFalse(DailyBackup.saveIfDue(app, date));
    }

    @Test public void accountAdjustmentsAffectBalanceAndOnlyCheckedDifferencesEnterStatistics() throws Exception {
        var store = Ledger.get(RuntimeEnvironment.getApplication());
        store.setAccountManagementEnabled(true);
        var before = LedgerStatistics.chart(store, LedgerStatistics.Period.MONTH, LocalDate.now()).totals();
        assertTrue(store.saveAccount(0, "平账测试账户", 10000, ""));
        long account = store.accounts().stream().filter(a -> a.name().equals("平账测试账户")).findFirst().orElseThrow().id();
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            var view = controller.get().findViewById(android.R.id.content);
            assertTrue(find(view, "账户", true).performClick());
            var name = find(view, "平账测试账户", false);
            assertTrue(((View) name.getParent().getParent()).performClick());
            assertNotNull(find(view, "人民币余额", false));
            assertTrue(find(view, "调整余额", false).performClick());
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
            var dialog = (android.app.AlertDialog) org.robolectric.shadows.ShadowDialog.getLatestDialog();
            var amount = (EditText) find(dialog.getWindow().getDecorView(), "调整后余额（元）", false);
            amount.setText("126.00");
            assertTrue(dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick());
            assertNotNull(String.valueOf(amount.getError()), find(view, "¥126.00", false));
            assertNotNull(find(view, "不计入收支", false));

            assertTrue(find(view, "调整余额", false).performClick());
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
            dialog = (android.app.AlertDialog) org.robolectric.shadows.ShadowDialog.getLatestDialog();
            var form = dialog.getWindow().getDecorView();
            ((EditText) find(form, "调整后余额（元）", false)).setText("110.00");
            ((android.widget.CheckBox) find(form, "将差额计入收支", false)).setChecked(true);
            assertTrue(dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick());
            assertNotNull(find(view, "¥110.00", false));
            assertNotNull(find(view, "计入收支", false));

            var rows = store.accountEntries(account);
            assertEquals(2, rows.size());
            assertEquals(1600, rows.get(0).cents());
            assertEquals(-1, rows.get(0).direction());
            assertEquals(Categories.RECONCILIATION, rows.get(0).category());
            assertEquals(2600, rows.get(1).cents());
            assertEquals(Categories.BALANCE_ONLY, rows.get(1).category());
            assertTrue(store.adjustBalance(account, 11000, true));
            assertEquals(2, store.accountEntries(account).size());
            var data = LedgerStatistics.chart(store, LedgerStatistics.Period.MONTH, LocalDate.now());
            assertEquals(before.income, data.totals().income);
            assertEquals(before.expense + 1600, data.totals().expense);
            assertEquals(Long.valueOf(1600), data.expenseGroups().get("平账"));
            var ids = store.entries(Ledger.POSTED, "", 0, 100).stream().map(Ledger.Entry::id).toList();
            assertTrue(ids.contains(rows.get(0).id()));
            assertFalse(ids.contains(rows.get(1).id()));
            assertTrue(find(view, "返回账户", true).performClick());
        }
    }

    @Test public void canBatchPostOnlySelectedDraftsIntoOneAccount() {
        var store = Ledger.get(RuntimeEnvironment.getApplication());
        store.setAccountManagementEnabled(true);
        assertTrue(store.saveAccount(0, "批量入账账户", 10000, ""));
        long account = store.accounts().stream().filter(a -> a.name().equals("批量入账账户")).findFirst().orElseThrow().id();
        long first = store.add(new Bill(Bill.WECHAT, "BATCH-TEST-1", 1234, -1, "批量甲", "", "", "", true), false);
        long second = store.add(new Bill(Bill.WECHAT, "BATCH-TEST-2", 456, -1, "批量乙", "", "", "", true), false);
        long third = store.add(new Bill(Bill.WECHAT, "BATCH-TEST-3", 900, -1, "批量丙", "", "", "", true), false);
        assertFalse(store.postDrafts(java.util.List.of(first, Long.MAX_VALUE), account));
        assertEquals(Ledger.DRAFT, store.entry(first).state());
        try (var controller = Robolectric.buildActivity(MainActivity.class).setup()) {
            var view = controller.get().findViewById(android.R.id.content);
            var pending = find(view, "待确认账单", false);
            assertTrue(((View) pending.getParent()).performClick());
            assertTrue(find(view, "多选", false).performClick());
            assertTrue(find(view, "选择 批量甲 -12.34", true).performClick());
            assertTrue(find(view, "选择 批量乙 -4.56", true).performClick());
            assertTrue(find(view, "统一入账（2）", false).performClick());
            var dialog = (android.app.AlertDialog) org.robolectric.shadows.ShadowDialog.getLatestDialog();
            var list = dialog.getListView();
            int index = 0;
            while (!"批量入账账户".equals(list.getAdapter().getItem(index))) index++;
            list.setItemChecked(index, true);
            assertTrue(list.performItemClick(list.getAdapter().getView(index, null, list), index, list.getItemIdAtPosition(index)));
            assertTrue(dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).performClick());
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
            assertEquals(Ledger.POSTED, store.entry(first).state());
            assertEquals(account, store.entry(first).account());
            assertEquals(account, store.entry(second).account());
            assertEquals(Ledger.DRAFT, store.entry(third).state());
            assertEquals(8310, store.accounts().stream().filter(a -> a.id() == account).findFirst().orElseThrow().balance());
        }
    }

    @Test public void paymentPopupDraftIsFilledInByTheFullBill() {
        var store = freshStore(RuntimeEnvironment.getApplication());
        store.setAccountManagementEnabled(true);
        String merchant = "弹窗合并-甲";
        var popup = Bill.parse(Bill.WECHAT, java.util.List.of("微信支付成功", merchant, "12.34", "完成"));
        long first = store.addCaptured(popup, "");
        assertTrue(first > 0);
        assertEquals(Ledger.DRAFT, store.entry(first).state());

        var full = Bill.parse(Bill.WECHAT, java.util.List.of(merchant, "−12.34", "当前状态", "支付成功",
                "支付时间", recentTradeTime(), "支付方式", "零钱", "交易单号", "4200000000000000000001"));
        assertEquals(first, store.addCaptured(full, ""));
        var entry = store.entry(first);
        assertEquals(Ledger.POSTED, entry.state());
        assertEquals("零钱", entry.payment());
        assertEquals(1, store.entries(Ledger.POSTED, merchant, 0, 100).size());
        assertEquals(0, store.entries(Ledger.DRAFT, merchant, 0, 100).size());
    }

    @Test public void popupAfterTheFullBillDoesNotAddADuplicate() {
        var store = freshStore(RuntimeEnvironment.getApplication());
        String merchant = "弹窗合并-乙";
        var full = Bill.parse(Bill.WECHAT, java.util.List.of(merchant, "−12.34", "当前状态", "支付成功",
                "支付时间", recentTradeTime(), "支付方式", "零钱", "交易单号", "4200000000000000000002"));
        long first = store.addCaptured(full, "");
        assertTrue(first > 0);
        assertEquals(Ledger.POSTED, store.entry(first).state());

        var popup = Bill.parse(Bill.WECHAT, java.util.List.of("微信支付成功", merchant, "12.34", "完成"));
        assertEquals(-1, store.addCaptured(popup, ""));
        assertEquals(1, store.entries(Ledger.POSTED, merchant, 0, 100).size());
        assertEquals(0, store.entries(Ledger.DRAFT, merchant, 0, 100).size());
    }

    @Test public void popupPostsOnceTheMerchantRemembersItsAccount() {
        var store = freshStore(RuntimeEnvironment.getApplication());
        assertTrue(store.saveAccount(0, "微信零钱", 0, "零钱"));
        long account = store.accounts().stream().filter(a -> a.name().equals("微信零钱"))
                .findFirst().orElseThrow().id();
        store.setAccountManagementEnabled(true);
        store.rememberAccount("弹窗合并-丙", -1, account);

        long id = store.addCaptured(Bill.parse(Bill.WECHAT,
                java.util.List.of("微信支付成功", "弹窗合并-丙", "12.34", "完成")), "");
        assertTrue(id > 0);
        assertEquals(Ledger.POSTED, store.entry(id).state());
        assertEquals(account, store.entry(id).account());

        long other = store.addCaptured(Bill.parse(Bill.WECHAT,
                java.util.List.of("微信支付成功", "弹窗合并-丁", "5.00", "完成")), "");
        assertTrue(other > 0);
        assertEquals(Ledger.DRAFT, store.entry(other).state());
    }

    @Test public void twoRealPaymentsWithTheSameAmountStaySeparate() {
        var store = freshStore(RuntimeEnvironment.getApplication());
        String merchant = "弹窗合并-戊";
        var first = Bill.parse(Bill.WECHAT, java.util.List.of(merchant, "−12.34", "当前状态", "支付成功",
                "支付时间", recentTradeTime(), "支付方式", "零钱", "交易单号", "4200000000000000000003"));
        long one = store.addCaptured(first, "");
        var second = Bill.parse(Bill.WECHAT, java.util.List.of(merchant, "−12.34", "当前状态", "支付成功",
                "支付时间", recentTradeTime(), "支付方式", "零钱", "交易单号", "4200000000000000000004"));
        long two = store.addCaptured(second, "");
        assertTrue(one > 0);
        assertTrue(two > 0);
        assertNotEquals(one, two);
        assertEquals(2, store.entries(Ledger.POSTED, merchant, 0, 100).size());
    }

    @Test public void draftFromHoursAgoIsStillFilledInByTheLaterDetail() {
        var app = RuntimeEnvironment.getApplication();
        var store = freshStore(app);
        store.setAccountManagementEnabled(true);
        String merchant = "弹窗合并-己";
        long first = store.addCaptured(Bill.parse(Bill.WECHAT,
                java.util.List.of("微信支付成功", merchant, "12.34", "完成")), "");
        store.getWritableDatabase().execSQL("UPDATE entries SET created=? WHERE id=?",
                new Object[]{System.currentTimeMillis() - 3 * 3600_000L, first});

        var full = Bill.parse(Bill.WECHAT, java.util.List.of(merchant, "−12.34", "当前状态", "支付成功",
                "支付时间", tradeTime(180), "支付方式", "零钱", "交易单号", "4200000000000000000005"));
        assertEquals(first, store.addCaptured(full, ""));
        var entry = store.entry(first);
        assertEquals(Ledger.POSTED, entry.state());
        assertEquals("零钱", entry.payment());
        assertEquals(0, store.entries(Ledger.DRAFT, merchant, 0, 100).size());
    }

    @Test public void transferMovesMoneyBetweenAccountsAndStaysOutOfStatistics() {
        var store = freshStore(RuntimeEnvironment.getApplication());
        store.setAccountManagementEnabled(true);
        assertTrue(store.saveAccount(0, "互转零钱", 100_000, "零钱"));
        assertTrue(store.saveAccount(0, "互转招行", 50_000, "招商"));
        long from = store.accounts().stream().filter(a -> a.name().equals("互转零钱"))
                .findFirst().orElseThrow().id();
        long to = store.accounts().stream().filter(a -> a.name().equals("互转招行"))
                .findFirst().orElseThrow().id();
        var before = LedgerStatistics.chart(store, LedgerStatistics.Period.MONTH, LocalDate.now()).totals();

        var transfer = new Bill(Bill.WECHAT, "TRANSFER-TEST-0001", 63500, -1, "零钱提现", "零钱", "",
                LocalDate.now() + " 18:50:09", false, "", "招商银行(8639)", 31);
        long id = store.addCaptured(transfer, "");
        assertTrue(id > 0);
        var entry = store.entry(id);
        assertEquals(Ledger.POSTED, entry.state());
        assertEquals(Categories.TRANSFER, entry.category());
        assertEquals(from, entry.account());
        assertEquals(to, entry.transferTo());
        long fromBalance = store.accounts().stream().filter(a -> a.id() == from)
                .findFirst().orElseThrow().balance();
        long toBalance = store.accounts().stream().filter(a -> a.id() == to)
                .findFirst().orElseThrow().balance();
        assertEquals(100_000L - 63500 - 31, fromBalance);
        assertEquals(50_000L + 63500, toBalance);

        // 手续费是真实支出，单独记一笔，转账本身不进收支统计。
        var fee = store.entries(Ledger.POSTED, "提现服务费", 0, 10);
        assertEquals(1, fee.size());
        assertEquals(31, fee.get(0).cents());
        assertEquals(-1, fee.get(0).direction());
        var after = LedgerStatistics.chart(store, LedgerStatistics.Period.MONTH, LocalDate.now()).totals();
        assertEquals(before.income, after.income);
        assertEquals(before.expense + 31, after.expense);

        // 明细按「转账」单独筛选，收入与支出里都看不到它。
        assertEquals(1, store.entries(Ledger.POSTED, "零钱提现", 2, 10).size());
        assertEquals(0, store.entries(Ledger.POSTED, "零钱提现", -1, 10).size());
        assertEquals(0, store.entries(Ledger.POSTED, "零钱提现", 1, 10).size());
        assertTrue(store.accountEntries(from).stream().anyMatch(row -> row.id() == id));
        assertTrue(store.accountEntries(to).stream().anyMatch(row -> row.id() == id));

        // 转入账户不明确时先进待确认，不能只动转出账户的余额。
        var unknown = new Bill(Bill.WECHAT, "TRANSFER-TEST-0002", 1000, -1, "零钱提现", "零钱", "",
                LocalDate.now() + " 19:00:00", false, "", "不存在的银行", 0);
        long draft = store.addCaptured(unknown, "");
        assertTrue(draft > 0);
        assertEquals(Ledger.DRAFT, store.entry(draft).state());
        assertTrue(store.saveTransfer(store.entry(draft), "零钱提现", 1000, from, to));
        assertEquals(Ledger.POSTED, store.entry(draft).state());
        assertEquals(to, store.entry(draft).transferTo());
    }

    @Test public void rechargeFromBankCardMovesMoneyIntoChange() {
        var store = freshStore(RuntimeEnvironment.getApplication());
        store.setAccountManagementEnabled(true);
        assertTrue(store.saveAccount(0, "充值中行", 100_000, "中国银行(9385)"));
        assertTrue(store.saveAccount(0, "充值零钱", 0, "零钱"));
        long bank = store.accounts().stream().filter(a -> a.name().equals("充值中行"))
                .findFirst().orElseThrow().id();
        long change = store.accounts().stream().filter(a -> a.name().equals("充值零钱"))
                .findFirst().orElseThrow().id();

        var page = java.util.List.of("零钱充值-来自中国银行(9385)", "385.00", "当前状态", "充值完成",
                "充值时间", tradeTime(20), "支付方式", "中国银行",
                "交易单号", "4200000000000000000009", "本服务由财付通提供");
        long id = store.addCaptured(Bill.parse(Bill.WECHAT, page), "");
        assertTrue(id > 0);
        var entry = store.entry(id);
        assertEquals(Ledger.POSTED, entry.state());
        assertEquals(Categories.TRANSFER, entry.category());
        // 充值是从银行卡转出、转入零钱，方向和提现正好相反。
        assertEquals(bank, entry.account());
        assertEquals(change, entry.transferTo());
        assertEquals(100_000L - 38500, store.accounts().stream().filter(a -> a.id() == bank)
                .findFirst().orElseThrow().balance());
        assertEquals(38500L, store.accounts().stream().filter(a -> a.id() == change)
                .findFirst().orElseThrow().balance());
    }

    @Test public void manualTransferUsesBothAccounts() {
        var store = freshStore(RuntimeEnvironment.getApplication());
        store.setAccountManagementEnabled(true);
        assertTrue(store.saveAccount(0, "手转甲", 10000, ""));
        assertTrue(store.saveAccount(0, "手转乙", 0, ""));
        long from = store.accounts().stream().filter(a -> a.name().equals("手转甲"))
                .findFirst().orElseThrow().id();
        long to = store.accounts().stream().filter(a -> a.name().equals("手转乙"))
                .findFirst().orElseThrow().id();
        long id = store.addManualTransfer(new Bill("", "", 2500, -1, "转账", "", "",
                "2026-11-18 12:00:00", false), from, to);
        assertTrue(id > 0);
        var entry = store.entry(id);
        assertEquals(Categories.TRANSFER, entry.category());
        assertEquals(from, entry.account());
        assertEquals(to, entry.transferTo());
        assertEquals(7500, store.accounts().stream().filter(a -> a.id() == from)
                .findFirst().orElseThrow().balance());
        assertEquals(2500, store.accounts().stream().filter(a -> a.id() == to)
                .findFirst().orElseThrow().balance());
        assertEquals(0, store.addManualTransfer(new Bill("", "", 100, -1, "转账", "", "",
                "2026-11-18 12:00:00", false), from, from));
    }

    /** 每个用例独立一个库，避免前面用例的流水影响合并判定。 */
    private static Ledger freshStore(android.content.Context context) {
        org.robolectric.util.ReflectionHelpers.setStaticField(Ledger.class, "instance", null);
        return Ledger.get(context);
    }

    /** 刚支付一分钟的账单文本，让时间窗口判定落在「刚刚支付」的范围内。 */
    private static String recentTradeTime() {
        return tradeTime(1);
    }

    private static String tradeTime(int minutesAgo) {
        return java.time.LocalDateTime.now().minusMinutes(minutesAgo)
                .format(java.time.format.DateTimeFormatter.ofPattern("uuuu年M月d日 H:mm:ss"));
    }

    private static View find(View view, String label, boolean description) {
        if (description && label.contentEquals(view.getContentDescription() == null ? "" : view.getContentDescription())) return view;
        if (!description && view instanceof TextView text
                && (label.contentEquals(text.getText()) || label.contentEquals(text.getHint() == null ? "" : text.getHint()))) return view;
        if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = find(group.getChildAt(i), label, description);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void capture(View view, String name) throws IOException {
        if (!Boolean.getBoolean("aiaccount.uiPreview")) return;
        float density = view.getResources().getDisplayMetrics().density;
        int width = Math.round(411 * density);
        int height = Math.round(891 * density);
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        view.layout(0, 0, width, height);
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        view.draw(new Canvas(bitmap));
        Path output = Path.of("build/reports/ui-preview", name + ".png");
        Files.createDirectories(output.getParent());
        try (var stream = Files.newOutputStream(output)) {
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream));
        } finally {
            bitmap.recycle();
        }
    }
}
