package com.gakiji.aiaccount;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class NotifyRulesTest {
    @Test public void parsesObjectWithChineseCategoryAndKeywords() {
        var rules = NotifyRules.parse("""
                {"package":"com.sdu.didi.psnger","name":"滴滴出行","direction":"expense",
                 "category":"交通","merchant":"滴滴出行","keywords":["自动扣款"]}
                """);
        assertEquals(1, rules.size());
        NotifyRule rule = rules.get(0);
        assertEquals("com.sdu.didi.psnger", rule.pkg());
        assertEquals("滴滴出行", rule.name());
        assertEquals("滴滴出行", rule.merchant());
        assertEquals("transport", rule.category());
        assertEquals(-1, rule.direction());
        assertEquals("自动扣款", rule.keywords());
        assertTrue(rule.enabled());
        assertTrue(rule.accepts("滴滴出行 自动扣款成功"));
        assertFalse(rule.accepts("滴滴出行 正在为您寻找车辆"));
    }

    @Test public void parsesArrayAndKeepsIncomeAndIds() {
        var rules = NotifyRules.parse("""
                [{"package":"com.example.a","direction":"income","category":"earned_income"},
                 {"package":"com.example.b","enabled":false,"category":"food"}]
                """);
        assertEquals(2, rules.size());
        assertEquals(1, rules.get(0).direction());
        assertEquals("earned_income", rules.get(0).category());
        assertEquals(-1, rules.get(1).direction());
        assertEquals("food", rules.get(1).category());
        assertFalse(rules.get(1).enabled());
    }

    @Test public void readsAmountFromNotificationText() {
        NotifyRule rule = NotifyRules.parse("{\"package\":\"com.sdu.didi.psnger\"}").get(0);
        assertEquals(2350, NotifyRules.cents(rule, "滴滴出行 自动扣款 23.50 元"));
        assertEquals(2350, NotifyRules.cents(rule, "微信支付：¥23.50"));
        assertEquals(1200, NotifyRules.cents(rule, "人民币12元"));
        assertEquals(0, NotifyRules.cents(rule, "滴滴出行 正在为您寻找车辆"));
        assertEquals(0, NotifyRules.cents(rule, "2026-11-16 12:55:18 订单已完成"));
    }

    @Test public void customAmountPatternWins() {
        NotifyRule rule = NotifyRules.parse("""
                {"package":"com.example.a","amount":"扣款([0-9]+\\\\.[0-9]{2})"}
                """).get(0);
        assertEquals(2350, NotifyRules.cents(rule, "自动扣款23.50，优惠1.00"));
        assertEquals(0, NotifyRules.cents(rule, "自动扣款，稍后提醒"));
    }

    @Test public void rejectsBrokenJson() {
        for (String text : new String[]{"", "{", "{\"name\":\"没有包名\"}",
                "{\"package\":\"com.example.a\",\"amount\":\"(\"}"}) {
            try {
                NotifyRules.parse(text);
                fail("应当拒绝：" + text);
            } catch (IllegalArgumentException expected) {
                assertFalse(expected.getMessage().isBlank());
            }
        }
    }

    @Test public void templateRoundTrips() {
        NotifyRule rule = NotifyRules.parse(NotifyRules.template("com.example.app", "示例应用")).get(0);
        assertEquals("com.example.app", rule.pkg());
        assertEquals("其他支出", Categories.label(rule.category(), -1));
        NotifyRule again = NotifyRules.parse(rule.json()).get(0);
        assertEquals("com.example.app", again.pkg());
        assertEquals(rule.keywords(), again.keywords());
        assertTrue(again.accepts("自动扣款 12 元"));
    }
}
