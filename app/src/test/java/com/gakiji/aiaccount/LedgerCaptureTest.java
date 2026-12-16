package com.gakiji.aiaccount;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** 弹窗与完整账单页是否指向同一笔交易的判定。 */
public class LedgerCaptureTest {
    private static final long MINUTE = 60_000L;

    @Test public void treatsIdenticalOrOneSidedMerchantsAsTheSamePayment() {
        assertTrue(Ledger.sameMerchant("示例商家", "示例商家"));
        assertTrue(Ledger.sameMerchant("", "示例商家"));
        assertTrue(Ledger.sameMerchant("示例商家", ""));
        assertTrue(Ledger.sameMerchant("四川师范大学", "四川师范大学(成龙校区)"));
        assertFalse(Ledger.sameMerchant("示例商家", "另一个商家"));
        assertFalse(Ledger.sameMerchant("美", "美团优选"));
    }

    @Test public void requiresNearlyIdenticalTimesWhenBothSidesKnowThem() {
        long paid = 1_700_000_000_000L;
        assertTrue(Ledger.sameTransactionTime(paid, true, paid + MINUTE, true, false));
        assertFalse(Ledger.sameTransactionTime(paid, true, paid + 10 * MINUTE, true, false));
        // 弹窗不提供支付时间，只能拿采集时间与账单上的支付时间比，放宽到半小时。
        assertTrue(Ledger.sameTransactionTime(paid, false, paid + 20 * MINUTE, true, false));
        assertTrue(Ledger.sameTransactionTime(paid, true, paid - 20 * MINUTE, false, false));
        assertFalse(Ledger.sameTransactionTime(paid, false, paid + 45 * MINUTE, true, false));
    }

    @Test public void matchesTheDiscountedPaidAmountBehindAResultPagePrice() {
        // 结果页 15.10 是原订单金额，账单详情实付 14.85（优惠 0.25）。
        assertTrue(Ledger.discountedSameAmount(1510, 1485));
        assertTrue(Ledger.discountedSameAmount(490, 490));
        assertFalse(Ledger.discountedSameAmount(1510, 1000));
        assertFalse(Ledger.discountedSameAmount(100, 2000));
    }

    @Test public void keepsDraftsMatchableUntilTheNextDay() {
        long paid = 1_700_000_000_000L;
        // 待确认账单可能隔几个小时甚至第二天才被点开账单详情。
        assertTrue(Ledger.sameTransactionTime(paid, false, paid + 6 * 60 * MINUTE, true, true));
        assertTrue(Ledger.sameTransactionTime(paid, false, paid + 20 * 60 * MINUTE, true, true));
        assertFalse(Ledger.sameTransactionTime(paid, false, paid + 30 * 60 * MINUTE, true, true));
        // 草稿自己带了支付时间时按正常记录的规则收紧，免得把两笔同额付款认成一笔。
        assertFalse(Ledger.sameTransactionTime(paid, true, paid + 10 * MINUTE, true, true));
    }
}
