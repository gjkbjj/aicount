package com.gakiji.aiaccount;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import java.util.List;
import static org.junit.Assert.*;

public class BillTest {
    @org.junit.Before public void loadRules() throws Exception {
        Rules.current = RuleFixture.load();
    }

    @org.junit.After public void clearRules() { Rules.current = Rules.EMPTY; }

    private java.util.Locale systemLanguage;

    @Before public void useEnglishSystemLanguage() {
        systemLanguage = java.util.Locale.getDefault();
        java.util.Locale.setDefault(java.util.Locale.ENGLISH);
    }

    @After public void restoreSystemLanguage() {
        java.util.Locale.setDefault(systemLanguage);
    }

    @Test public void sourceAndTenderAreIndependent() {
        Bill alipay = Bill.parse(Bill.ALIPAY, List.of("支付成功", "实付金额", "6.72",
                "交易号：2026111601234567", "支付方式：中国银行信用卡（尾号 1234）",
                "商家：咖啡店", "优惠：¥2.00"));
        assertNotNull(alipay);
        assertEquals("支付宝", Bill.label(alipay.source()));
        assertEquals("中国银行信用卡（尾号 1234）", alipay.payment());
        assertEquals("1234", alipay.lastFour());
        assertEquals(672, alipay.cents());
        assertEquals(-1, alipay.direction());
        Bill wechat = Bill.parse(Bill.WECHAT, List.of("收款成功", "收款金额：5.39", "到账账户：零钱"));
        assertNotNull(wechat);
        assertEquals("微信", Bill.label(wechat.source()));
        assertEquals("零钱", wechat.payment());
        assertEquals(539, wechat.cents());
        assertEquals(1, wechat.direction());
        assertTrue(wechat.order().isEmpty());
    }

    @Test public void sameOrderDedupesAcrossViewsButNotAcrossPlatforms() {
        List<String> detail = List.of("账单详情", "当前状态：交易成功", "收支类型：支出", "实付金额：10.00",
                "交易单号：2026111601234567", "付款方式：零钱");
        Bill first = Bill.parse(Bill.WECHAT, detail);
        Bill success = Bill.parse(Bill.WECHAT, List.of("支付成功", "实付金额：10", "交易单号：2026111601234567"));
        Bill other = Bill.parse(Bill.ALIPAY, detail);
        assertFalse(first.successPage());
        assertTrue(success.successPage());
        assertEquals(first.fingerprint(), success.fingerprint());
        assertNotEquals(first.fingerprint(), other.fingerprint());
    }

    @Test public void rejectsNonBillAmbiguousAndFailedPages() {
        assertNull(Bill.parse("other.package", List.of("支付成功", "金额：6.72")));
        assertNull(Bill.parse(Bill.WECHAT, List.of("账单", "商家：咖啡店", "金额：6.72")));
        assertNull(Bill.parse(Bill.ALIPAY, List.of("支付成功", "支付密码", "金额：6.72")));
        assertNull(Bill.parse(Bill.ALIPAY, List.of("支付成功", "支付失败", "金额：6.72")));
        assertNull(Bill.parse(Bill.WECHAT, List.of("支付成功", "已退款", "金额：6.72")));
        assertNull(Bill.parse(Bill.WECHAT, List.of("支付成功", "USD", "金额：6.72")));
        assertNull(Bill.parse(Bill.WECHAT, List.of("支付成功", "实付金额：6.72", "实收金额：5.39")));
        assertNull(Bill.parse(Bill.WECHAT, List.of("支付成功", "¥6.72", "¥5.39")));
        assertEquals(123450, Bill.amountCents("￥1,234.50"));
        assertEquals(0, Bill.amountCents("1.001"));
    }

    @Test public void postsEveryIdentifiableBillWhateverItsDate() {
        // 翻旧账单也应该入账：没有「只记最近五分钟」的限制。
        Bill bill = Bill.parse(Bill.ALIPAY, List.of("当前状态：交易成功", "实付金额：6.72",
                "支付时间：2026/11/15 23:59:00", "交易号：2026111601234567"));
        assertTrue(bill.shouldPost());
        Bill old = Bill.parse(Bill.ALIPAY, List.of("当前状态：交易成功", "实付金额：6.72",
                "支付时间：2024/01/02 09:00:00", "交易号：2024010201234567"));
        assertTrue(old.shouldPost());
        Bill incomplete = Bill.parse(Bill.ALIPAY, List.of("支付成功", "实付金额：6.72"));
        assertFalse(incomplete.shouldPost());
    }

    @Test public void wechatPaymentResultPostsUnlessAFundingAccountIsRequired() {
        var now = java.time.Instant.parse("2026-11-15T16:00:00Z");
        var zone = java.time.ZoneId.of("Asia/Shanghai");
        Bill draft = Bill.parse(Bill.WECHAT, List.of("微信支付成功", "示例商家", "12.34", "完成"));
        assertNotNull(draft);
        assertEquals(1234, draft.cents());
        assertEquals(-1, draft.direction());
        assertEquals("", draft.payment());
        assertEquals("示例商家", draft.merchant());
        assertFalse(draft.shouldPost());
        Bill numbered = Bill.parse(Bill.WECHAT, List.of("支付成功", "¥12.34",
                "交易单号：2026111601234567", "支付方式：微信支付"));
        assertNotNull(numbered);
        assertEquals("", numbered.payment());
        assertFalse(numbered.shouldPost());
        assertTrue(numbered.shouldPost(false));
        assertTrue(draft.shouldPost(false));
        assertNull(Bill.parse(Bill.WECHAT, List.of("微信")));
        assertNull(Bill.parse(Bill.WECHAT, List.of("支付成功", "¥12.34", "45.67")));
    }

