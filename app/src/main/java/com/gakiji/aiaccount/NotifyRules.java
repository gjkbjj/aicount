package com.gakiji.aiaccount;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 一条通知监听规则：某个应用的通知命中关键词后，按金额生成账单。 */
record NotifyRule(long id, String pkg, String name, boolean enabled, int direction, String category,
                  String merchant, String keywords, String amount, String payment, long account,
                  String accountName) {

    List<String> keywordList() {
        var list = new ArrayList<String>();
        for (String keyword : keywords.split("[\\n、,，]+")) {
            String value = keyword.strip();
            if (!value.isEmpty()) list.add(value);
        }
        return list;
    }

    /** 关键词全部出现在通知文字里才算命中；没有关键词时一律命中。 */
    boolean accepts(String text) {
        for (String keyword : keywordList()) {
            if (!text.contains(keyword)) return false;
        }
        return true;
    }

    String json() {
        try {
            var json = new JSONObject().put("version", 1).put("package", pkg);
            if (!name.isEmpty()) json.put("name", name);
            json.put("enabled", enabled);
            json.put("direction", direction < 0 ? "expense" : "income");
            json.put("category", Categories.label(category, direction));
            if (!merchant.isEmpty()) json.put("merchant", merchant);
            if (!keywordList().isEmpty()) json.put("keywords", new JSONArray(keywordList()));
            if (!amount.isEmpty()) json.put("amount", amount);
            if (!payment.isEmpty()) json.put("payment", payment);
            if (!accountName.isEmpty()) json.put("account", accountName);
            return json.toString(2);
        } catch (JSONException impossible) {
            throw new AssertionError(impossible);
        }
    }
}

/**
 * 规则以 JSON 编辑与导入，字段与含义见 {@link #template(String, String)}。
 * 一个对象代表一个应用的规则，数组可以一次导入多条。
 */
final class NotifyRules {
    private static final Pattern[] AMOUNTS = {
            Pattern.compile("(?:¥|￥|RMB|人民币)\\s*([0-9]{1,9}(?:[.][0-9]{1,2})?)"),
            Pattern.compile("([0-9]{1,9}(?:[.][0-9]{1,2})?)\\s*元")
    };

    private NotifyRules() { }

    static List<NotifyRule> parse(String text) {
        String body = text == null ? "" : text.strip();
        if (body.isEmpty()) throw new IllegalArgumentException("请粘贴规则 JSON");
        try {
            if (body.startsWith("[")) {
                JSONArray array = new JSONArray(body);
                var rules = new ArrayList<NotifyRule>();
                for (int i = 0; i < array.length(); i++) rules.add(read(array.getJSONObject(i)));
                if (rules.isEmpty()) throw new IllegalArgumentException("JSON 里没有规则");
                return rules;
            }
            return List.of(read(new JSONObject(body)));
        } catch (JSONException invalid) {
            throw new IllegalArgumentException("JSON 格式不正确：" + invalid.getMessage());
        }
    }

    private static NotifyRule read(JSONObject json) throws JSONException {
        String pkg = json.optString("package", "").strip();
        if (!pkg.matches("[A-Za-z0-9_]+(?:[.][A-Za-z0-9_]+)+")) {
            throw new IllegalArgumentException("缺少有效的 package（包名）");
        }
        int direction = json.optString("direction", "expense").strip().equalsIgnoreCase("income") ? 1 : -1;
        String amount = json.optString("amount", "").strip();
        if (!amount.isEmpty()) {
            try {
                Pattern.compile(amount);
            } catch (java.util.regex.PatternSyntaxException broken) {
                throw new IllegalArgumentException("amount 正则不正确");
            }
        }
        return new NotifyRule(0, pkg, json.optString("name", "").strip(), json.optBoolean("enabled", true),
                direction, category(json.optString("category", ""), direction),
                json.optString("merchant", "").strip(), keywords(json.opt("keywords")), amount,
                json.optString("payment", "").strip(), 0, json.optString("account", "").strip());
    }

    private static String keywords(Object value) {
        if (value instanceof JSONArray array) {
            var list = new ArrayList<String>();
            for (int i = 0; i < array.length(); i++) {
                String item = array.optString(i, "").strip();
                if (!item.isEmpty()) list.add(item);
            }
            return String.join("\n", list);
        }
        return value == null || value == JSONObject.NULL ? "" : value.toString().strip();
    }

    /** 分类接受中文名或内部 id，无法识别时退回该方向的「其他」。 */
    static String category(String value, int direction) {
        String text = value == null ? "" : value.strip();
        var labels = Categories.forDirection(direction);
        if (labels.containsKey(text)) return text;
        for (var entry : labels.entrySet()) {
            if (entry.getValue().equals(text)) return entry.getKey();
        }
        return Categories.fallback(direction);
    }

    /** 通知里的金额；规则给了正则就只认规则，避免把手机号、日期当成金额。 */
    static long cents(NotifyRule rule, String text) {
        if (!rule.amount().isEmpty()) {
            Matcher matcher = Pattern.compile(rule.amount()).matcher(text);
            if (!matcher.find()) return 0;
            String value = matcher.groupCount() >= 1 && matcher.group(1) != null
                    ? matcher.group(1) : matcher.group();
            return Math.max(0, Bill.amountCents(value.replace(",", "")));
        }
        for (Pattern pattern : AMOUNTS) {
            Matcher matcher = pattern.matcher(text);
            if (matcher.find()) {
                long cents = Bill.amountCents(matcher.group(1));
                if (cents > 0) return cents;
            }
        }
        return 0;
    }

    static String template(String pkg, String name) {
        try {
            var json = new JSONObject().put("version", 1).put("package", pkg);
            if (!name.isEmpty()) json.put("name", name);
            json.put("enabled", true)
                    .put("direction", "expense")
                    .put("category", "其他支出")
                    .put("merchant", name)
                    .put("keywords", new JSONArray(List.of("自动扣款")))
                    .put("amount", "")
                    .put("payment", "")
                    .put("account", "");
            return json.toString(2);
        } catch (JSONException impossible) {
            throw new AssertionError(impossible);
        }
    }

    /** 内置规则默认不启用，用户需要时自己打开。 */
    static List<NotifyRule> builtin() {
        return List.of(new NotifyRule(0, "com.sdu.didi.psnger", "滴滴出行", false, -1, "transport",
                "滴滴出行", "自动扣款", "", "", 0, ""));
    }
}
