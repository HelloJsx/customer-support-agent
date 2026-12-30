package com.support.agent.agent;

import com.support.agent.model.enums.PendingClarification;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic pre-draft business judgement for messages routed to the refund agent. Routing only
 * decides who handles the turn; this analyzer decides whether a refund draft may be created and
 * what amount is allowed, and separates exchanges, repairs, compensation, negated refunds and
 * policy questions from real refund requests.
 */
public final class RefundRequestAnalyzer {

    public enum Kind {
        REFUND,
        EXCHANGE,
        REPAIR,
        COMPENSATION,
        NEGATED_REFUND,
        POLICY_QUESTION
    }

    public enum AmountState {
        FULL,
        EXPLICIT,
        MISSING,
        INVALID_MULTIPLE,
        INVALID_PRECISION,
        INVALID_FORMAT
    }

    public record RefundDirective(Kind kind, AmountState amountState, BigDecimal amount) {

        public boolean isRefund() {
            return kind == Kind.REFUND;
        }

        public boolean needsAmountClarification() {
            return amountState == AmountState.MISSING
                    || amountState == AmountState.INVALID_MULTIPLE
                    || amountState == AmountState.INVALID_PRECISION
                    || amountState == AmountState.INVALID_FORMAT;
        }
    }

    private static final Pattern ORDER_NO = Pattern.compile(
            "\\bORD-[A-Za-z0-9]{4,}\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern MONEY_WITH_UNIT = Pattern.compile(
            "(?<sign>-)?\\s*(?<number>\\d+(?:\\.\\d+)?)\\s*(?:元|块|圆|rmb|人民币)");
    private static final Pattern MONEY_WITH_SYMBOL = Pattern.compile(
            "¥\\s*(?<sign>-)?\\s*(?<number>\\d+(?:\\.\\d+)?)");
    private static final Pattern NON_MONEY_UNIT = Pattern.compile(
            "\\d+(?:\\.\\d+)?\\s*(?:小时|分钟|个月|个?月|天|日|号|年|周|次|件|个|台|套|折|%|点|期|位|人|张|盒|瓶|支|条)");
    private static final Pattern RESIDUAL_NUMBER = Pattern.compile(
            "(?<sign>-)?\\s*(?<number>\\d+(?:\\.\\d+)?)");
    private static final Pattern NEGATED_REFUND = Pattern.compile(
            "(?:不要|不用|不需要|不想|无需|不必|别|不)\\s*(?:再|申请|办理)?\\s*(?:退款|退货|退钱|退了|退掉|退)"
                    + "|(?:取消|撤销)\\s*(?:退款|退货|退钱|退了吧)");

    private static final List<String> REFUND_TERMS = List.of(
            "退款", "退货", "退钱", "退还", "退了吧", "退掉", "售后", "不想要");
    private static final List<String> REPAIR_WORDS = List.of("维修", "修理", "返修");
    private static final List<String> EXCHANGE_WORDS = List.of("换货", "换新", "更换", "换个", "换一个", "换一台", "调换");
    private static final List<String> COMPENSATION_WORDS = List.of("补偿", "赔偿", "赔付");
    private static final List<String> PERSONAL_ACTION_WORDS = List.of(
            "我要", "我想", "帮我", "给我", "要求", "退了吧", "退掉", "不想要");
    private static final List<String> ACTION_WORDS = List.of(
            "申请", "办理", "发起", "提交", "退一下");
    private static final List<String> POLICY_CUES = List.of(
            "政策", "规则", "流程", "怎么", "如何", "多久", "什么时候", "多长时间", "是否", "能不能", "可以吗");

    private RefundRequestAnalyzer() {
    }

    public static RefundDirective analyze(String message, PendingClarification pendingClarification,
                                          BigDecimal pendingRefundAmount) {
        String raw = message == null ? "" : message.trim();
        String lower = raw.toLowerCase(Locale.ROOT)
                .replace('－', '-')
                .replace("￥", "¥");
        String withoutOrders = ORDER_NO.matcher(lower).replaceAll(" ");
        Kind kind = classifyKind(lower);
        if (kind != Kind.REFUND) {
            return new RefundDirective(kind, AmountState.FULL, null);
        }

        AmountParse parse = parseAmount(withoutOrders, pendingClarification);
        AmountState state = parse.state();
        BigDecimal amount = parse.amount();
        if (state == AmountState.FULL
                && pendingClarification == PendingClarification.AWAITING_REFUND_ORDER_NO
                && pendingRefundAmount != null) {
            return new RefundDirective(Kind.REFUND, AmountState.EXPLICIT, pendingRefundAmount);
        }
        return new RefundDirective(Kind.REFUND, state, amount);
    }