    @Test public void alipayPaymentResultPostsFromMerchantAmountAndTender() {
        var now = java.time.Instant.parse("2026-11-15T16:00:00Z");
        var zone = java.time.ZoneId.of("Asia/Shanghai");
        Bill bill = Bill.parse(Bill.ALIPAY, List.of("支付成功", "¥4.90", "U净",
                "付款方式：中国银行储蓄卡(9385)"));
        assertNotNull(bill);
        assertTrue(bill.successPage());
        assertTrue(bill.order().isEmpty());
        assertTrue(bill.tradeTime().isEmpty());
        assertEquals("U净", bill.merchant());
        assertEquals(490, bill.cents());
        assertEquals("9385", bill.lastFour());
        assertTrue(bill.shouldPost());
    }

    @Test public void alipayPaymentResultWithoutTenderWaitsForTheDetailPage() {
        // 付款结果页顶部的金额可能还是原订单金额（优惠 0.25 未扣），账户也未知。
        Bill result = Bill.parse(Bill.ALIPAY, List.of("支付成功", "¥15.10", "四川师范大学", "完成"));
        assertNotNull(result);
        assertTrue(result.successPage());
        assertEquals(1510, result.cents());
        assertEquals("", result.payment());
        assertEquals("四川师范大学", result.merchant());
        assertFalse(result.shouldPost());
        assertTrue(result.shouldPost(false));
    }

    @Test public void orderlessPaymentResultDedupesWithinTheHour() {
        var zone = java.time.ZoneId.of("Asia/Shanghai");
        var now = java.time.Instant.parse("2026-11-15T16:00:00Z");
        Bill once = Bill.parse(Bill.WECHAT, List.of("微信支付成功", "示例商家", "12.34", "完成"));
        Bill twice = Bill.parse(Bill.WECHAT, List.of("微信支付成功", "示例商家", "12.34", "完成"));
        assertEquals(once.fingerprint(now, zone), twice.fingerprint(now.plusSeconds(600), zone));
        assertNotEquals(once.fingerprint(now, zone), once.fingerprint(now.plusSeconds(7200), zone));
    }

    @Test public void recognizesWechatRefundAndOriginalAsSeparateEntries() {
        Bill refund = Bill.parse(Bill.WECHAT, List.of("示例烧烤 -退款", "+100.00", "退款状态", "已退款",
                "退款时间", "2026年11月15日 13:40:50", "退款方式", "零钱",
                "退款单号", "REFUND-TEST-0001", "交易单号", "PAYMENT-TEST-0001", "原订单", "查看原订单"));
        Bill original = Bill.parse(Bill.WECHAT, List.of("示例烧烤", "−100.00", "当前状态", "已退款",
                "支付时间", "2026年11月15日 11:44:12", "商品", "收银测试", "支付方式", "零钱",
                "交易单号", "PAYMENT-TEST-0001", "商户单号", "可在支持的商户扫码退款"));
        assertNotNull(refund);
        assertNotNull(original);
        assertTrue(refund.refund());
        assertFalse(original.refund());
        assertEquals(10000, refund.cents());
        assertEquals(-1, original.direction());
        assertEquals("零钱", refund.payment());
        var standalone = Bill.parse(Bill.WECHAT, List.of("示例烧烤 -退款", "+100.00",
                "退款状态", "已退款", "退款单号", "REFUND-TEST-0001"));
        assertNotNull(standalone);
        assertEquals(refund.fingerprint(), standalone.fingerprint());
        assertNotEquals(original.fingerprint(), refund.fingerprint());
        assertNull(Bill.parse(Bill.WECHAT, List.of("示例烧烤 -退款", "+100.00", "退款状态", "退款中",
                "退款单号", "REFUND-TEST-0001", "交易单号", "PAYMENT-TEST-0001")));
    }

    @Test public void recognizesWechatMiniProgramRefundDetailPage() {
        Bill refund = Bill.parse(Bill.WECHAT, List.of("拼多多平台商户-退款", "+188.10",
                "退款状态", "已退款", "退款时间", "2026年12月3日 13:59:29", "退款方式", "零钱",
                "退款单号", "5030000412202612030000001881",
                "交易单号", "4200001234202612031234567890",
                "原订单", "查看原订单", "本服务由财付通提供", " "));
        assertNotNull(refund);
        assertTrue(refund.refund());
        assertEquals(18810, refund.cents());
        assertEquals(1, refund.direction());
        assertEquals("拼多多平台商户", refund.merchant());
        assertEquals("零钱", refund.payment());
        assertEquals("2026年12月3日 13:59:29", refund.tradeTime());
    }

    @Test public void recognizesAlipayMiniProgramBillWithDecimalAmountAndNoOrderNumber() {
        Bill bill = Bill.parse(Bill.ALIPAY, List.of("火码科技", "11.2元", "交易成功", "订单金额", "13.90",
                "团购神券", "-2.00", "校园价优惠", "-0.70", "支付时间", "2026年12月5日 10:32:52",
                "付款方式", "亲情卡(良辉(刘良辉))", "支付奖励", "立即领取10积分",
                "收款方全称", "上海火码信息科技有限公司", "交易详情", "正新鸡排点餐", "已使用",
                "【正新鸡排】香辣鸡排+大鸡肉串(70g)2串", "共1件", "更多", "账单管理",
                "已解锁\"炸鸡汉堡\"贴纸，去兑换好礼", "账单分类", "餐饮美食", "标签", "请选择", "账单详情"));
        assertNotNull(bill);
        assertEquals(1120, bill.cents());
        assertEquals(-1, bill.direction());
        assertEquals("火码科技", bill.merchant());
        assertEquals("亲情卡(良辉(刘良辉))", bill.payment());
        assertEquals("2026年12月5日 10:32:52", bill.tradeTime());
        assertTrue(bill.order().isEmpty());
        assertTrue(bill.shouldPost());
    }

