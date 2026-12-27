package io.queryforge.backend.rag.provider.chat.gateway;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/** Shortens a provider error for logs. The key is removed before the text is cut. */
final class ProviderErrorText {

    private static final int MAX_LENGTH = 500;
    private static final String MASK = "***";
    private static final Pattern KEY = Pattern.compile("(?i:bearer)\\s+[^\\s\"]+|AIza[\\w-]+|\\bsk-[\\w*-]+");
    private static final Pattern URL_QUERY = Pattern.compile("(https?://[^\\s\"?]+)\\?[^\\s\"]*");
    private static final Pattern BLANKS = Pattern.compile("[\\s\\p{Cntrl}]+");

    private ProviderErrorText() {
    }

    static String excerpt(String error, String apiKey) {
        if (error == null || error.isBlank()) {
            return null;
        }
        String text = error;
        if (apiKey != null && !apiKey.isBlank()) {
            text = text.replace(apiKey, MASK).replace(URLEncoder.encode(apiKey, StandardCharsets.UTF_8), MASK);
        }
        text = KEY.matcher(text).replaceAll(MASK);
        text = URL_QUERY.matcher(text).replaceAll("$1?" + MASK);
        text = BLANKS.matcher(text).replaceAll(" ").trim();
        return text.length() > MAX_LENGTH ? text.substring(0, MAX_LENGTH) : text;
    }
}