    private static Kind classifyKind(String lower) {
        String positiveText = NEGATED_REFUND.matcher(lower).replaceAll(" ");
        boolean negated = !positiveText.equals(lower);
        boolean hasRefundTerm = containsAny(positiveText, REFUND_TERMS);
        boolean repair = containsAny(lower, REPAIR_WORDS);
        boolean exchange = containsAny(lower, EXCHANGE_WORDS);
        boolean compensation = containsAny(lower, COMPENSATION_WORDS);
        boolean personalAction = containsAny(lower, PERSONAL_ACTION_WORDS);
        boolean action = personalAction || containsAny(lower, ACTION_WORDS);
        boolean policyCue = containsAny(lower, POLICY_CUES);
        boolean positiveRefund = hasRefundTerm && (!policyCue || personalAction) && action;

        if (policyCue && !personalAction
                && (hasRefundTerm || repair || exchange || compensation)) {
            return Kind.POLICY_QUESTION;
        }
        if (positiveRefund) {
            return Kind.REFUND;
        }
        if (repair) {
            return Kind.REPAIR;
        }
        if (exchange) {
            return Kind.EXCHANGE;
        }
        if (compensation) {
            return Kind.COMPENSATION;
        }
        if (negated) {
            return Kind.NEGATED_REFUND;
        }
        return Kind.REFUND;
    }

    private static AmountParse parseAmount(String withoutOrders, PendingClarification pending) {
        List<RoughAmount> moneyTokens = moneyTokens(withoutOrders);
        if (!moneyTokens.isEmpty()) {
            return fromTokens(moneyTokens);
        }
        if (pending == PendingClarification.AWAITING_REFUND_AMOUNT) {
            List<RoughAmount> residual = residualNumbers(withoutOrders);
            if (!residual.isEmpty()) {
                return fromTokens(residual);
            }
            if (containsAny(withoutOrders, "全额", "全部", "整单")) {
                return new AmountParse(AmountState.FULL, null);
            }
            // A fresh, explicit (non-partial) refund request replaces the pending partial amount;
            // e.g. the user switched orders and now asks for a normal full refund.
            if (!containsAny(withoutOrders, "部分")
                    && containsAny(withoutOrders, PERSONAL_ACTION_WORDS)
                    && containsAny(withoutOrders, REFUND_TERMS)) {
                return new AmountParse(AmountState.FULL, null);
            }
            return new AmountParse(AmountState.MISSING, null);
        }
        if (!residualNumbers(withoutOrders).isEmpty()) {
            return new AmountParse(AmountState.INVALID_FORMAT, null);
        }
        if (containsAny(withoutOrders, "部分")) {
            return new AmountParse(AmountState.MISSING, null);
        }
        return new AmountParse(AmountState.FULL, null);
    }

    private static AmountParse fromTokens(List<RoughAmount> tokens) {
        if (tokens.size() > 1) {
            return new AmountParse(AmountState.INVALID_MULTIPLE, null);
        }
        RoughAmount token = tokens.get(0);
        if (token.scale() > 2) {
            return new AmountParse(AmountState.INVALID_PRECISION, null);
        }
        return new AmountParse(AmountState.EXPLICIT, token.value());
    }

    private static List<RoughAmount> moneyTokens(String text) {
        Map<String, RoughAmount> unique = new LinkedHashMap<>();
        Matcher unit = MONEY_WITH_UNIT.matcher(text);
        while (unit.find()) {
            collectToken(unique, unit.group("sign"), unit.group("number"));
        }
        Matcher symbol = MONEY_WITH_SYMBOL.matcher(text);
        while (symbol.find()) {
            collectToken(unique, symbol.group("sign"), symbol.group("number"));
        }
        return new ArrayList<>(unique.values());
    }

    private static List<RoughAmount> residualNumbers(String text) {
        String stripped = NON_MONEY_UNIT.matcher(text).replaceAll(" ");
        Map<String, RoughAmount> unique = new LinkedHashMap<>();
        Matcher matcher = RESIDUAL_NUMBER.matcher(stripped);
        while (matcher.find()) {
            collectToken(unique, matcher.group("sign"), matcher.group("number"));
        }
        return new ArrayList<>(unique.values());
    }

    private static void collectToken(Map<String, RoughAmount> unique, String sign, String number) {
        BigDecimal value = new BigDecimal(number);
        if ("-".equals(sign)) {
            value = value.negate();
        }
        int scale = number.indexOf('.') >= 0 ? number.length() - number.indexOf('.') - 1 : 0;
        String key = value.stripTrailingZeros().toPlainString();
        RoughAmount existing = unique.get(key);
        if (existing == null) {
            unique.put(key, new RoughAmount(value, scale));
        } else if (scale > existing.scale()) {
            unique.put(key, new RoughAmount(value, scale));
        }
    }

    private static boolean containsAny(String text, List<String> words) {
        for (String word : words) {
            if (text.contains(word)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsAny(String text, String... words) {
        for (String word : words) {
            if (text.contains(word)) {
                return true;
            }
        }
        return false;
    }

    private record RoughAmount(BigDecimal value, int scale) {
    }

    private record AmountParse(AmountState state, BigDecimal amount) {
    }
}