    @Test public void recognizesAlipayMiniProgramBillWithItemDescription() {
        Bill bill = Bill.parse(Bill.ALIPAY, List.of("美团", "29.8元", "交易成功", "支付时间",
                "2026年12月5日 09:30:20", "付款方式", "亲情卡(良辉(刘良辉))",
                "商品说明", "高济药房（龙泉驿区大面街道龙城大道店）-美团App-…",
                "支付奖励", "立即领取15积分", "收款方全称", "北京三快在线科技有限公司",
                "更多", "账单管理", "已解锁\"休闲娱乐\"贴纸，去兑换好礼", "账单分类", "文化休闲",
                "标签", "请选择", "使用记账本，查看自定义分类、标签统计", "计入收支", "开关",
                "备注", "添加", "账单详情"));
        assertNotNull(bill);
        assertEquals(2980, bill.cents());
        assertEquals(-1, bill.direction());
        assertEquals("美团", bill.merchant());
        assertEquals("亲情卡(良辉(刘良辉))", bill.payment());
        assertEquals("2026年12月5日 09:30:20", bill.tradeTime());
        assertTrue(bill.order().isEmpty());
        assertTrue(bill.shouldPost());
    }

    @Test public void recognizesAlipayAutoDebitTransitDetail() {
        List<String> nodes = List.of("成都地铁运营有限公司", "5.40", "自动扣款成功",
                "管理自动扣款", "免密支付", "支付时间", "2026-12-16 00:14:41",
                "付款方式", "亲情卡(良辉(刘良辉))", "商品说明", "13号线龙安——7号线二仙桥",
                "乘车时间", "2026-12-16 00:14:39", "支付奖励", "立即领取10积分",
                "收款方全称", "成都地铁运营有限公司", "服务详情", "成都地铁乘车码",
                "进入小程序", "更多", "账单管理", "已解锁\"市内交通\"贴纸，去兑换好礼",
                "账单分类", "交通出行", "标签", "请选择", "为您推荐", "旅行公交地铁", "通勤",
                "返回", "账单详情");
        Bill bill = Bill.parse(Bill.ALIPAY, nodes);
        assertNotNull(bill);
        assertEquals(540, bill.cents());
        assertEquals(-1, bill.direction());
        assertEquals("成都地铁运营有限公司", bill.merchant());
        assertEquals("亲情卡(良辉(刘良辉))", bill.payment());
        assertEquals("2026-12-16 00:14:41", bill.tradeTime());
        assertTrue(bill.order().isEmpty());
        assertTrue(bill.shouldPost());
        assertEquals(bill.fingerprint(), Bill.parse(Bill.ALIPAY, nodes).fingerprint());
        Bill merged = Bill.parse(Bill.ALIPAY, List.of(
                "账单详情 成都地铁运营有限公司 5.40 自动扣款成功 支付时间：2026-12-16 00:14:41 付款方式：亲情卡(良辉(刘良辉))"));
        assertNotNull(merged);
        assertEquals(540, merged.cents());
        assertEquals("成都地铁运营有限公司", merged.merchant());
        assertNull(Bill.parse(Bill.ALIPAY, List.of("成都地铁运营有限公司", "5.40", "自动扣款处理中",
                "支付时间", "2026-12-16 00:14:41", "付款方式", "亲情卡(良辉(刘良辉))", "账单详情")));
    }

    @Test public void recognizesAlipayHuabeiRepaymentAsExpense() {
        Bill bill = Bill.parse(Bill.ALIPAY, List.of("花呗", "208.16元", "还款成功", "创建时间",
                "2026年12月5日 09:48:34", "付款方式", "中国银行储蓄卡(9385)", "还款到", "花呗",
                "服务详情", "花呗主动还款-2027年01月账单", "查看详情", "更多", "账单管理",
                "我的消费图鉴", "账单分类", "信用借还", "标签", "请选择", "为您推荐", "还款",
                "计入收支", "开关", "备注", "添加", "对此订单有疑问", "账单详情"));
        assertNotNull(bill);
        assertFalse(bill.transfer());
        assertEquals("", bill.transferTo());
        assertEquals(20816, bill.cents());
        assertEquals(-1, bill.direction());
        assertEquals("花呗还款", bill.merchant());
        assertEquals("中国银行储蓄卡(9385)", bill.payment());
        assertEquals("9385", bill.lastFour());
        assertEquals("2026年12月5日 09:48:34", bill.tradeTime());
        assertTrue(bill.shouldPost());
    }

    @Test public void recognizesAlipayCampusBillWithNfcDiscount() {
        Bill bill = Bill.parse(Bill.ALIPAY, List.of("四川师范大学", "11.7元", "交易成功", "订单金额", "11.90",
                "碰一下立减", "-0.20", "支付时间", "2026年12月5日 12:16:00", "付款方式",
                "亲情卡(良辉(刘良辉))", "商品说明", "四川师范大学", "查看购物详情",
                "支付奖励", "立即领取10积分", "收单机构", "招商银行股份有限公司",
                "清算机构", "网联清算有限公司", "更多", "账单管理",
                "已解锁\"休闲娱乐\"贴纸，去兑换好礼", "账单分类", "教育培训", "标签", "请选择",
                "为您推荐", "学费", "账单详情"));
        assertNotNull(bill);
        assertEquals(1170, bill.cents());
        assertEquals(-1, bill.direction());
        assertEquals("四川师范大学", bill.merchant());
        assertEquals("亲情卡(良辉(刘良辉))", bill.payment());
        assertEquals("2026年12月5日 12:16:00", bill.tradeTime());
        assertTrue(bill.shouldPost());
    }

    @Test public void recognizesWechatPurchaseAndRedPacketDetails() {
        Bill purchase = Bill.parse(Bill.WECHAT, List.of("综合商城", "−17.50", "当前状态", "支付成功",
                "支付时间", "2026年11月13日 23:48:37", "商品", "商户单号", "MERCHANT-TEST-0001",
                "支付方式", "亲属卡(示例)", "交易单号", "PAYMENT-TEST-0002"));
        Bill gift = Bill.parse(Bill.WECHAT, List.of("微信红包-来自示例群", "+0.40", "当前状态", "已存入零钱",
                "红包详情", "查看", "收款时间", "2026年11月15日 19:53:56", "交易单号", "PAYMENT-TEST-0003"));
        assertNotNull(purchase);
        assertNotNull(gift);
        assertEquals("综合商城", purchase.merchant());
        assertEquals(1750, purchase.cents());
        assertEquals(-1, purchase.direction());
        assertFalse(purchase.successPage());
        assertEquals("亲属卡(示例)", purchase.payment());
        assertEquals("零钱", gift.payment());
        assertEquals(40, gift.cents());
        assertEquals(1, gift.direction());
        assertFalse(gift.refund());
        assertTrue(gift.shouldPost());
    }

