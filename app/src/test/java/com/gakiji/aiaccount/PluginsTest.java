package com.gakiji.aiaccount;

import org.junit.Test;

import java.time.LocalDateTime;

import static org.junit.Assert.*;

public class PluginsTest {
    private static final String DEFINITION = """
            {"schemaVersion":1,"id":"sample","name":"DeepSeek","type":"http_balance",
             "request":{"method":"GET","url":"https://api.deepseek.com/user/balance","auth":"bearer"},
             "response":{"listPath":"balance_infos","currencyField":"currency","balanceField":"total_balance"}}
            """;

    @Test public void readsCnyWithoutTreatingOtherCurrenciesAsYuan() throws Exception {
        var plugin = Plugins.parse(DEFINITION);
        assertEquals(9625, Plugins.readBalance(plugin, """
                {"balance_infos":[{"currency":"USD","total_balance":"9.00"},
                                  {"currency":"CNY","total_balance":"96.25"}]}
                """));
        assertThrows(java.io.IOException.class, () ->
                Plugins.readBalance(plugin, "{\"balance_infos\":[{\"currency\":\"USD\"}]}"));
        assertThrows(IllegalArgumentException.class, () -> Plugins.parse(DEFINITION.replace("https://", "http://")));
    }

    @Test public void multipleSettlementTimesUseTheMostRecentDueSlot() {
        String times = Plugins.normalizeTimes("12:00，00:30 12:00");
        assertEquals("00:30,12:00", times);
        assertEquals("2026-11-15 12:00:00", Plugins.due(times, LocalDateTime.parse("2026-11-16T00:15")));
        assertEquals("2026-11-16 00:30:00", Plugins.due(times, LocalDateTime.parse("2026-11-16T11:59")));
        assertEquals("2026-11-16 12:00:00", Plugins.due(times, LocalDateTime.parse("2026-11-16T12:00")));
    }
}
