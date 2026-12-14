package sumdu.edu.ua.travelapi.security;

import org.springframework.stereotype.Component;

import java.util.regex.Pattern;

@Component
public class XssSanitizer {

    private static final Pattern SCRIPT_BLOCK = Pattern.compile(
            "<\\s*(script|style|iframe|object|embed)[^>]*>.*?<\\s*/\\s*\\1\\s*>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL
    );

    private static final Pattern HTML_TAG = Pattern.compile("<[^>]+>", Pattern.DOTALL);

    private static final Pattern DANGEROUS_URI_SCHEME = Pattern.compile(
            "(?i)(javascript|vbscript|data\\s*:\\s*text/html)\\s*:"
    );

    private static final Pattern EVENT_HANDLER = Pattern.compile(
            "(?i)\\bon[a-z]+\\s*="
    );

    /**
     * Removes XSS payloads (script/style/iframe blocks, HTML tags, inline event handlers,
     * and dangerous URI schemes) while preserving normal text and punctuation.
     */
    public String sanitize(String input) {
        if (input == null) {
            return null;
        }
        String cleaned = input.replace("\0", "");
        String previous;
        do {
            previous = cleaned;
            cleaned = SCRIPT_BLOCK.matcher(cleaned).replaceAll("");
            cleaned = HTML_TAG.matcher(cleaned).replaceAll("");
            cleaned = DANGEROUS_URI_SCHEME.matcher(cleaned).replaceAll("");
            cleaned = EVENT_HANDLER.matcher(cleaned).replaceAll("");
        } while (!cleaned.equals(previous));

        return cleaned.trim();
    }
}