    @Test public void recognizesWechatRedPacketOpenPageIntoChange() {
        var zone = java.time.ZoneId.of("Asia/Shanghai");
        var now = java.time.Instant.parse("2026-11-15T16:00:00Z");
        List<String> page = List.of("图片", "叶嘉峻（24 电信）的红包", "恭喜发财，大吉大利",
                "34.00", "元", "已存入零钱，可直接转账", "回复表情到聊天", "返回", "更多");
        Bill gift = Bill.parse(Bill.WECHAT, page);
        assertNotNull(gift);
        assertEquals("微信红包", gift.merchant());
        assertEquals("零钱", gift.payment());
        assertEquals(3400, gift.cents());
        assertEquals(1, gift.direction());
        assertTrue(gift.order().isEmpty());
        assertTrue(gift.tradeTime().isEmpty());
        assertTrue(gift.shouldPost());
        assertEquals(gift.fingerprint(now, zone), gift.fingerprint(now.plusSeconds(900), zone));
        assertNotEquals(gift.fingerprint(now, zone), gift.fingerprint(now.plusSeconds(7200), zone));
        // 合并成一个金额节点的版本同样识别。
        Bill merged = Bill.parse(Bill.WECHAT, List.of("示例用户的红包", "0.88元", "已存入零钱，可直接转账"));
        assertNotNull(merged);
        assertEquals(88, merged.cents());
        // 还没领取或金额不完整时不做账。
        assertNull(Bill.parse(Bill.WECHAT, List.of("示例用户的红包", "开", "恭喜发财，大吉大利")));
        assertNull(Bill.parse(Bill.WECHAT, List.of("示例用户的红包", "已存入零钱，可直接转账")));
    }

    @Test public void recognizesWechatTransferReceiptPageIntoChange() {
        List<String> page = List.of("你已收款，资金已存入零钱¥49.00", "零钱余额",
                "2026年11月18日 20:13:58", "2026年11月18日 20:14:06", "账单详情");
        Bill transfer = Bill.parse(Bill.WECHAT, page);
        assertNotNull(transfer);
        assertEquals("微信转账收款", transfer.merchant());
        assertEquals("零钱", transfer.payment());
        assertEquals(4900, transfer.cents());
        assertEquals(1, transfer.direction());
        assertEquals("2026年11月18日 20:14:06", transfer.tradeTime());
        assertTrue(transfer.order().isEmpty());
        assertTrue(transfer.successPage());
        assertTrue(transfer.shouldPost());
        // 收款时间和金额都在页面上，重复扫描按同一指纹判重。
        assertEquals(transfer.fingerprint(), Bill.parse(Bill.WECHAT, page).fingerprint());
        assertNull(Bill.parse(Bill.WECHAT, List.of("你已收款", "零钱余额", "账单详情")));
    }

    @Test public void recognizesWechatQrReceiptPageIntoChange() {
        String order = "10000599012026111801234567890123";
        List<String> page = List.of("二维码收款-来自示例用户", "+34.00", "当前状态", "已收钱",
                "收款方备注", "二维码收款", "收款时间", "2026年11月18日 20:19:04",
                "转账单号", order, "账单服务", "申请电子凭证", "查看往来交易", "本服务由财付通提供");
        Bill receipt = Bill.parse(Bill.WECHAT, page);
        assertNotNull(receipt);
        assertEquals("二维码收款", receipt.merchant());
        assertEquals("零钱", receipt.payment());
        assertEquals(3400, receipt.cents());
        assertEquals(1, receipt.direction());
        assertEquals(order, receipt.order());
        assertEquals("2026年11月18日 20:19:04", receipt.tradeTime());
        assertFalse(receipt.successPage());
        assertTrue(receipt.shouldPost());
        assertEquals(receipt.fingerprint(), Bill.parse(Bill.WECHAT, page).fingerprint());
        // 没有收到钱、页面也不完整的收款页不做账。
        assertNull(Bill.parse(Bill.WECHAT, List.of("二维码收款-来自示例用户", "+34.00",
                "当前状态", "未支付", "收款时间", "2026年11月18日 20:19:04")));
    }

    @Test public void recognizesWechatQrPaymentToPerson() {
        String order = "10000599012026111901234567890123";
        List<String> page = List.of("GHP一龚和平", "主页", "交易详情", "-8.00",
                "扫二维码付款-给GHP一龚和平", "当前状态", "支付成功", "收款方备注", "二维码收款",
                "支付方式", "亲属卡(明哥)", "转账时间", "2026年11月19日 17:07:55",
                "转账单号", order, "交易服务", "对订单有疑惑", "发起群收款", "本服务由财付通提供");
        Bill payment = Bill.parse(Bill.WECHAT, page);
        assertNotNull(payment);
        assertFalse(payment.transfer());
        assertEquals("GHP一龚和平", payment.merchant());
        assertEquals("亲属卡(明哥)", payment.payment());
        assertEquals(800, payment.cents());
        assertEquals(-1, payment.direction());
        assertEquals(order, payment.order());
        assertEquals("2026年11月19日 17:07:55", payment.tradeTime());
        assertFalse(payment.successPage());
        assertTrue(payment.shouldPost());
        assertEquals(payment.fingerprint(), Bill.parse(Bill.WECHAT, page).fingerprint());
        // 还没付款成功时不记账。
        assertNull(Bill.parse(Bill.WECHAT, List.of("GHP一龚和平", "交易详情", "-8.00",
                "扫二维码付款-给GHP一龚和平", "当前状态", "待支付", "支付方式", "亲属卡(明哥)",
                "转账时间", "2026年11月19日 17:07:55", "转账单号", order)));
    }

