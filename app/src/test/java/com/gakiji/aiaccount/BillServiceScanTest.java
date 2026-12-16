package com.gakiji.aiaccount;

import android.graphics.Rect;
import android.os.Looper;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.time.Duration;

import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class BillServiceScanTest {
    private BillService service;

    @Before public void createService() throws Exception {
        service = Robolectric.buildService(BillService.class).create().get();
        Cloud.prefs(service).edit().clear().putBoolean("capture", true).putBoolean(RuleSync.AUTO,false).commit();
        RuleSync.init(service);
        Rules.current = RuleFixture.load();
    }

    @org.junit.After public void clearRules() { Rules.current = Rules.EMPTY; }

    @Test public void foregroundFollowsCaptureAndSourceSwitches() {
        service.onServiceConnected();
        try {
            var state = shadowOf(service);
            assertNotNull(state.getLastForegroundNotification());
            assertFalse(state.isForegroundStopped());
            var prefs = Cloud.prefs(service);
            prefs.edit().putBoolean(Bill.WECHAT, false).putBoolean(Bill.ALIPAY, false).commit();
            assertTrue(state.isForegroundStopped());
            prefs.edit().putBoolean(Bill.WECHAT, true).commit();
            assertFalse(state.isForegroundStopped());
            prefs.edit().putBoolean("capture", false).commit();
            assertTrue(state.isForegroundStopped());
        } finally {
            service.onDestroy();
        }
    }

    @Test public void foregroundDeniedDoesNotBreakRegularScan() {
        shadowOf(service).setThrowInStartForeground(new SecurityException("unavailable"));
        service.onServiceConnected();
        try {
            page("交易详情");
            emit(Bill.WECHAT);
            advance(150);
            assertTrue(diagnostic(), diagnostic().contains("1 个文字节点"));
        } finally {
            service.onDestroy();
        }
    }

    private void page(String title) {
        var node = new AccessibilityNodeInfo();
        node.setPackageName(Bill.WECHAT);
        node.setClassName("android.widget.FrameLayout");
        node.setBoundsInScreen(new Rect(0, 0, 100, 200));
        node.setVisibleToUser(true);
        node.setText(title);
        shadowOf(service).setRootInActiveWindow(node);
    }

    private void emit(String pkg) {
        var event = new AccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED);
        event.setPackageName(pkg);
        service.onAccessibilityEvent(event);
    }

    private void advance(int ms) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms));
    }

    private String diagnostic() {
        return Cloud.prefs(service).getString("wechat_diagnostic", "");
    }

    @Test public void overlayEventsDoNotCancelFirstScanOrRetry() {
        page("账单详情");
        emit(Bill.WECHAT);
        advance(20);
        emit(service.getPackageName());
        advance(30);
        assertTrue(diagnostic(), diagnostic().contains("1 个文字节点"));
        page(null);
        emit("com.android.systemui");
        advance(110);
        assertTrue(diagnostic(), diagnostic().contains("0 个文字节点"));
    }

    @Test public void closingInspectorResumesOnCurrentPageWithoutAnotherEvent() {
        page("交易详情");
        service.resumeAfterInspection();
        advance(110);
        assertTrue(diagnostic(), diagnostic().contains("1 个文字节点"));
    }

    @Test public void disabledCaptureAndInterruptStopPendingReads() {
        page("账单详情");
        emit(Bill.WECHAT);
        service.onInterrupt();
        advance(250);
        assertEquals("", diagnostic());
        Cloud.prefs(service).edit().putBoolean("capture", false).commit();
        service.resumeAfterInspection();
        advance(250);
        assertEquals("", diagnostic());
    }
}
