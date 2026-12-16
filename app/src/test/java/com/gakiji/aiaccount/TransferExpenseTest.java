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
public class TransferExpenseTest {
    @org.junit.Before public void loadRules() throws Exception {
        Rules.current = RuleFixture.load();
    }

    @org.junit.After public void clearRules() { Rules.current = Rules.EMPTY; }

    private static Bill sent(String status, String amount, String order) {
        return Bill.parse(Bill.WECHAT, List.of("转账-转给示例用户（同学）", amount,
                "当前状态", status, "转账说明", "微信转账", "转账时间", "2026年12月6日 19:21:36",
                "收款时间", "2026年12月6日 19:22:59", "支付方式", "零钱", "转账单号", order,
                "账单服务", "对订单有疑惑", "定位到聊天位置", "申请转账电子凭证", "查看往来交易"));
    }

    @Test public void confirmedPaymentIsAnExpenseAgainstOneAccount() {
        org.robolectric.util.ReflectionHelpers.setStaticField(Ledger.class, "instance", null);
        Ledger store = Ledger.get(RuntimeEnvironment.getApplication());
        store.setAccountManagementEnabled(true);
        assertTrue(store.saveAccount(0, "微信钱包", 10000, "零钱"));
        Bill bill = sent("对方已收钱", "-38.00", "…");
        assertNotNull(bill);
        assertEquals("示例用户（同学）", bill.merchant());
        assertEquals("2026年12月6日 19:21:36", bill.tradeTime());
        assertFalse(bill.transfer());
        long id = store.addCaptured(bill, "");
        assertEquals(Ledger.POSTED, store.entry(id).state());
        assertEquals(Categories.TRANSFER_EXPENSE, store.entry(id).category());
        assertEquals(-1, store.addCaptured(bill, ""));
        assertEquals(6200, store.accounts().get(0).balance());
        assertEquals(1, store.entries(Ledger.POSTED, "", -1, -1).size());
        assertTrue(store.entries(Ledger.POSTED, "", Ledger.TRANSFER_FILTER, -1).isEmpty());
        var chart = LedgerStatistics.chart(store, LedgerStatistics.Period.MONTH, LocalDate.of(2026, 12, 6));
        assertEquals(3800, chart.selectedDay().expense);
        assertEquals(0, chart.selectedDay().income);
        assertEquals(Long.valueOf(3800), chart.expenseGroups().get("转账"));
    }

    @Test public void requiresConfirmedOutgoingAndDistinguishesTransferNumbers() {
        assertNull(sent("待收款", "-38.00", "TRANSFER-00001"));
        assertNull(sent("已退还", "-38.00", "TRANSFER-00001"));
        assertNull(sent("对方已收钱", "+38.00", "TRANSFER-00001"));
        Bill first = sent("对方已收钱", "-38.00", "TRANSFER-00001");
        assertEquals("TRANSFER-00001", first.order());
        assertNotEquals(first.fingerprint(), sent("对方已收钱", "-38.00", "TRANSFER-00002").fingerprint());
    }
}