    @Test public void recognizesWechatWithdrawalAsTransferBetweenOwnAccounts() {
        String order = "10000599012026111801234567890123";
        List<String> page = List.of("零钱提现-到招商银行(8639)", "635.31", "当前状态", "发起提现",
                "2026年11月18日 18:50:08", "银行处理中", " ", "银行告知已到账",
                "2026年11月18日 18:50:09", "如有疑问，请 ", "联系银行客服", "提现金额", "￥635.00",
                "服务费", "￥0.31", "申请时间", "2026年11月18日 18:50:08", "到账时间",
                "2026年11月18日 18:50:09", "提现银行", "招商银行(8639)", "提现单号", order,
                "本服务由财付通提供");
        Bill transfer = Bill.parse(Bill.WECHAT, page);
        assertNotNull(transfer);
        assertTrue(transfer.transfer());
        assertEquals("零钱提现", transfer.merchant());
        assertEquals("零钱", transfer.payment());
        assertEquals("招商银行(8639)", transfer.transferTo());
        assertEquals(63500, transfer.cents());
        assertEquals(31, transfer.feeCents());
        assertEquals(-1, transfer.direction());
        assertEquals(order, transfer.order());
        assertEquals("2026年11月18日 18:50:09", transfer.tradeTime());
        assertTrue(transfer.shouldPost());
        assertNotEquals(transfer.fingerprint(), transfer.feeFingerprint());
        assertEquals(transfer.fingerprint(), Bill.parse(Bill.WECHAT, page).fingerprint());
        // 还在处理中或没有到账时间的提现不做账。
        assertNull(Bill.parse(Bill.WECHAT, List.of("零钱提现-到招商银行(8639)", "635.31",
                "当前状态", "银行处理中", "提现金额", "￥635.00", "服务费", "￥0.31",
                "提现银行", "招商银行(8639)", "提现单号", order)));
    }

    @Test public void recognizesWechatBankCardRechargeAsTransferIntoChange() {
        String order = "10000599012026111801234567890123";
        List<String> page = List.of("零钱充值-来自中国银行(9385)", "385.00", "当前状态", "充值完成",
                "充值时间", "2026年11月18日 18:42:35", "支付方式", "中国银行", "交易单号", order,
                "本服务由财付通提供");
        Bill transfer = Bill.parse(Bill.WECHAT, page);
        assertNotNull(transfer);
        assertTrue(transfer.transfer());
        assertEquals("零钱充值", transfer.merchant());
        assertEquals("中国银行(9385)", transfer.payment());
        assertEquals("零钱", transfer.transferTo());
        assertEquals("9385", transfer.lastFour());
        assertEquals(38500, transfer.cents());
        assertEquals(-1, transfer.direction());
        assertEquals(order, transfer.order());
        assertEquals("2026年11月18日 18:42:35", transfer.tradeTime());
        assertEquals(0, transfer.feeCents());
        assertTrue(transfer.shouldPost());
        assertEquals(transfer.fingerprint(), Bill.parse(Bill.WECHAT, page).fingerprint());
        // 充值还没完成时不做账。
        assertNull(Bill.parse(Bill.WECHAT, List.of("零钱充值-来自中国银行(9385)", "385.00",
                "当前状态", "充值中", "充值时间", "2026年11月18日 18:42:35",
                "支付方式", "中国银行", "交易单号", order)));
    }

    @Test public void recognizesAlipayTransferToBankAsOwnAccountTransfer() {
        List<String> page = List.of("中国银行", "9000元", "转出成功", "创建时间", "2026-07-09 12:19:40",
                "转出进度", "提交银行处理", "07-09 12:19", "银行处理中", "07-09 12:19",
                "银行入账成功", "07-09 12:19", "进度说明", "银行反馈已入账，如有疑问请联系银行客服",
                "转出说明", "余利宝-转出到银行卡", "转入账户", "中国银行(9385)", "更多",
                "账单管理", "我的消费图鉴", "账单分类", "投资理财", "标签", "请选择",
                "使用记账本，查看自定义分类、标签统计", "账单详情");
        Bill transfer = Bill.parse(Bill.ALIPAY, page);
        assertNotNull(transfer);
        assertTrue(transfer.transfer());
        assertEquals("转出到银行卡", transfer.merchant());
        assertEquals("余利宝", transfer.payment());
        assertEquals("中国银行(9385)", transfer.transferTo());
        assertEquals(900000, transfer.cents());
        assertEquals(-1, transfer.direction());
        assertEquals("2026-07-09 12:19:40", transfer.tradeTime());
        assertTrue(transfer.order().isEmpty());
        assertTrue(transfer.shouldPost());
        assertEquals(transfer.fingerprint(), Bill.parse(Bill.ALIPAY, page).fingerprint());
        // 没写清转出账户时按支付宝余额处理。
        Bill plain = Bill.parse(Bill.ALIPAY, List.of("9000元", "转出成功", "创建时间", "2026-07-09 12:19:40",
                "转出说明", "转出到银行卡", "转入账户", "中国银行(9385)"));
        assertNotNull(plain);
        assertEquals("余额", plain.payment());
        // 还在处理中的转出不做账。
        assertNull(Bill.parse(Bill.ALIPAY, List.of("9000元", "创建时间", "2026-07-09 12:19:40",
                "转出说明", "余利宝-转出到银行卡", "转入账户", "中国银行(9385)", "银行处理中")));
    }

