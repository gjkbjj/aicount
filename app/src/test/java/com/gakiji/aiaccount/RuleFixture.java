package com.gakiji.aiaccount;

import java.nio.charset.StandardCharsets;

final class RuleFixture {
    static byte[] read(String file) throws Exception {
        try (var input = RuleFixture.class.getResourceAsStream("/" + file)) {
            return input.readAllBytes();
        }
    }

    static Rules load() throws Exception {
        return RuleSync.verify(read("rules.json"), new String(read("rules.sig"),StandardCharsets.US_ASCII));
    }
}
