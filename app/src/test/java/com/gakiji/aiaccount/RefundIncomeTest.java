package com.gakiji.aiaccount;

import java.time.LocalDate;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class RefundIncomeTest {
    @org.junit.Before public void loadRules() throws Exception {
        Rules.current = RuleFixture.load();
    }

    @org.junit.After public void clearRules() { Rules.current = Rules.EMPTY; }

    @org.junit.Before public void resetLedger() {
        org.robolectric.util.ReflectionHelpers.setStaticField(Ledger.class, "instance", null);
    }

    @Test public void alipayRefundUsesReturnedAmountAndCreationTime() {
        var page = new java.util.ArrayList<>(List.of("示例商家", "14.98元", "退款成功", "关联记录",
                "查看原账单", "优惠", "已退回", "已退回", "创建时间", "2026-12-14 10:09:59",
                "退款方式", "余额宝 ", "商品说明", "退款-示例商家", "账单管理", "账单详情"));
        Bill bill = Bill.parse(Bill.ALIPAY,page);
        assertNotNull(bill);
        assertEquals("示例商家",bill.merchant());
        assertEquals(1498,bill.cents());
        assertEquals(1,bill.direction());
        assertEquals("余额宝",bill.payment());
        assertEquals("2026-12-14 10:09:59",bill.tradeTime());
        assertTrue(bill.order().isEmpty());
        var store = Ledger.get(RuntimeEnvironment.getApplication());
        store.setAccountManagementEnabled(true);
        assertTrue(store.saveAccount(0,"余额宝",0,"余额宝"));
        long id = store.addCaptured(bill,"");
        assertEquals(Categories.REFUND,store.entry(id).category());
        assertEquals(Ledger.POSTED,store.entry(id).state());
        assertEquals(-1,store.addCaptured(bill,""));
        assertEquals(1498,store.accounts().get(0).balance());
        page.set(9,"…:09:59");
        assertTrue(Bill.parse(Bill.ALIPAY,page).refund());
        page.set(2,"退款中");
        assertNull(Bill.parse(Bill.ALIPAY,page));
    }

    private static Bill refund(String id) {
        return Bill.parse(Bill.WECHAT, List.of("美团平台商户-退款", "+54.90", "退款状态", "已退款",
                "退款时间", "2026年12月14日 06:59:06", "退款方式", "零钱", "退款单号", id,
                "交易单号", "…", "原订单", "查看原订单", "本服务由财付通提供"));
    }

    @Test public void maskedRefundIsIncomeAndNeverReducesExpenses() throws Exception {
        Ledger store = Ledger.get(RuntimeEnvironment.getApplication());
        store.setAccountManagementEnabled(true);
        assertTrue(store.saveAccount(0, "微信钱包", 0, "零钱"));
        Bill bill = refund("…");
        assertNotNull(bill);
        assertEquals("美团平台商户", bill.merchant());
        assertEquals(5490, bill.cents());
        assertEquals("2026年12月14日 06:59:06", bill.tradeTime());
        assertTrue(bill.shouldPost());
        long id = store.addCaptured(bill, "");
        assertEquals(Ledger.POSTED, store.entry(id).state());
        assertEquals(Categories.REFUND, store.entry(id).category());
        assertEquals(-1, store.addCaptured(bill, ""));
        assertEquals(5490, store.accounts().get(0).balance());
        assertEquals(1, store.entries(Ledger.POSTED, "", 1, -1).size());
        assertTrue(store.entries(Ledger.POSTED, "", -1, -1).isEmpty());
        LocalDate day = LocalDate.of(2026, 12, 14);
        var chart = LedgerStatistics.chart(store, LedgerStatistics.Period.MONTH, day);
        assertEquals(5490, chart.incomes()[13]);
        assertEquals(5490L, (long) chart.incomeGroups().get("退款"));
        assertEquals(0, chart.selectedDay().expense);
        var stats = LedgerStatistics.read(store, new McpProtocol.Query(day, day, "category"));
        var totals = stats.getJSONObject("totals");
        assertEquals(5490, totals.getLong("income_cents"));
        assertEquals(5490, totals.getLong("refund_cents"));
        assertEquals(0, totals.getLong("net_expense_cents"));
        assertEquals(5490, totals.getLong("net_cashflow_cents"));
        assertEquals("退款", stats.getJSONArray("groups").getJSONObject(0).getString("group"));
    }

    @Test public void differentRefundIdsStayIndependentEvenAtSameTime() {
        Ledger store = Ledger.get(RuntimeEnvironment.getApplication());
        store.setAccountManagementEnabled(false);
        long first = store.addCaptured(refund("REFUND-000001"), "");
        long second = store.addCaptured(refund("REFUND-000002"), "");
        assertTrue(first > 0 && second > 0 && first != second);
        assertEquals(-1, store.addCaptured(refund("REFUND-000001"), ""));
        assertEquals(Ledger.POSTED, store.entry(second).state());
    }

    @Test public void oldRefundsKeepStateAndCanBePostedWithoutOriginal() {
        Ledger store = Ledger.get(RuntimeEnvironment.getApplication());
        store.setAccountManagementEnabled(false);
        var purchase = new Bill(Bill.WECHAT, "MERCHANT-12345", 100, -1, "测试", "零钱", "", "", false);
        long original = store.add(purchase, true);
        long posted = store.add(refund("REFUND-000003"), true);
        long draft = store.add(refund("REFUND-000004"), false);
        var db = store.getWritableDatabase();
        db.execSQL("UPDATE entries SET refund_of=?,category='uncategorized' WHERE direction=1",
                new Object[]{purchase.fingerprint()});
        store.onUpgrade(db, 12, 13);
        assertEquals(Categories.REFUND, store.entry(posted).category());
        assertEquals(Ledger.DRAFT, store.entry(draft).state());
        store.remove(original);
        assertEquals(Ledger.POSTED, store.entry(posted).state());
        assertTrue(store.postDrafts(List.of(draft), 0));
        assertEquals(Ledger.POSTED, store.entry(draft).state());
        try (var rows = db.rawQuery("SELECT count(*) FROM entries WHERE refund_of IS NOT NULL", null)) {
            assertTrue(rows.moveToFirst());
            assertEquals(0, rows.getInt(0));
        }
    }
}