    @Test public void alipayDetailRequiresExplicitPlusForIncome() {
        List<String> fields = List.of("账单详情", "示例出行", "1.00", "交易成功", "支付时间",
                "2026-11-15 20:55:24", "付款方式", "亲情卡(示例)", "商品说明", "示例观光车",
                "收单机构", "示例机构", "更多");
        Bill purchase = Bill.parse(Bill.ALIPAY, fields);
        assertNotNull(purchase);
        assertEquals(100, purchase.cents());
        assertEquals(-1, purchase.direction());
        assertEquals("亲情卡(示例)", purchase.payment());
        assertTrue(purchase.order().isEmpty());
        var incomeFields = new java.util.ArrayList<>(fields);
        incomeFields.set(2, "+1.00");
        assertEquals(1, Bill.parse(Bill.ALIPAY, incomeFields).direction());
        assertNull(Bill.parse(Bill.ALIPAY, List.of("账单详情", "1.00", "交易成功")));
    }

    @Test public void recognizesWechatTransferAndUsesReceiptTime() {
        Bill transfer = Bill.parse(Bill.WECHAT, List.of("转账-来自示例用户", "+10.00",
                "当前状态", "已存入零钱", "转账说明", "微信转账", "转账时间", "2026年11月15日 12:19:24",
                "收款时间", "2026年11月15日 12:20:14", "转账单号", "123456789000000000000000000001"));
        assertNotNull(transfer);
        assertEquals("微信转账收款", transfer.merchant());
        assertEquals(1, transfer.direction());
        assertEquals(1000, transfer.cents());
        assertEquals("零钱", transfer.payment());
        assertEquals("2026年11月15日 12:20:14", transfer.tradeTime());
        assertNull(Bill.parse(Bill.WECHAT, List.of("转账-来自示例用户", "+10.00", "当前状态", "待收款",
                "收款时间", "2026年11月15日 12:20:14", "转账单号", "123456789000000000000000000001")));
    }

    @Test public void groupsWrappedOrderNumberIntoOneIdentity() {
        String first = "123456789000000000000000000002";
        String second = "123456789";
        var fields = new java.util.ArrayList<>(List.of("群收款-来自示例群", "+22.89",
                "当前状态", "已存入零钱", "收款详情", "查看", "收款时间", "2026年11月8日 20:42:42", "交易单号"));
        fields.add(first);
        fields.add(second);
        Bill wrapped = Bill.parse(Bill.WECHAT, fields);
        assertNotNull(wrapped);
        assertEquals("微信群收款", wrapped.merchant());
        assertEquals(2289, wrapped.cents());
        assertEquals(1, wrapped.direction());
        assertEquals("零钱", wrapped.payment());
        assertEquals(first + second, wrapped.order());
        fields.remove(fields.size() - 1);
        fields.set(fields.size() - 1, first + second);
        assertEquals(wrapped.fingerprint(), Bill.parse(Bill.WECHAT, fields).fingerprint());
        fields.set(fields.size() - 1, first + "\n" + second);
        assertEquals(wrapped.fingerprint(), Bill.parse(Bill.WECHAT, fields).fingerprint());
    }

    @Test public void alipayReadsMergedAndReorderedAccessibilityNodes() {
        Bill merged = Bill.parse(Bill.ALIPAY, List.of(
                "账单详情 示例出行 1.00 交易成功 支付时间：2026-11-15 20:55:24 付款方式：亲情卡(示例) 商品说明：观光车"));
        assertNotNull(merged);
        assertEquals(100, merged.cents());
        assertEquals(-1, merged.direction());
        assertEquals("示例出行", merged.merchant());
        assertEquals("亲情卡(示例)", merged.payment());
        assertTrue(merged.order().isEmpty());

        Bill reordered = Bill.parse(Bill.ALIPAY, List.of("支付时间：2026-11-15 20:47:35",
                "付款方式：亲情卡(示例)", "交易成功", "账单详情", "示例商户", "46.41"));
        assertNotNull(reordered);
        assertEquals(4641, reordered.cents());
        assertEquals(-1, reordered.direction());
        assertEquals("示例商户", reordered.merchant());
        assertNull(Bill.parse(Bill.ALIPAY, List.of("支付时间：2026-11-15 20:47:35", "交易成功",
                "账单详情", "示例商户", "46.41", "20.00")));
        assertNull(Bill.parse(Bill.ALIPAY, List.of("账单详情", "付款方式：亲情卡", "46.41", "支付失败")));
    }

    @Test public void alipayWebViewExposesWholeYuanAndNativeTitleLast() {
        List<String> nodes = List.of("示例出行", "1元", "交易成功", "支付时间",
                "2026-11-15 20:55:24", "2026-11-15 20:55:24", "付款方式",
                "亲情卡(示例)", "商品说明", "观光车", "支付奖励", "立即领取10积分",
                "收款方全称", "示例公司", "更多", "账单管理", "账单分类", "返回", "账单详情");
        Bill bill = Bill.parse(Bill.ALIPAY, nodes);
        assertNotNull(bill);
        assertEquals(100, bill.cents());
        assertEquals(-1, bill.direction());
        assertEquals("示例出行", bill.merchant());
        assertEquals("亲情卡(示例)", bill.payment());
        assertTrue(bill.order().isEmpty());

        var reordered = new java.util.ArrayList<>(nodes);
        reordered.remove("1元");
        reordered.add("1元");
        assertEquals(bill.cents(), Bill.parse(Bill.ALIPAY, reordered).cents());
        var bareNumber = new java.util.ArrayList<>(nodes);
        bareNumber.set(1, "1");
        assertNull(Bill.parse(Bill.ALIPAY, bareNumber));
    }

    @Test public void alipayUsesHeadlineAmountBeforeOrderAndDiscountRows() {
        Bill discounted = Bill.parse(Bill.ALIPAY, List.of("示例出行", "0.79元", "交易成功",
                "订单金额", "1.00", "1.00", "碰一下立减", "-0.21", "-0.21", "支付时间",
                "2026-11-15 20:07:54", "2026-11-15 20:07:54", "付款方式", "亲情卡(示例)", "账单详情"));
        assertNotNull(discounted);
        assertEquals(79, discounted.cents());
        assertEquals(-1, discounted.direction());
        assertEquals("亲情卡(示例)", discounted.payment());
        assertTrue(discounted.order().isEmpty());
        assertNull(Bill.parse(Bill.ALIPAY, List.of("示例出行", "交易成功",
                "订单金额", "1.00", "碰一下立减", "-0.21", "支付时间", "2026-11-15 20:07:54", "账单详情")));
    }

