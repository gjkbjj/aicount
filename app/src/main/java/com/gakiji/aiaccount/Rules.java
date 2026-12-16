package com.gakiji.aiaccount;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;
import org.json.JSONObject;
import org.json.JSONException;

/** One immutable snapshot per scan. Production data must pass RuleSync.verify before decoding. */
final class Rules {
    static final int ENGINE = 1;
    static final int LIMIT = 256 * 1024;
    record Release(String version, java.time.Instant published, String changes) {
        Release(JSONObject o) throws JSONException {
            this(o.getString("version"), java.time.OffsetDateTime.parse(o.getString("publishedAt")).toInstant(),
                    o.getString("changes"));
        }
    }
    final String version;
    final List<Release> releases;
    final Map<String, Source> sources;
    record Source(String pkg, String name, Map<String,String> aliases, Map<String,String> english,
                  Map<String,Pattern> normalize, Pattern reject, Pattern transferOnly, List<Rule> rules) {
        boolean defaultEnabled() { return pkg.equals(Bill.WECHAT) || pkg.equals(Bill.ALIPAY); }
        String key() { return defaultEnabled() ? pkg : "rules.source." + pkg; }
    }
    static final Rules EMPTY = new Rules();
    static volatile Rules current = EMPTY;

    private Rules() {
        version = "";
        sources = Map.of();
        releases = List.of();
    }

    static Rules decode(byte[] bytes) throws JSONException {
        if (bytes.length > LIMIT) throw new IllegalArgumentException("size");
        return new Rules(new JSONObject(new String(bytes, StandardCharsets.UTF_8)));
    }

    private Rules(JSONObject data) throws JSONException {
        version = data.getString("version");
        List<Release> log = new ArrayList<>();
        log.add(new Release(data));
        var history = data.getJSONArray("history");
        for (int i=0; i<history.length(); i++) log.add(new Release(history.getJSONObject(i)));
        releases = List.copyOf(log);
        if (!version.matches("[0-9]{4}\\.[0-9]{2}\\.[0-9]{2}\\.[1-9][0-9]{0,5}")
                || data.getInt("engine") != ENGINE) throw new IllegalArgumentException("version");
        var list = data.getJSONArray("sources");
        Map<String,Source> result = new LinkedHashMap<>();
        for (int i=0; i<list.length(); i++) {
            var item = list.getJSONObject(i);
            String pkg = item.getString("package"), name = item.getString("name");
            if (!pkg.matches("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+") ||
                    result.containsKey(pkg) || name.isBlank() || name.length()>32) throw new IllegalArgumentException("source");
            var entries = item.getJSONArray("rules");
            List<Rule> rules = new ArrayList<>();
            Set<String> ids = new HashSet<>();
            for (int j=0; j<entries.length(); j++) {
                var rule = new Rule(entries.getJSONObject(j));
                if (!ids.add(rule.id) || rule.id.isBlank() || rules.size()>=100 ||
                        (rule.payment && j+1 != entries.length())) throw new IllegalArgumentException("rule");
                rules.add(rule);
            }
            if (rules.isEmpty()) throw new IllegalArgumentException("empty");
            Map<String,Pattern> normalize = new HashMap<>();
            if (item.has("normalize")) {
                var config = item.getJSONObject("normalize");
                for (String k : List.of("labels","directionAmount","success"))
                    normalize.put(k,Pattern.compile(config.getString(k)));
                if (normalize.get("labels").matcher("").groupCount()!=1 ||
                        normalize.get("directionAmount").matcher("").groupCount()!=2)
                    throw new IllegalArgumentException("normalize");
            }
            result.put(pkg,new Source(pkg,name,strings(item.optJSONObject("aliases")),
                    strings(item.optJSONObject("english")),Map.copyOf(normalize),
                    Pattern.compile(item.optString("reject","(?!)")),Pattern.compile(item.optString("transferOnly","(?!)")),
                    List.copyOf(rules)));
        }
        if (result.isEmpty()) throw new IllegalArgumentException("sources");
        sources = Collections.unmodifiableMap(result);
    }

    static int compare(String a, String b) {
        if (a.isEmpty() || b.isEmpty()) return a.compareTo(b);
        int date = a.substring(0,10).compareTo(b.substring(0,10));
        return date != 0 ? date : Integer.compare(Integer.parseInt(a.substring(11)),Integer.parseInt(b.substring(11)));
    }

