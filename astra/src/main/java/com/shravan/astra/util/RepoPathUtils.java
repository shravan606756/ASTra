package com.shravan.astra.util;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Normalizes repository paths for display and source validation without filesystem access. */
public final class RepoPathUtils {
    private RepoPathUtils() {}

    private static final Pattern TEMP_REPO_PATTERN = Pattern
            .compile("(?i)(?:astra-repo-[^/\\\\]+|Temp[/\\\\]astra-[^/\\\\]+)[/\\\\](.*)");
    private static final Pattern GENERIC_TEMP_PATTERN = Pattern
            .compile("(?i)(?:AppData[/\\\\]Local[/\\\\]Temp|/tmp)[/\\\\][^/\\\\]+[/\\\\](.*)");

    /** Strips temporary checkout prefixes and leading separators, returning "-" for missing paths. */
    public static String cleanRepoPath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return "-";
        }

        String path = rawPath.replace('\\', '/').trim();

        // 1. Strip temporary repository extraction directories like
        // .../astra-repo-12345/...
        Matcher matcher = TEMP_REPO_PATTERN.matcher(path);
        if (matcher.find()) {
            path = matcher.group(1);
        } else {
            Matcher genMatcher = GENERIC_TEMP_PATTERN.matcher(path);
            if (genMatcher.find()) {
                path = genMatcher.group(1);
            }
        }

        // 2. Remove leading slashes if present
        while (path.startsWith("/")) {
            path = path.substring(1);
        }

        return path.isBlank() ? "-" : path;
    }
}
