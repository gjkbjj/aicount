package com.gakiji.aiaccount;

import org.json.JSONObject;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class CloudTokenUsageTest {
    @Test public void readsProviderUsageWithoutCountingCacheBreakdownTwice() throws Exception {
        assertEquals(new Cloud.TokenUsage(120, 30, 150), Cloud.TokenUsage.from(new JSONObject("""
                {"usage":{"prompt_tokens":120,"completion_tokens":30,"total_tokens":150,
                "prompt_tokens_details":{"cached_tokens":100},"completion_tokens_details":{"reasoning_tokens":15}}}
                """)));
        assertEquals(new Cloud.TokenUsage(9, 4, 13), Cloud.TokenUsage.from(new JSONObject("""
                {"usage":{"prompt_tokens":9,"completion_tokens":4}}
                """)));
        assertEquals(new Cloud.TokenUsage(0, 0, 0), Cloud.TokenUsage.from(new JSONObject("{}")));
    }

    @Test public void estimatesFlashCostByInputLengthTiers() {
        // 32k 以内：输入 0.2 元/百万，输出 0.8 元/百万。
        assertEquals(7_200L, Cloud.costMicro(0, new Cloud.TokenUsage(32_000, 1_000, 33_000)));
        // 32k–256k：输入 0.6 元/百万，输出 2.4 元/百万。
        assertEquals(360_000L, Cloud.costMicro(0, new Cloud.TokenUsage(200_000, 100_000, 300_000)));
        assertEquals(153_600L, Cloud.costMicro(0, new Cloud.TokenUsage(256_000, 0, 256_000)));
        // 超过 256k：输入 1.2 元/百万，输出 4.8 元/百万。
        assertEquals(408_000L, Cloud.costMicro(0, new Cloud.TokenUsage(300_000, 10_000, 310_000)));
        assertEquals(0L, Cloud.costMicro(0, new Cloud.TokenUsage(0, 0, 0)));
        // 未收录价格的服务商只统计 Token。
        assertEquals(0L, Cloud.costMicro(1, new Cloud.TokenUsage(200_000, 100_000, 300_000)));
        assertEquals(0L, Cloud.costMicro(2, new Cloud.TokenUsage(200_000, 100_000, 300_000)));
        assertEquals("0.96", Cloud.yuan(960_000));
        assertEquals("0.00", Cloud.yuan(3_600));
        assertEquals("1.20", Cloud.yuan(1_200_000));
        assertEquals("1.73", Cloud.yuan(1_728_000));
        assertEquals("0.01", Cloud.yuan(10_771));
        assertEquals("0.00", Cloud.yuan(0));
    }
}