    private static Map<String,String> strings(JSONObject obj) throws JSONException {
        Map<String,String> values = new HashMap<>();
        if (obj != null) for (var keys=obj.keys(); keys.hasNext();) {
            String k = keys.next();
            values.put(k,obj.getString(k));
        }
        return Map.copyOf(values);
    }

    static final class Rule {
        final String id, direction, category, sign, statusField;
        final boolean payment, result, quick, requirePayment, requireIdentity, requireOrderTime;
        final List<Pattern> all = new ArrayList<>();
        final Map<String,Pattern> patterns = new HashMap<>();
        final Map<String,String> fields = new HashMap<>();

        Rule(JSONObject obj) throws JSONException {
            id = obj.getString("id");
            if (obj.has("template") && !obj.getString("template").equals("payment"))
                throw new IllegalArgumentException("template");
            payment = obj.has("template");
            direction = obj.optString("direction");
            category = obj.optString("category");
            sign = obj.optString("sign");
            statusField = obj.optString("statusField","当前状态|交易状态|订单状态");
            result = obj.optBoolean("result");
            quick = obj.optBoolean("quick");
            requirePayment = obj.optBoolean("requirePayment");
            requireIdentity = obj.optBoolean("requireIdentity");
            requireOrderTime = obj.optBoolean("requireOrderTime");
            fields.putAll(strings(obj.getJSONObject("extract")));
            for (String k : List.of("to","fee","fallbackPayment")) if (obj.has(k)) fields.put(k,obj.getString(k));
            if (!fields.keySet().containsAll(List.of("amount","merchant","payment","time","order")))
                throw new IllegalArgumentException("extract");
            for (var e: fields.entrySet()) {
                String v=e.getValue();
                if (v.startsWith("~")) {
                    Pattern regex = Pattern.compile(v.substring(1));
                    if (regex.matcher("").groupCount()!=1) throw new IllegalArgumentException("capture");
                    patterns.put("extract."+e.getKey(),regex);
                }
                if (v.startsWith("$") && !Set.of("$header","$unsigned","$positive","$title","$packet",
                        "$receipt","$lastTime","$recharge","$withdrawalAccount","$repayment").contains(v))
                    throw new IllegalArgumentException("extractor");
            }
            if (payment) {
                if (!fields.keySet().containsAll(List.of("paid","received","status","direction","fallbackMerchant")))
                    throw new IllegalArgumentException("payment");
                if (obj.has("discount")) {
                    patterns.put("discount",Pattern.compile(obj.getString("discount")));
                    patterns.put("discountNote",Pattern.compile(obj.getString("discountNote")));
                    if (!fields.containsKey("gross") || patterns.get("discount").matcher("").groupCount()!=1)
                        throw new IllegalArgumentException("discount");
                }
                for (String k: List.of("success","detailStatus","paymentResult","incomeResult",
                        "incomeDirection","expenseDirection","incomeStatus","expenseStatus"))
                    patterns.put(k, Pattern.compile(obj.getString(k)));
            } else {
                if (!Set.of("income","expense","transfer").contains(direction) ||
                        !Set.of("+","-","").contains(sign) || (direction.equals("transfer") && !fields.containsKey("to"))
                        || (!category.isEmpty() && !Categories.forDirection(direction.equals("income")?1:-1).containsKey(category)))
                    throw new IllegalArgumentException("direction");
                var matches = obj.getJSONArray("all");
                if (matches.length()==0 || matches.length()>16) throw new IllegalArgumentException("conditions");
                for (int i=0; i<matches.length(); i++) all.add(Pattern.compile(matches.getString(i)));
                for (String k: List.of("title","status")) if (obj.has(k)) patterns.put(k,Pattern.compile(obj.getString(k)));
            }
        }

        boolean matches(String key,String value) {
            Pattern p = patterns.get(key);
            return p == null || p.matcher(value).matches();
        }

        String get(String key,List<String> lines) {
            String spec=fields.getOrDefault(key,"");
            if (spec.isEmpty()) return "";
            if (spec.startsWith("=")) return spec.substring(1);
            if (spec.startsWith("~")) {
                for (String line:lines) {
                    var m=patterns.get("extract."+key).matcher(line);
                    if (m.matches() && m.group(1)!=null) return m.group(1).strip();
                }
                return "";
            }
            if (spec.startsWith("$")) return Bill.extract(spec,lines);
            return Bill.field(lines,key.equals("order"),spec.split("\\|"));
        }
    }
}
