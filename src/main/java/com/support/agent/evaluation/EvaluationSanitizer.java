package com.support.agent.evaluation;

import java.util.regex.Pattern;

/**
 * Masks personal identifiers in failure samples before they are stored as evaluation cases.
 * Business facts needed for regression checks (order numbers, amounts, dates) are preserved.
 */
public final class EvaluationSanitizer {

    private static final Pattern EMAIL = Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}");
    private static final Pattern ID_CARD = Pattern.compile(
            "(?<![0-9A-Za-z])[1-9]\\d{5}(?:19|20)\\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\\d|3[01])\\d{3}[\\dXx](?![0-9A-Za-z])");
    private static final Pattern MOBILE = Pattern.compile(
            "(?<!\\d)(?:\\+?86[\\s-]?)?1[3-9]\\d(?:[\\s-]?\\d{4}){2}(?!\\d)");
    private static final Pattern BANK_CARD = Pattern.compile("(?<!\\d)\\d{16,19}(?!\\d)");
    private static final Pattern CUSTOMER_NO = Pattern.compile("(?i)CUST-\\d+");

    private EvaluationSanitizer() {
    }

    public static String sanitize(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String masked = EMAIL.matcher(text).replaceAll("***@***");
        masked = ID_CARD.matcher(masked).replaceAll("[身份证号]");
        masked = MOBILE.matcher(masked).replaceAll("[手机号]");
        masked = BANK_CARD.matcher(masked).replaceAll("[银行卡号]");
        masked = CUSTOMER_NO.matcher(masked).replaceAll("CUST-***");
        return masked;
    }
}