    @Test public void alipaySubtractsDiscountWhenThePageShowsNoPaidAmount() {
        // 付款结果页顶部是原订单金额 15.10，优惠单独一行，实付 14.85。
        Bill row = Bill.parse(Bill.ALIPAY, List.of("四川师范大学", "¥15.10", "支付成功",
                "订单金额", "15.10", "优惠", "-0.25", "付款方式：账户余额"));
        assertNotNull(row);
        assertEquals(1485, row.cents());
        assertEquals(-1, row.direction());
        assertEquals("四川师范大学", row.merchant());
        Bill inline = Bill.parse(Bill.ALIPAY, List.of("¥15.10", "支付成功", "四川师范大学",
                "优惠：-0.25"));
        assertNotNull(inline);
        assertEquals(1485, inline.cents());
        // 「已优惠」说明金额里已经扣过，不能再减一次。
        Bill applied = Bill.parse(Bill.ALIPAY, List.of("¥14.85", "支付成功", "四川师范大学",
                "已优惠：0.25"));
        assertNotNull(applied);
        assertEquals(1485, applied.cents());
        // 订单金额与页头金额、优惠都对不上时不猜。
        Bill mismatched = Bill.parse(Bill.ALIPAY, List.of("¥12.00", "支付成功", "四川师范大学",
                "订单金额", "15.10", "优惠：-0.25"));
        assertNotNull(mismatched);
        assertEquals(1200, mismatched.cents());
    }

    @Test public void alipayReadsDirectionPrefixAndIgnoresBusinessOrderInDescription() {
        var fields = new java.util.ArrayList<>(List.of("示例云服务", "支出10元", "交易成功", "支付时间",
                "2026-11-16 00:35:35", "付款方式", "示例银行储蓄卡(1234)", "商品说明",
                "充值:示例服务购买,业务交易号:CFPTEST1234567890", "收款方全称", "示例公司", "更多", "账单详情"));
        Bill expense = Bill.parse(Bill.ALIPAY, fields);
        assertNotNull(expense);
        assertEquals(1000, expense.cents());
        assertEquals(-1, expense.direction());
        assertEquals("示例云服务", expense.merchant());
        assertEquals("示例银行储蓄卡(1234)", expense.payment());
        assertEquals("1234", expense.lastFour());
        assertTrue(expense.order().isEmpty());

        fields.set(1, "收入： 10.00元");
        Bill income = Bill.parse(Bill.ALIPAY, fields);
        assertNotNull(income);
        assertEquals(1000, income.cents());
        assertEquals(1, income.direction());
        fields.add("支付宝交易号:ALIPAYTEST1234567890");
        assertEquals("ALIPAYTEST1234567890", Bill.parse(Bill.ALIPAY, fields).order());
    }

    @Test public void alipayRemovesDebitOrderActionFromTender() {
        Bill expense = Bill.parse(Bill.ALIPAY, List.of("示例商户", "支出144.74元", "交易成功",
                "支付时间", "2026-11-16 00:19:42", "付款方式", "网商银行储蓄卡(1234) 查看扣款顺序",
                "商品说明", "示例消费", "收单机构", "示例收单银行", "账单详情"));
        assertNotNull(expense);
        assertEquals(14474, expense.cents());
        assertEquals(-1, expense.direction());
        assertEquals("网商银行储蓄卡(1234)", expense.payment());
        assertEquals("1234", expense.lastFour());
        assertTrue(expense.order().isEmpty());
    }

    @Test public void wechatMiniProgramTradeDetailReadsWebViewFields() {
        var now = java.time.Instant.parse("2026-11-16T03:30:40Z");
        var zone = java.time.ZoneId.of("Asia/Shanghai");
        List<String> nodes = List.of("返回", "京东", "设置", "京东", "喜欢", "等753万+人喜欢",
                "小程序", "点外卖领国补", "服务", "交易详情", "-10.30", "京东",
                "当前状态", "支付成功", "支付时间", "2026年11月16日 11:30:15",
                "商品", "京东-订单编号420000272420261116", "商户全称", "江苏京东信息技术有限公司",
                "收单机构", "财付通支付科技有限公司", "支付方式", "亲属卡(明哥)",
                "交易单号", "4200002724202611161234567890", "商户单号", "3712345678901",
                "交易服务", "对订单有疑惑", "发起群收款", "在此商户的交易", "申请电子凭证");
        Bill bill = Bill.parse(Bill.WECHAT, nodes);
        assertNotNull(bill);
        assertEquals("京东", bill.merchant());
        assertEquals(1030, bill.cents());
        assertEquals(-1, bill.direction());
        assertEquals("亲属卡(明哥)", bill.payment());
        assertEquals("4200002724202611161234567890", bill.order());
        assertEquals("2026年11月16日 11:30:15", bill.tradeTime());
        assertFalse(bill.successPage());
        assertTrue(bill.shouldPost());
    }

