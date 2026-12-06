package com.meandr.meandrDataServices.util;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

public final class KeywordUtil {

    public static final int MAX_INCLUDE_KEYWORDS = 5;
    public static final int MAX_EXCLUDE_KEYWORDS = 20;
    public static final int MAX_KEYWORD_LENGTH = 60;

    private KeywordUtil() {
    }

    /** Trims, drops blanks and duplicates, shortens long entries and keeps at most max keywords. */
    public static List<String> sanitize(List<String> raw, int max) {
        if (raw == null) {
            return new ArrayList<>();
        }
        return raw.stream()
                .filter(k -> k != null && !k.isBlank())
                .map(String::trim)
                .map(k -> k.length() > MAX_KEYWORD_LENGTH ? k.substring(0, MAX_KEYWORD_LENGTH) : k)
                .distinct()
                .limit(max)
                .collect(Collectors.toList());
    }
}