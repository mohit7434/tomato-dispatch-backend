package com.tomato.support;

import java.util.Locale;
import java.util.regex.Pattern;

/** What the customer is asking, detected from English keywords. Anything unclear is treated as WHERE. */
public enum Intent {
    /** "Where is my order?", "when will it arrive?" */
    WHERE,
    /** "Why is it late?", "why is it taking so long?" */
    LATE;

    private static final Pattern LATE_WORDS = Pattern.compile(
            "\\b(late|delay|delayed|delays|slow|so long|taking long|taking forever|still waiting|why)\\b");

    public static Intent detect(String question) {
        String q = question == null ? "" : question.toLowerCase(Locale.ROOT);
        return LATE_WORDS.matcher(q).find() ? LATE : WHERE;
    }
}