    @Test public void wechatEnglishReceiptPageKeepsMerchantAndAccount() {
        var now = java.time.Instant.parse("2026-11-15T23:11:20Z");
        var zone = java.time.ZoneId.of("Asia/Shanghai");
        List<String> nodes = List.of("匠工老面小笼包", "-6.00",
                "Current Status", "Payment successful",
                "Payment Time", "2026/11/16 07:10:53",
                "Products", "匠工老面小笼包",
                "Merchant", "商户_钟敏",
                "Acquirer", "拉卡拉支付股份有限公司",
                "Payment Method", "Balance",
                "Transaction Order No.", "4200002724202611161234567890",
                "Merchant Order No.", "3712345678902",
                "Merchant Mini Program 收钱吧", "Transaction Services", "Suspicious transaction");
        Bill bill = Bill.parse(Bill.WECHAT, nodes);
        assertNotNull(bill);
        assertEquals("商户_钟敏", bill.merchant());
        assertEquals(600, bill.cents());
        assertEquals(-1, bill.direction());
        assertEquals("零钱", bill.payment());
        assertEquals("4200002724202611161234567890", bill.order());
        assertEquals("2026/11/16 07:10:53", bill.tradeTime());
        assertTrue(bill.shouldPost());
        assertEquals("当前状态：支付成功", Bill.wechatLabel("Current Status: Payment successful"));
        assertNull(Bill.parse(Bill.WECHAT, List.of("-6.00", "Products", "小笼包",
                "Current Status", "Payment failed")));
    }

    @Test public void alipayEnglishBillDetailKeepsAmountMerchantAndCardTail() {
        var now = java.time.Instant.parse("2026-11-15T21:34:10Z");
        var zone = java.time.ZoneId.of("Asia/Shanghai");
        List<String> nodes = List.of("阿里云", "支出5元", "Transaction successful",
                "Payment time", "2026/11/16 05:33:33",
                "Payment method", "BOC Debit Card(3985) ",
                "Item description", "充值:阿里云服务购买,业务交易号:CFPTEST1234567890",
                "Bonus", "立即领取10积分",
                "Full name of payee", "阿里云计算有限公司",
                "More", "Bill Management", "Transactions Category", "Daily",
                "Included in statistics", "Notes", "Add", "Contact Merchant",
                "View transaction records", "Back", "Transaction Details", "View all", "Translate");
        Bill bill = Bill.parse(Bill.ALIPAY, nodes);
        assertNotNull(bill);
        assertEquals(500, bill.cents());
        assertEquals(-1, bill.direction());
        assertEquals("阿里云", bill.merchant());
        assertEquals("BOC Debit Card(3985)", bill.payment());
        assertEquals("3985", bill.lastFour());
        assertEquals("2026/11/16 05:33:33", bill.tradeTime());
        assertTrue(bill.order().isEmpty());
        // 没有交易单号但时间与付款方式齐备，按时间+金额+商家+付款方式去重后直接入账。
        assertTrue(bill.shouldPost());
        assertEquals("支付方式：余额", Bill.alipayLabel("Payment method: Balance"));
        assertNull(Bill.parse(Bill.ALIPAY, List.of("阿里云", "支出5元", "Payment failed",
                "Payment time", "2026/11/16 05:33:33")));
    }

    @Test public void alipayDetailWithoutOrderStillPosts() {
        var now = java.time.Instant.parse("2026-11-16T04:56:00Z");
        var zone = java.time.ZoneId.of("Asia/Shanghai");
        List<String> nodes = List.of("账单详情", "阿里云", "支出10元", "交易成功", "支付时间",
                "2026-11-16 12:55:18", "付款方式", "网商银行储蓄卡(6627) ", "商品说明",
                "充值:阿里云服务购买,业务交易号:CFPTEST1234567890", "支付奖励", "立即领取10积分",
                "收款方全称", "阿里云计算有限公司", "更多", "账单管理", "已解锁日用百货贴纸",
                "账单分类", "日用百货", "标签", "请选择", "为您推荐", "日用品", "计入收支", "开关",
                "备注", "添加", "联系商家", "查看往来记录");
        Bill bill = Bill.parse(Bill.ALIPAY, nodes);
        assertNotNull(bill);
        assertEquals(1000, bill.cents());
        assertEquals(-1, bill.direction());
        assertEquals("阿里云", bill.merchant());
        assertEquals("网商银行储蓄卡(6627)", bill.payment());
        assertEquals("6627", bill.lastFour());
        assertEquals("2026-11-16 12:55:18", bill.tradeTime());
        assertTrue(bill.order().isEmpty());
        assertTrue(bill.shouldPost());
    }

    @Test public void chineseSystemKeepsEnglishWordsAsData() {
        java.util.Locale.setDefault(java.util.Locale.SIMPLIFIED_CHINESE);
        Bill bill = Bill.parse(Bill.WECHAT, List.of("Balance", "-6.00", "当前状态", "支付成功",
                "支付时间", "2026年11月16日 07:10:53", "支付方式", "零钱",
                "交易单号", "4200002724202611161234567890"));
        assertNotNull(bill);
        assertEquals("Balance", bill.merchant());
        assertEquals("零钱", bill.payment());
        assertEquals(600, bill.cents());
        assertFalse(Bill.englishInterface());
        assertTrue(Bill.englishPage(List.of("Current Status", "Payment successful")));
        Bill english = Bill.parse(Bill.WECHAT, List.of("匠工老面小笼包", "-6.00",
                "Current Status", "Payment successful", "Payment Time", "2026/11/16 07:10:53",
                "Payment Method", "Balance", "Transaction Order No.", "4200002724202611161234567890"));
        assertNotNull(english);
        assertEquals("零钱", english.payment());
        assertEquals("匠工老面小笼包", english.merchant());
    }

    @Test public void categoriesAreSingleLevelAndDirectionSpecific() {
        assertEquals(11, Categories.forDirection(-1).size());
        assertEquals(5, Categories.forDirection(1).size());
        assertEquals("退款", Categories.forDirection(1).get(Categories.REFUND));
        assertFalse(Categories.forDirection(1).containsKey("food"));
        assertEquals("其他收入", Categories.label(Categories.UNKNOWN, 1));
        assertEquals("其他支出", Categories.label(Categories.UNKNOWN, -1));
        assertEquals("其他支出", Categories.label(null, -1));
        assertEquals("餐饮", Categories.label("food", -1));
        assertEquals("other_income", Categories.visibleId(null, 1));
        assertEquals("other_expense", Categories.visibleId(Categories.UNKNOWN, -1));
        assertFalse(Categories.forDirection(-1).containsKey(Categories.UNKNOWN));
    }
}
