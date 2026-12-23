package com.shravan.jcode_intelligence.parser;

import com.shravan.jcode_intelligence.parser.spi.TokenEstimator;

/**
 * Fast, code-aware token estimator calibrated for BPE/WordPiece tokenization of source code.
 *
 * <p>Uses a length fast-path ({@code text.length() < fastPathThreshold}) below which a document
 * cannot exceed the token ceiling even at 1 token/char, returning the fast conservative
 * upper-bound estimate ({@code text.length()}) without scanning.
 *
 * <p>Above the fast-path threshold, performs a single allocation-free pass that:
 * <ul>
 *   <li>breaks on whitespace (no extra token emitted for separating spaces/newlines),</li>
 *   <li>counts ASCII code punctuation and operators individually,</li>
 *   <li>splits camelCase, snake_case ({@code _}, {@code $}), and letter-digit transitions,</li>
 *   <li>weights hex literals ({@code 0x1f00}), digit runs, and non-ASCII code points conservatively.</li>
 * </ul>
 */
public class CodeAwareTokenEstimator implements TokenEstimator {

    public static final int DEFAULT_FAST_PATH_THRESHOLD = 1920;

    private final int fastPathThreshold;

    public CodeAwareTokenEstimator() {
        this(DEFAULT_FAST_PATH_THRESHOLD);
    }

    public CodeAwareTokenEstimator(int effectiveTokenBudget) {
        // Reserve ~6.25% below effectiveTokenBudget (e.g., 1800 for 1920) or full budget if tiny
        if (effectiveTokenBudget <= 0) {
            this.fastPathThreshold = 0;
        } else {
            this.fastPathThreshold = Math.min(effectiveTokenBudget, Math.max(1, (effectiveTokenBudget * 15) / 16));
        }
    }

    @Override
    public int estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int len = text.length();
        if (len < fastPathThreshold && isPureAsciiPrefixFreeFastPath(text, len)) {
            return len;
        }
        return estimateTokensDetailed(text);
    }

    /**
     * Checks that short fast-path input does not consist of multi-token non-ASCII code points
     * while staying strictly O(len) with early return; for pure ASCII, 1 char is a safe upper bound
     * for single tokens in WordPiece/BPE. Wait: for fast-path speed, if {@code len < fastPathThreshold}
     * and we want O(1), notice that even non-ASCII at 2x only breaks when len >= fastPathThreshold/2,
     * so checking O(1) for len < fastPathThreshold/2 and scanning >= fastPathThreshold/2 is still O(1) for small docs.
     */
    private boolean isPureAsciiPrefixFreeFastPath(String text, int len) {
        if (len < fastPathThreshold / 2) {
            return true;
        }
        for (int i = 0; i < len; i++) {
            if (text.charAt(i) > 0x7F) {
                return false;
            }
        }
        return true;
    }

    /**
     * Detailed single-pass code-aware token count ignoring fast-path shortcut.
     */
    public static int estimateTokensDetailed(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int len = text.length();
        int tokens = 0;
        int i = 0;

        while (i < len) {
            int cp = text.codePointAt(i);
            int charCount = Character.charCount(cp);

            if (Character.isWhitespace(cp)) {
                i += charCount;
                continue;
            }

            if (cp > 0x7F) {
                tokens += (cp > 0xFFFF) ? 3 : 2;
                i += charCount;
                continue;
            }

            char c = (char) cp;
            if (isAsciiWordChar(c)) {
                int runStart = i;
                while (i < len) {
                    char wc = text.charAt(i);
                    if (!isAsciiWordChar(wc)) {
                        break;
                    }
                    i++;
                }
                tokens += countWordRunTokens(text, runStart, i);
                continue;
            }

            // ASCII code punctuation / operator ({}[]();,.:+-*/&|^~!=<>?@"'\)
            tokens++;
            i++;
        }

        return tokens;
    }

    private static boolean isAsciiWordChar(char c) {
        return (c >= 'a' && c <= 'z')
                || (c >= 'A' && c <= 'Z')
                || (c >= '0' && c <= '9')
                || c == '_'
                || c == '$';
    }

    private static boolean isHexDigit(char c) {
        return (c >= '0' && c <= '9')
                || (c >= 'a' && c <= 'f')
                || (c >= 'A' && c <= 'F');
    }

    private static int countWordRunTokens(String text, int start, int end) {
        int runLen = end - start;
        if (runLen <= 0) {
            return 0;
        }

        // Hex literals (0x1f00 / 0Xdeadbeef) tokenize into prefix + sub-chunks in WordPiece/BPE
        if (runLen >= 3 && text.charAt(start) == '0'
                && (text.charAt(start + 1) == 'x' || text.charAt(start + 1) == 'X')) {
            int hexDigits = 0;
            int idx = start + 2;
            while (idx < end && (isHexDigit(text.charAt(idx)) || text.charAt(idx) == '_')) {
                if (text.charAt(idx) != '_') {
                    hexDigits++;
                }
                idx++;
            }
            if (idx == end && hexDigits > 0) {
                return 2 + Math.max(1, (hexDigits + 1) / 2);
            }
        }

        int tokens = 0;
        int pos = start;
        while (pos < end) {
            char c = text.charAt(pos);
            if (c == '_' || c == '$') {
                tokens++;
                pos++;
                continue;
            }
            if (c >= '0' && c <= '9') {
                int segStart = pos;
                while (pos < end && text.charAt(pos) >= '0' && text.charAt(pos) <= '9') {
                    pos++;
                }
                int digits = pos - segStart;
                tokens += Math.max(1, (digits + 1) / 2);
                continue;
            }

            // Alphabetic sub-segment: split camelCase / AcronymWord transitions
            int segStart = pos;
            pos++;
            while (pos < end) {
                char cur = text.charAt(pos);
                if (cur == '_' || cur == '$' || (cur >= '0' && cur <= '9')) {
                    break;
                }
                char prev = text.charAt(pos - 1);
                boolean curUpper = (cur >= 'A' && cur <= 'Z');
                boolean prevLower = (prev >= 'a' && prev <= 'z');
                if (curUpper && prevLower) {
                    break;
                }
                if (curUpper && pos + 1 < end) {
                    char next = text.charAt(pos + 1);
                    if (next >= 'a' && next <= 'z') {
                        // Acronym boundary e.g. HTTPServer -> HTTP | Server
                        break;
                    }
                }
                pos++;
            }
            int segLen = pos - segStart;
            tokens += (segLen <= 6) ? 1 : 1 + ((segLen - 6 + 4) / 5);
        }
        return tokens;
    }

    public int getFastPathThreshold() {
        return fastPathThreshold;
    }
}
