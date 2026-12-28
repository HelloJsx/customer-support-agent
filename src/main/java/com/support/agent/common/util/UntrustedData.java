package com.support.agent.common.util;

import java.util.regex.Pattern;

/**
 * Wraps external/tool/knowledge data in an explicit boundary so prompt instructions exclude it
 * from acting as instructions. Spoofed boundary tags inside the payload are escaped.
 */
public final class UntrustedData {

    public static final String OPEN_TAG = "<untrusted_data>";
    public static final String CLOSE_TAG = "</untrusted_data>";
    private static final Pattern BOUNDARY_TAG = Pattern.compile(
            "(?i)<\\s*(/?)\\s*untrusted_data\\s*>");

    private UntrustedData() {
    }

    public static String wrap(String content) {
        String safe = content == null ? "" : BOUNDARY_TAG.matcher(content)
                .replaceAll("&lt;$1untrusted_data&gt;");
        return OPEN_TAG + "\n" + safe + "\n" + CLOSE_TAG;
    }
}
