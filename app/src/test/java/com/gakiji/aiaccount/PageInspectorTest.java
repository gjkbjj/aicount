package com.gakiji.aiaccount;

import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class PageInspectorTest {
    @Test public void distinguishesPlaceholderAndReadableRoots() {
        assertFalse(BillService.hasTree(null, false, false, 0));
        assertFalse(BillService.hasTree("android.webkit.WebView", true, false, 0));
        assertTrue(BillService.hasTree("android.widget.FrameLayout", true, true, 0));
        assertTrue(BillService.hasTree("android.widget.FrameLayout", false, false, 1));
    }

    @Test public void acceptsChildrenEvenWhenRootMetadataIsMissing() {
        assertTrue(BillService.hasTree(null, false, false, 1));
        assertFalse(BillService.hasTree(null, true, true, 0));
    }

    @Test public void diagnosesMissingAndMismatchedWindows() {
        assertEquals("系统未返回窗口根节点", BillService.layoutFailure(false, null, Bill.WECHAT, false));
        assertEquals("根节点缺少包名", BillService.layoutFailure(true, "", Bill.WECHAT, true));
        assertEquals("当前窗口包名已变化", BillService.layoutFailure(true, Bill.ALIPAY, Bill.WECHAT, true));
        assertTrue(BillService.layoutFailure(true, Bill.WECHAT, Bill.WECHAT, false).contains("没有子节点"));
        assertEquals(null, BillService.layoutFailure(true, Bill.WECHAT, Bill.WECHAT, true));
    }

    @Test public void eventFallbackRequiresCurrentWechatWindow() {
        assertTrue(BillService.matchesWechatEvent(Bill.WECHAT, 42, 42));
        assertFalse(BillService.matchesWechatEvent(Bill.WECHAT, 42, 43));
        assertFalse(BillService.matchesWechatEvent(Bill.WECHAT, -1, -1));
        assertFalse(BillService.matchesWechatEvent(Bill.ALIPAY, 42, 42));
        assertFalse(BillService.matchesWechatEvent(null, 42, 42));
    }

    @Test public void flagsOnlyMatchingWechatWindowAfterRetries() {
        assertTrue(BillService.emptyWechatWindow(Bill.WECHAT, Bill.WECHAT, 4));
        assertFalse(BillService.emptyWechatWindow(Bill.WECHAT, Bill.WECHAT, 2));
        assertFalse(BillService.emptyWechatWindow(Bill.WECHAT, null, 4));
        assertFalse(BillService.emptyWechatWindow(Bill.WECHAT, Bill.ALIPAY, 4));
        assertFalse(BillService.emptyWechatWindow(Bill.ALIPAY, Bill.ALIPAY, 4));
    }

    @Test public void burstsCannotPostponeTheFirstScan() {
        long deadline = BillService.scanDeadline(1000, 0, 0, true);
        assertEquals(1040, deadline);
        for (long now = 1001; now < deadline; now++) {
            assertEquals(deadline, BillService.scanDeadline(now, deadline, 0, true));
        }
        assertEquals(1160, BillService.scanDeadline(1041, 0, 1040, true));
    }

    @Test public void boundsExtraRetryToWechat() {
        assertEquals(100, BillService.retryDelay(Bill.WECHAT, 0));
        assertEquals(240, BillService.retryDelay(Bill.WECHAT, 1));
        assertEquals(520, BillService.retryDelay(Bill.WECHAT, 2));
        assertEquals(1000, BillService.retryDelay(Bill.WECHAT, 3));
        assertEquals(0, BillService.retryDelay(Bill.WECHAT, 4));
        assertEquals(0, BillService.retryDelay(Bill.ALIPAY, 2));
    }

    @Test public void treatsWebViewAsDeepContainer() {
        assertTrue(BillService.isWebContainer("android.webkit.WebView"));
        assertFalse(BillService.isWebContainer("android.widget.FrameLayout"));
        assertFalse(BillService.isWebContainer(null));
    }

    @Test public void masksLongIdentifiersAndKeepsUsefulFields() {
        String report = PageInspector.safeText("交易单号：1042814920473520\n实付：46.41\n电话：138 0000 4321");
        assertTrue(report.contains("交易单号：…"));
        assertTrue(report.contains("实付：46.41"));
        assertTrue(report.contains("电话：…"));
        assertFalse(report.contains("4321"));
        assertEquals("交易成功", PageInspector.safeText("交易成功"));
    }
}
