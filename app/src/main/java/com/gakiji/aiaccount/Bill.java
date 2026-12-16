package com.gakiji.aiaccount;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

record Bill(String source, String order, long cents, int direction, String merchant,
            String payment, String lastFour, String tradeTime, boolean successPage, String fixedCategory,
            String transferTo, long feeCents) {
    Bill(String source, String order, long cents, int direction, String merchant,
         String payment, String lastFour, String tradeTime, boolean successPage) {
        this(source, order, cents, direction, merchant, payment, lastFour, tradeTime, successPage, "", "", 0);
    }

    boolean refund() { return Categories.REFUND.equals(fixedCategory); }

    /** 自己的账户之间互转：payment 是转出账户，transferTo 是转入账户。 */
    boolean transfer() { return !transferTo.isEmpty(); }

    static final String WECHAT = "com.tencent.mm";
    static final String ALIPAY = "com.eg.android.AlipayGphone";
    private static final Pattern AMOUNT = Pattern.compile(
            "^(?:CNY\\s*)?[¥￥]?\\s*(\\d{1,9}(?:,\\d{3})*(?:\\.\\d{1,2})?)\\s*元?$");
    private static final Pattern TAIL = Pattern.compile("(?:尾号\\s*|[（(]\\s*|\\*{2,})(\\d{4})(?!\\d)");
    private static final Pattern CARD = Pattern.compile("(?i)(?:银行卡|储蓄卡|借记卡|信用卡|银行|尾号|\\*{2,}|card|bank)");
    static String label(String source) {
        return switch (source) {
            case WECHAT -> "微信";
            case ALIPAY -> "支付宝";
            case CampusSyncProvider.SOURCE -> "一卡通";
            default -> Rules.current.sources.containsKey(source) ? Rules.current.sources.get(source).name()
                    : source.startsWith("plugin:") ? "插件" : "手动";
        };
    }

    /**
     * 微信与支付宝的 H5 账单在英文系统下只提供英文标签与状态，先归一成中文再走同一套解析。
     */
    static String wechatLabel(String line) { return english(line, false); }

    static String alipayLabel(String line) { return english(line, true); }

    private static String english(String line, boolean alipay) {
        String text = line.strip();
        String direct = englishTerm(text, alipay);
        if (direct != null) return direct;
        int colon = text.indexOf(':');
        if (colon > 0) {
            String head = englishTerm(text.substring(0, colon).strip(), alipay);
            if (head != null) {
                String tail = text.substring(colon + 1).strip();
                String tailTerm = englishTerm(tail, alipay);
                return head + "：" + (tailTerm == null ? tail : tailTerm);
            }
        }
        return text;
    }

    private static String englishTerm(String text, boolean alipay) {
        var source = Rules.current.sources.get(alipay ? ALIPAY : WECHAT);
        return source == null ? null : source.english().get(text);
    }

    static Bill parse(String source, List<String> original) {
        boolean english = englishInterface();
        Bill bill = parse(source, original, english);
        // 系统语言是中文而账单页被应用单独设成英文时，页面证据足够才再试一次英文标签。
        if (bill == null && !english && englishPage(original)) bill = parse(source, original, true);
        return bill;
    }

    /** 系统语言不是中文时，微信与支付宝的 H5 账单会渲染成英文。 */
    static boolean englishInterface() {
        return !java.util.Locale.getDefault().getLanguage().startsWith("zh");
    }

    /** 页面上出现两个以上可识别的英文标签，才认为这一页真的被渲染成了英文。 */
    static boolean englishPage(List<String> original) {
        int hits = 0;
        for (String text : original) {
            for (String line : text.split("\\R")) {
                String value = line.strip();
                int colon = value.indexOf(':');
                if (englishTerm(value, true) != null
                        || (colon > 0 && englishTerm(value.substring(0, colon).strip(), true) != null)) {
                    if (++hits >= 2) return true;
                }
            }
        }
        return false;
    }

    static Bill parse(String source, List<String> original, boolean english) {
        Rules.Source config = Rules.current.sources.get(source);
        if (config == null) return null;
        List<String> lines = new ArrayList<>();
        for (String text : original) {
            if (!config.normalize().isEmpty()) {
                text = text.replaceAll("[\\u00a0\\u202f\\u3000]", " ")
                        .replaceAll("[\\u200b\\u200e\\u200f\\ufeff]", "");
                text = config.normalize().get("labels").matcher(text).replaceAll("\n$1：");
                text = text.replace("账单详情：", "账单详情\n");
                text = config.normalize().get("success").matcher(text).replaceAll("\n$0\n");
                text = text.replaceAll("(?m)^([^：:\\r\\n]*[\\p{IsHan}]) +([+＋−-]?[¥￥]? *[0-9,]+[.][0-9]{2}) *$", "$1\n$2");
            }
            for (String line : text.split("\\R")) {
                if (line.isBlank()) continue;
                String value = line.strip();
                if (!config.normalize().isEmpty()) {
                    value = value.replaceFirst("[：:]$", "").strip();
                    var directional = config.normalize().get("directionAmount").matcher(value);
                    if (directional.matches()) {
                        value = (directional.group(1).equals("收入") ? "+" : "-") + directional.group(2);
                    }
                    if (!value.isBlank()) lines.add(english ? alipayLabel(value) : value);
                } else lines.add(english && source.equals(WECHAT) ? wechatLabel(value) : value);
            }
        }
        lines.replaceAll(line -> config.aliases().getOrDefault(line, line));
        if (lines.stream().anyMatch(line -> config.reject().matcher(line).find())) return null;
        boolean blocked = lines.stream().anyMatch(line -> config.transferOnly().matcher(line).find());
        for (Rules.Rule rule : config.rules()) {
            if (blocked && !rule.direction.equals("transfer")) continue;
            if (rule.payment) return paymentPage(source, lines, rule);
            if (rule.all.stream().anyMatch(pattern -> lines.stream().noneMatch(line -> pattern.matcher(line).matches()))) continue;
            if (rule.quick && (!field(lines,"交易单号","订单号","交易号","微信支付单号",
                    "支付时间","交易时间","付款时间","收款时间").isEmpty())) continue;
            if (rule.patterns.containsKey("status") && !rule.matches("status",field(lines,rule.statusField.split("\\|")))) continue;
            if (rule.patterns.containsKey("title") && !rule.matches("title",extract("$title",lines))) continue;
            return matched(source, lines, rule);
        }
        return null;
    }

    private static Bill matched(String source, List<String> lines, Rules.Rule rule) {
        String amount = rule.get("amount",lines);
        if (!amount.startsWith(rule.sign)) return null;
        int direction = rule.direction.equals("income") ? 1 : -1;
        if (direction > 0 && amount.startsWith("-") || rule.direction.equals("expense") && amount.startsWith("+")) return null;
        long cents = amountCents(amount.replaceFirst("^[+＋-]", ""));
        if (cents <= 0) return null;
        String merchant = rule.get("merchant",lines);
        String order = identifier(rule.get("order",lines));
        String time = rule.get("time",lines);
        String payment = rule.get("payment",lines);
        if (payment.isBlank()) payment = rule.get("fallbackPayment",lines);
        String to = rule.direction.equals("transfer") ? rule.get("to",lines) : "";
        if (rule.direction.equals("transfer") && (to.isEmpty() || payment.isEmpty())) return null;
        if (rule.requirePayment && payment.isEmpty()) return null;
        if (rule.requireOrderTime && (order.isEmpty() || time.isEmpty())) return null;
        if (rule.requireIdentity && order.isEmpty() && (merchant.isEmpty() || !SCREEN_TIME.matcher(time).matches())) return null;
        if (merchant.isBlank()) return null;
        long fee = to.isEmpty() ? 0 : amountCents(rule.get("fee",lines));
        return new Bill(source, order, cents, direction, shorten(merchant,80), shorten(payment,80),
                cardTail(payment), shorten(time,40), rule.result, rule.category, shorten(to,80),
                fee > 0 && fee < cents ? fee : 0);
    }

    static String extract(String spec, List<String> lines) {
        return switch (spec) {
            case "$header" -> headerAmount(lines,false);
            case "$unsigned" -> headerAmount(lines,true);
            case "$positive" -> {
                String amount = headerAmount(lines,false);
                yield amount.isEmpty() ? headerAmount(lines,true) : amount;
            }
            case "$title" -> headerMerchant(lines,headerAmount(lines,false));
            case "$packet" -> redPacketAmount(lines);
            case "$receipt" -> receivedTransferAmount(lines);
            case "$lastTime" -> receivedTransferTime(lines);
            case "$recharge" -> rechargeAmount(lines);
            case "$withdrawalAccount" -> {
                String note = field(lines,"转出说明");
                int dash = note.indexOf('-');
                String from = dash > 0 ? note.substring(0,dash).strip() : "";
                yield from.isEmpty() || from.contains("转出") ? "余额" : from;
            }
            case "$repayment" -> {
                String to = field(lines,"还款到");
                yield to.isEmpty() ? "" : to.startsWith("花呗") ? "花呗还款" : to.startsWith("借呗") ? "借呗还款" : "还款";
            }
            default -> throw new IllegalArgumentException(spec);
        };
    }

    private static Bill paymentPage(String source, List<String> lines, Rules.Rule rule) {
        if (lines.contains("查看原订单") || !field(lines,"退款状态","退款单号").isEmpty()) return null;
        String status = rule.get("status",lines);
        String order = identifier(rule.get("order",lines));
        String time = rule.get("time",lines);
        String payment = rule.get("payment",lines);
        if (source.equals(ALIPAY)) payment = payment.replaceFirst("\\s*查看扣款顺序\\s*[>›＞]?\\s*$", "").strip();
        boolean alipayDetail = source.equals(ALIPAY) && lines.contains("账单详情") && !time.isEmpty()
                && (rule.matches("detailStatus",status) || (status.isEmpty() &&
                lines.stream().anyMatch(line -> rule.matches("detailStatus",line))));
        String header = headerAmount(lines, alipayDetail);
        if (alipayDetail && header.isEmpty()) header = alipayAmount(lines);
        if (lines.stream().anyMatch(line -> line.startsWith("微信红包") || line.equals("红包详情"))) return null;
        boolean wechatPurchase = source.equals(WECHAT) && !order.isEmpty() && !time.isEmpty()
                && !payment.isEmpty() && header.startsWith("-")
                && (status.isEmpty() || rule.matches("detailStatus",status));
        if (!wechatPurchase && (lines.contains("已退款") || lines.contains("退款成功"))) return null;
        boolean paymentResult = lines.stream().anyMatch(line -> rule.matches("paymentResult",line));
        boolean incomeResult = lines.stream().anyMatch(line -> rule.matches("incomeResult",line));
        boolean successPage = status.isEmpty() && time.isEmpty() && !lines.contains("账单详情")
                && (paymentResult || incomeResult);
        if (source.equals(WECHAT) && successPage && paymentResult) {
            header = headerAmount(lines, true);
            if (payment.equals("微信支付") || payment.equals("微信")) payment = "";
        }
        if (!(rule.matches("success",status) || successPage || alipayDetail || wechatPurchase)) return null;

        String directionValue = rule.get("direction",lines);
        boolean income = rule.matches("incomeDirection",directionValue)
                || rule.matches("incomeStatus",status) || incomeResult;
        boolean expense = rule.matches("expenseDirection",directionValue) || rule.matches("expenseStatus",status)
                || (successPage && paymentResult);
        String paid = rule.get("paid",lines);
        String received = rule.get("received",lines);
        if (!paid.isEmpty()) expense = true;
        if (!received.isEmpty()) income = true;
        String amount = expense ? paid : received;
        if (income && expense) return null;
        if (amount.isEmpty()) amount = rule.get("amount",lines);
        if (amount.isEmpty()) amount = header;
        // 支付宝把原订单金额与优惠分行显示，没有实付金额时用「订单金额 − 优惠」算出实付。
        if (rule.patterns.containsKey("discount") && paid.isEmpty() && received.isEmpty() && !amount.isEmpty()) {
            amount = alipayNetAmount(lines, amount, rule);
        }
        if (alipayDetail && !amount.startsWith("+")) {
            if (income) return null;
            expense = true;
        }
        int direction = income ? 1 : expense ? -1 : amount.startsWith("+") ? 1 : amount.startsWith("-") ? -1 : 0;
        long cents = amountCents(amount.replaceFirst("^[+-]", ""));
        if (direction == 0 || cents <= 0 || (income && amount.startsWith("-"))
                || (expense && amount.startsWith("+"))) return null;
        String merchant = rule.get("merchant",lines);
        if (merchant.isEmpty()) merchant = headerMerchant(lines, header);
        // 付款结果页把金额放在最上方、收款方紧随其后，两个平台都可能没有商家标签。
        if (merchant.isEmpty()) merchant = trailingMerchant(lines, header);
        if (merchant.isEmpty()) merchant = rule.get("fallbackMerchant",lines);
        return new Bill(source, order, cents, direction, shorten(merchant, 80),
                shorten(payment.replaceAll("\\d{5,}", "••••"), 80), cardTail(payment), shorten(time, 40), successPage);
    }

    /**
     * 微信领红包成功页：标题是「某某的红包」，金额下方只有一个「元」，按钮说明已存入零钱。
     * 这一页不提供交易单号与收款时间，与带单号的红包详情页区分开。
     */
    private static final Pattern RED_PACKET_AMOUNT = Pattern.compile(
            "^(?:CNY\\s*)?[¥￥]?\\s*(\\d{1,9}(?:,\\d{3})*(?:\\.[0-9]{1,2})?)\\s*元$");

    /** 金额与「元」在节点树里通常是相邻的两个文字节点，部分版本会合并成「34.00元」。 */
    private static String redPacketAmount(List<String> lines) {
        for (int i = 0; i + 1 < lines.size(); i++) {
            String value = lines.get(i).strip();
            if (lines.get(i + 1).strip().equals("元") && AMOUNT.matcher(value).matches()) return value;
        }
        for (String line : lines) {
            String value = line.strip();
            if (RED_PACKET_AMOUNT.matcher(value).matches()) return value;
        }
        return "";
    }

    /**
     * 微信收款到账页：说明行是「你已收款，资金已存入零钱¥49.00」，
     * 页面只有零钱余额、转账时间和收款时间，没有交易单号。
     */
    private static final Pattern RECEIPT_AMOUNT = Pattern.compile(
            "^\\s*[¥￥]?\\s*(\\d{1,9}(?:,\\d{3})*(?:\\.[0-9]{1,2})?)");
    private static final Pattern SCREEN_TIME = Pattern.compile(
            "\\d{4}年\\d{1,2}月\\d{1,2}日 \\d{1,2}:\\d{2}:\\d{2}");

    private static String receivedTransferAmount(List<String> lines) {
        for (String line : lines) {
            String value = line.strip();
            int at = value.indexOf("已存入零钱");
            if (at < 0) continue;
            Matcher matcher = RECEIPT_AMOUNT.matcher(value.substring(at + "已存入零钱".length()));
            if (matcher.find()) return matcher.group(1);
        }
        return "";
    }

    /** 收款到账页按「转账时间、收款时间」排列，取最后一个时间作为入账时间。 */
    private static String receivedTransferTime(List<String> lines) {
        String found = "";
        for (String line : lines) {
            String value = line.strip();
            if (SCREEN_TIME.matcher(value).matches()) found = value;
        }
        return found;
    }

    private static final String RECHARGE_TITLE = "零钱充值-来自";

    /** 充值金额紧跟在标题下面，状态之后的时间与单号不再当成金额，页面还带零钱余额时也不会取错。 */
    private static String rechargeAmount(List<String> lines) {
        for (int i = 0; i < lines.size(); i++) {
            if (!lines.get(i).startsWith(RECHARGE_TITLE)) continue;
            for (int j = i + 1; j < lines.size(); j++) {
                String line = lines.get(j).strip();
                if (line.equals("当前状态") || line.equals("充值状态")) break;
                if (amountCents(line) > 0) return line;
            }
            break;
        }
        return headerAmount(lines, true);
    }

    /** 付款方式确实是银行卡时才取尾号，避免把普通商户名里的括号数字当成卡号。 */
    private static String cardTail(String payment) {
        Matcher tail = TAIL.matcher(payment);
        return CARD.matcher(payment).find() && tail.find() ? tail.group(1) : "";
    }

    private static boolean alipayScreenAmount(String line) {
        return line.matches("[+-]?[¥￥]?\\s*(?:[0-9,]+[.][0-9]{1,2}\\s*元?|[0-9,]+\\s*元)");
    }

    private static String alipayAmount(List<String> lines) {
        var amounts = lines.stream().map(line -> line.replace('−', '-').replace('＋', '+'))
                .filter(Bill::alipayScreenAmount)
                .filter(line -> amountCents(line.replaceFirst("^[+-]", "")) > 0).distinct().toList();
        return amounts.size() == 1 ? amounts.get(0) : "";
    }


    /**
     * 支付宝没有实付金额时，用原订单金额减掉各行优惠算出实付。
     * 页面顶部已经给了实付、和订单金额对不上时照页面金额记，不猜。
     */
    private static String alipayNetAmount(List<String> lines, String amount, Rules.Rule rule) {
        long discount = 0;
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i).strip();
            Matcher row = rule.patterns.get("discount").matcher(line);
            if (!row.matches() || rule.patterns.get("discountNote").matcher(line).find()) continue;
            String rest = row.group(1).strip();
            long value = alipayMoney(rest);
            if (value == 0) {
                // 「优惠后金额」这类行不是优惠本身，只有标签单独成行时才看下一行。
                if (!rest.isEmpty() || i + 1 >= lines.size()) continue;
                value = alipayMoney(lines.get(i + 1));
            }
            discount += value;
        }
        if (discount == 0) return amount;
        long shown = alipayMoney(amount);
        long original = 0;
        for (String label : rule.fields.get("gross").split("\\|")) {
            original = alipayMoney(field(lines, label));
            if (original > 0) break;
        }
        if (original > 0 && shown != original && shown != original - discount) return amount;
        long gross = original > 0 ? original : shown;
        if (gross <= discount) return amount;
        String sign = amount.startsWith("+") ? "+" : amount.startsWith("-") ? "-" : "";
        return sign + BigDecimal.valueOf(gross - discount, 2).toPlainString();
    }

    /** 优惠金额可能带正负号、货币符号或「元」，统一取绝对值。 */
    private static long alipayMoney(String value) {
        return amountCents(value.strip().replaceFirst("^[+＋−-]", "").replaceFirst("^[¥￥]\\s*", ""));
    }

    private static String identifier(String text) {
        return text.matches("[A-Za-z0-9_-]{10,64}") ? text : "";
    }

    private static String headerAmount(List<String> lines, boolean unsigned) {
        var amounts = lines.stream().takeWhile(line -> !(unsigned && line.equals("交易成功")) && !line.matches(
                        "^(?:当前状态|交易状态|订单状态|退款状态|支付时间|交易时间|退款时间|收款时间|实付金额|实付|"
                                + "订单金额|原订单金额|商品金额|优惠|已优惠|立减|优惠抵扣|红包抵扣|支付方式|付款方式)(?:[:： ].*)?$"))
                .map(line -> line.replace('−', '-').replace('＋', '+'))
                .filter(line -> (line.matches("^[+¥￥-].*") || (unsigned && alipayScreenAmount(line)))
                        && amountCents(line.replaceFirst("^[+-]", "")) > 0).distinct().toList();
        return amounts.size() == 1 ? amounts.get(0) : "";
    }

    private static final Pattern CHROME = Pattern.compile(
            "账单详情|交易详情|交易服务|收款详情|服务|关闭|返回|完成|更多|设置|喜欢|小程序|全部账单|"
                    + "支付成功|微信支付成功|付款成功|交易成功|收款成功|已收款|已到账");

    private static String headerMerchant(List<String> lines, String amount) {
        for (int i = 1; !amount.isEmpty() && i < lines.size(); i++) {
            if (!lines.get(i).replace('−', '-').replace('＋', '+').equals(amount)) continue;
            String title = lines.get(i - 1);
            if (merchantName(title)) return shorten(title.replaceFirst("\\s*[-－]退款$", ""), 80);
        }
        return "";
    }

    /** 小程序交易详情把商户展示名放在金额下方，标题行只提供「交易详情」等界面文案。 */
    private static String trailingMerchant(List<String> lines, String amount) {
        for (int i = 0; !amount.isEmpty() && i + 1 < lines.size(); i++) {
            if (!lines.get(i).replace('−', '-').replace('＋', '+').equals(amount)) continue;
            String title = lines.get(i + 1);
            if (merchantName(title)) return shorten(title, 80);
        }
        return "";
    }

    private static boolean merchantName(String line) {
        return line.matches(".*[\\p{IsHan}A-Za-z].*") && !isLabel(line)
                && !CHROME.matcher(line).matches()
                && amountCents(line.replaceFirst("^[+-]", "")) <= 0;
    }

    static long amountCents(String value) {
        Matcher matcher = AMOUNT.matcher(value.strip());
        if (!matcher.matches()) return 0;
        try {
            return new BigDecimal(matcher.group(1).replace(",", "")).movePointRight(2).longValueExact();
        } catch (ArithmeticException invalid) {
            return 0;
        }
    }

    private static String field(List<String> lines, String... labels) {
        return field(lines, false, labels);
    }

    static String field(List<String> lines, boolean joinOrderLines, String... labels) {
        for (String label : labels) {
            String found = "";
            for (int i = 0; i < lines.size(); i++) {
                String line = lines.get(i);
                String value = "";
                int next = i + 1;
                if (line.startsWith(label + "：") || line.startsWith(label + ":")
                        || line.startsWith(label + " ")) {
                    value = line.substring(label.length() + 1).strip();
                } else if (line.equals(label) && i + 1 < lines.size() && !isLabel(lines.get(i + 1))) {
                    value = lines.get(next++);
                }
                if (joinOrderLines) {
                    value = value.replaceAll("(?<=\\d)\\s+(?=\\d)", "");
                    if (value.matches("\\d{24,48}") && next < lines.size() && lines.get(next).matches("\\d{1,16}")) {
                        value += lines.get(next);
                    }
                }
                if (!value.isEmpty()) {
                    if (!found.isEmpty() && !value.equals(found)) return "";
                    found = value;
                }
            }
            if (!found.isEmpty()) return found;
        }
        return "";
    }

    private static boolean isLabel(String line) {
        return line.matches("^(?:支付方式|付款方式|到账账户|转账单号|转账时间|转账说明|收款详情|收款时间|交易单号|订单号|交易号|支付时间|交易时间|商家|商户单号|收单机构|退款方式|退款单号|退款时间|退款状态|原订单|商品|商品说明|付款方|收款方|当前状态|交易状态|实付金额|交易金额|收支类型|收/支|商户全称|收款方全称)[:：]?$");
    }

    static String shorten(String text, int limit) {
        return text.length() <= limit ? text : text.substring(0, limit);
    }

    boolean shouldPost() {
        return shouldPost(true);
    }

    boolean shouldPost(boolean requireFundingAccount) {
        // 付款结果页不提供交易单号：支付宝会给出付款方式，微信只给出商家与金额（弹窗随即消失）。
        // 页面证据已经足够时直接入账，之后拿到完整账单再补齐付款方式等信息。
        boolean complete = !fixedCategory.isEmpty() || !order.isEmpty()
                || source.equals(ALIPAY) && !payment.isBlank()
                || successPage && !merchant.isBlank();
        if (!complete) return false;
        // 账户管理开启时，付款方式未知的付款结果页先留待确认，免得账户余额凭空少一笔。
        // 支付宝结果页顶部的金额还可能只是原订单金额，实付（扣掉优惠）与付款方式要等账单详情。
        return !(requireFundingAccount && successPage && direction < 0 && payment.isBlank());
    }

    String fingerprint() {
        if (refund()) return digest(source + "|refund|" + (order.isEmpty()
                ? "|" + cents + "|" + merchant + "|" + payment + "|" + tradeTime : order));
        String detail = order.isEmpty() ? "|" + direction + "|" + cents + "|" + merchant + "|" + payment
                + "|" + tradeTime + (transferTo.isEmpty() ? "" : "|" + transferTo) : "";
        return digest(source + "|" + order + detail);
    }

    /** 提现手续费单独记一笔支出，指纹挂在主单之后，重复采集不会重复记账。 */
    String feeFingerprint() {
        return digest("fee|" + source + "|" + order + "|" + cents + "|" + payment + "|" + tradeTime);
    }

    /**
     * 既没有交易单号也没有支付时间的账单（微信支付成功弹窗、支付宝付款结果页）用采集时段做区分：
     * 同一次弹窗重复扫描仍判为重复，隔了时间再次发生的同样付款不会被永久当成重复。
     */
    String fingerprint(Instant capturedAt, ZoneId zone) {
        if (!order.isEmpty() || !tradeTime.isBlank()) return fingerprint();
        return digest(digest(source + "|" + direction + "|" + cents + "|" + merchant + "|" + payment + "|")
                + "|" + LocalDateTime.ofInstant(capturedAt, zone)
                .truncatedTo(java.time.temporal.ChronoUnit.HOURS));
    }

    private static String digest(String text) {
        try {
            byte[] data = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : data) hex.append(String.format(java.util.Locale.ROOT, "%02x", b & 0xff));
            return hex.toString();
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }
}
