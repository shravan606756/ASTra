package com.shravan.jcode_intelligence.model.benchmark;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Ground-truth expected code-graph edge definition for edge precision/recall evaluation.
 */
public record ExpectedEdgeDefinition(
        String sourceSymbol,
        String edgeKind,
        String targetSymbol
) {
    private static final Pattern TRIPLET_PATTERN =
            Pattern.compile("^\\s*(.+?)\\s*-\\[([A-Za-z0-9_]+)]->\\s*(.+?)\\s*$");

    public static ExpectedEdgeDefinition parseTriplet(String triplet) {
        if (triplet == null || triplet.isBlank()) {
            return null;
        }
        Matcher m = TRIPLET_PATTERN.matcher(triplet);
        if (!m.matches()) {
            return null;
        }
        return new ExpectedEdgeDefinition(m.group(1).trim(), m.group(2).trim(), m.group(3).trim());
    }

    public boolean matchesTriplet(String renderedTriplet) {
        ExpectedEdgeDefinition parsed = parseTriplet(renderedTriplet);
        if (parsed == null) {
            return false;
        }
        if (edgeKind != null && !edgeKind.isBlank() && !edgeKind.equalsIgnoreCase(parsed.edgeKind())) {
            return false;
        }
        return symbolMatches(sourceSymbol, parsed.sourceSymbol())
                && symbolMatches(targetSymbol, parsed.targetSymbol());
    }

    private static boolean symbolMatches(String expected, String actual) {
        if (expected == null || expected.isBlank()) {
            return true;
        }
        if (actual == null || actual.isBlank()) {
            return false;
        }
        String e = normalizeSymbol(expected);
        String a = normalizeSymbol(actual);
        if (e.equals(a)) {
            return true;
        }
        // Suffix match allows simple "Service.work" to match "com.acme.Service.work" and vice versa
        return a.endsWith("." + e) || e.endsWith("." + a);
    }

    private static String normalizeSymbol(String raw) {
        String s = raw.trim().replace('#', '.').replaceAll("\\s+", "");
        int parenIdx = s.indexOf('(');
        if (parenIdx >= 0) {
            s = s.substring(0, parenIdx);
        }
        return s.toLowerCase(Locale.ROOT);
    }
}
