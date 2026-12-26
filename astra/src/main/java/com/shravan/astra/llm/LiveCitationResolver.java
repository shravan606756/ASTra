package com.shravan.astra.llm;

import com.shravan.astra.dto.response.ChunkResponse;
import com.shravan.astra.dto.response.GroupedSourceResponse;
import com.shravan.astra.service.evaluation.citation.Citation;
import com.shravan.astra.service.evaluation.citation.CitationParser;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lightweight, in-memory verifier and rewriter for inline citations in live chat responses.
 * Reuses {@link CitationParser} for file citations and additionally handles synthetic package
 * citations ({@code [cite: package:<packageName>]}), matching exclusively against supplied
 * context chunks with zero disk or JGit overhead.
 *
 * <p>Fenced code blocks ({@code ```} / {@code ~~~}), inline backtick code spans, and
 * unterminated {@code [cite:} fragments are preserved verbatim.</p>
 */
@Component
public class LiveCitationResolver {

    private static final String CITE_PREFIX = "[cite:";
    private static final Pattern PACKAGE_CITE_PATTERN = Pattern.compile("(?i)^package:([^\\s#\\]]+)$");

    private final CitationParser citationParser;

    public LiveCitationResolver() {
        this(new CitationParser());
    }

    @Autowired
    public LiveCitationResolver(CitationParser citationParser) {
        this.citationParser = citationParser != null ? citationParser : new CitationParser();
    }

    /**
     * Result of resolving inline citations in a live chat answer.
     *
     * @param answer         rewritten answer with verified citations replaced by {@code [1]}, {@code [2]}, ...
     *                       and unverified/malformed tags stripped
     * @param groupedSources supplied sources ordered with cited entries first (1..N), followed by uncited entries
     * @param citedCount     number of distinct grouped sources with verified citations
     */
    public record ResolvedAnswer(String answer, List<GroupedSourceResponse> groupedSources, int citedCount) {}

    public ResolvedAnswer resolve(String rawAnswer, List<GroupedSourceResponse> groupedSources) {
        List<GroupedSourceResponse> groups = groupedSources != null ? groupedSources : List.of();
        if (rawAnswer == null || rawAnswer.isEmpty() || !rawAnswer.contains(CITE_PREFIX)) {
            return new ResolvedAnswer(rawAnswer, groups, 0);
        }

        Map<GroupedSourceResponse, Integer> assignedIndices = new IdentityHashMap<>();
        int nextIndex = 1;

        StringBuilder out = new StringBuilder(rawAnswer.length());
        int len = rawAnswer.length();
        int i = 0;
        boolean atLineStart = true;
        int protectedEnd = 0;

        while (i < len) {
            if (atLineStart) {
                int fenceEnd = findFencedCodeBlockEnd(rawAnswer, i);
                if (fenceEnd > i) {
                    out.append(rawAnswer, i, fenceEnd);
                    protectedEnd = out.length();
                    i = fenceEnd;
                    atLineStart = (rawAnswer.charAt(i - 1) == '\n' || rawAnswer.charAt(i - 1) == '\r');
                    continue;
                }
            }

            char c = rawAnswer.charAt(i);
            if (c == '`') {
                int tickLen = countRun(rawAnswer, i, '`');
                int closeStart = findMatchingBacktickRun(rawAnswer, i + tickLen, tickLen);
                if (closeStart >= 0) {
                    int spanEnd = closeStart + tickLen;
                    out.append(rawAnswer, i, spanEnd);
                    protectedEnd = out.length();
                    i = spanEnd;
                    atLineStart = false;
                } else {
                    out.append(rawAnswer, i, i + tickLen);
                    i += tickLen;
                    atLineStart = false;
                }
                continue;
            }

            if (rawAnswer.startsWith(CITE_PREFIX, i)) {
                int scan = scanCitationEnd(rawAnswer, i + CITE_PREFIX.length());
                if (scan < 0) {
                    // Unterminated before newline, another [cite:, or EOF — preserve verbatim and continue scanning
                    int verbatimEnd = -scan - 1;
                    out.append(rawAnswer, i, verbatimEnd);
                    i = verbatimEnd;
                    atLineStart = (i > 0 && (rawAnswer.charAt(i - 1) == '\n' || rawAnswer.charAt(i - 1) == '\r'));
                    continue;
                }

                int matchEnd = scan + 1;
                String fullMatch = rawAnswer.substring(i, matchEnd);
                String inner = rawAnswer.substring(i + CITE_PREFIX.length(), scan).trim();

                GroupedSourceResponse matched = matchCitation(fullMatch, inner, groups);
                if (matched != null) {
                    Integer idx = assignedIndices.get(matched);
                    if (idx == null) {
                        idx = nextIndex++;
                        assignedIndices.put(matched, idx);
                        matched.setCitationIndex(idx);
                    }
                    out.append('[').append(idx).append(']');
                } else {
                    char nextChar = matchEnd < len ? rawAnswer.charAt(matchEnd) : '\n';
                    if (isPunctuationOrLineEnd(nextChar) || nextChar == ' ' || nextChar == '\t') {
                        trimTrailingHorizontalWhitespace(out, protectedEnd);
                    }
                }
                i = matchEnd;
                atLineStart = false;
                continue;
            }

            out.append(c);
            atLineStart = (c == '\n' || c == '\r');
            i++;
        }

        if (assignedIndices.isEmpty()) {
            return new ResolvedAnswer(out.toString(), groups, 0);
        }

        List<GroupedSourceResponse> cited = new ArrayList<>();
        List<GroupedSourceResponse> uncited = new ArrayList<>();
        for (GroupedSourceResponse group : groups) {
            if (group.getCitationIndex() != null) {
                cited.add(group);
            } else {
                uncited.add(group);
            }
        }
        cited.sort(Comparator.comparingInt(GroupedSourceResponse::getCitationIndex));

        List<GroupedSourceResponse> ordered = new ArrayList<>(groups.size());
        ordered.addAll(cited);
        ordered.addAll(uncited);

        return new ResolvedAnswer(out.toString(), ordered, cited.size());
    }

    /**
     * Scans for the closing {@code ]} of a {@code [cite:} marker on the same line without
     * swallowing a subsequent {@code [cite:} opener.
     *
     * @return non-negative index of {@code ]} if terminated, or {@code -(stopIndex + 1)} if unterminated
     */
    private static int scanCitationEnd(String text, int start) {
        int len = text.length();
        for (int j = start; j < len; j++) {
            char ch = text.charAt(j);
            if (ch == ']') {
                return j;
            }
            if (ch == '\n' || ch == '\r') {
                return -(j + 1);
            }
            if (text.startsWith(CITE_PREFIX, j)) {
                return -(j + 1);
            }
        }
        return -(len + 1);
    }

    /**
     * Detects a CommonMark fenced code block opener (0-3 leading spaces followed by >= 3
     * backticks or tildes) at {@code lineStart} and returns the exclusive end offset of the
     * block (including its closing fence line if present, or EOF if unclosed).
     * Returns {@code -1} if {@code lineStart} does not start a fenced code block.
     */
    private static int findFencedCodeBlockEnd(String text, int lineStart) {
        int len = text.length();
        int p = lineStart;
        int indent = 0;
        while (p < len && indent < 3 && text.charAt(p) == ' ') {
            p++;
            indent++;
        }
        if (p >= len) {
            return -1;
        }
        char fenceChar = text.charAt(p);
        if (fenceChar != '`' && fenceChar != '~') {
            return -1;
        }
        int fenceLen = countRun(text, p, fenceChar);
        if (fenceLen < 3) {
            return -1;
        }
        // Per CommonMark, backtick fence info strings may not contain backticks
        int lineEnd = findLineEnd(text, p + fenceLen);
        if (fenceChar == '`') {
            for (int k = p + fenceLen; k < lineEnd; k++) {
                char ch = text.charAt(k);
                if (ch == '`') {
                    return -1;
                }
                if (ch == '\n' || ch == '\r') {
                    break;
                }
            }
        }

        int pos = lineEnd;
        while (pos < len) {
            int nextLineEnd = findLineEnd(text, pos);
            if (isClosingFence(text, pos, nextLineEnd, fenceChar, fenceLen)) {
                return nextLineEnd;
            }
            pos = nextLineEnd;
        }
        return len;
    }

    private static boolean isClosingFence(String text, int lineStart, int lineEnd, char fenceChar, int minFenceLen) {
        int p = lineStart;
        int indent = 0;
        while (p < lineEnd && indent < 3 && text.charAt(p) == ' ') {
            p++;
            indent++;
        }
        if (p >= lineEnd || text.charAt(p) != fenceChar) {
            return false;
        }
        int run = countRun(text, p, fenceChar);
        if (run < minFenceLen) {
            return false;
        }
        for (int k = p + run; k < lineEnd; k++) {
            char ch = text.charAt(k);
            if (ch != ' ' && ch != '\t' && ch != '\r' && ch != '\n') {
                return false;
            }
        }
        return true;
    }

    private static int findLineEnd(String text, int start) {
        int len = text.length();
        int p = start;
        while (p < len) {
            char ch = text.charAt(p);
            if (ch == '\n') {
                return p + 1;
            }
            if (ch == '\r') {
                return (p + 1 < len && text.charAt(p + 1) == '\n') ? p + 2 : p + 1;
            }
            p++;
        }
        return len;
    }

    private static int countRun(String text, int start, char ch) {
        int len = text.length();
        int p = start;
        while (p < len && text.charAt(p) == ch) {
            p++;
        }
        return p - start;
    }

    private static int findMatchingBacktickRun(String text, int start, int targetLen) {
        int len = text.length();
        int p = start;
        while (p < len) {
            if (text.charAt(p) == '`') {
                int run = countRun(text, p, '`');
                if (run == targetLen) {
                    return p;
                }
                p += run;
            } else {
                p++;
            }
        }
        return -1;
    }

    private static void trimTrailingHorizontalWhitespace(StringBuilder out, int minLen) {
        int end = out.length();
        while (end > minLen) {
            char ch = out.charAt(end - 1);
            if (ch == ' ' || ch == '\t') {
                end--;
            } else {
                break;
            }
        }
        out.setLength(end);
    }

    private GroupedSourceResponse matchCitation(String fullMatch, String inner, List<GroupedSourceResponse> groups) {
        if (inner.isEmpty() || groups.isEmpty()) {
            return null;
        }

        Matcher pkgMatcher = PACKAGE_CITE_PATTERN.matcher(inner);
        if (pkgMatcher.matches()) {
            String citedPkg = pkgMatcher.group(1).trim();
            if (citedPkg.isEmpty() || "UNKNOWN".equalsIgnoreCase(citedPkg)) {
                return null;
            }
            return findMatchingPackageGroup(citedPkg, groups);
        }

        List<Citation> parsed = citationParser.parseCitations(fullMatch);
        if (parsed.size() != 1 || !parsed.get(0).validSyntax()) {
            return null;
        }
        Citation cite = parsed.get(0);
        String citedPath = normalizePath(cite.filePath());
        if (citedPath.isEmpty()
                || "UNKNOWN".equalsIgnoreCase(citedPath)
                || citedPath.toUpperCase(Locale.ROOT).endsWith("/UNKNOWN")) {
            return null;
        }

        return findMatchingFileGroup(cite, citedPath, groups);
    }

    private GroupedSourceResponse findMatchingPackageGroup(String citedPkg, List<GroupedSourceResponse> groups) {
        for (GroupedSourceResponse group : groups) {
            if (!isPackageGroup(group)) {
                continue;
            }
            if (citedPkg.equals(group.getPackageName())) {
                return group;
            }
            if (group.getChunks() != null) {
                for (ChunkResponse chunk : group.getChunks()) {
                    if (citedPkg.equals(chunk.getPackageName()) || citedPkg.equals(chunk.getElementName())) {
                        return group;
                    }
                }
            }
        }
        return null;
    }

    /**
     * Prefers an exact normalized path match; falls back to segment-boundary suffix matching
     * ({@code "/" + citedPath}) only when exactly one distinct supplied file path matches.
     */
    private GroupedSourceResponse findMatchingFileGroup(Citation cite, String citedPath, List<GroupedSourceResponse> groups) {
        List<GroupedSourceResponse> exactGroups = new ArrayList<>();
        List<GroupedSourceResponse> suffixGroups = new ArrayList<>();
        Set<String> suffixMatchedPaths = new LinkedHashSet<>();

        for (GroupedSourceResponse group : groups) {
            if (isPackageGroup(group)) {
                continue;
            }
            String groupPath = normalizePath(group.getFilePath());
            if (groupPath.isEmpty()) {
                continue;
            }
            if (groupPath.equals(citedPath)) {
                exactGroups.add(group);
            } else if (groupPath.endsWith("/" + citedPath)) {
                suffixGroups.add(group);
                suffixMatchedPaths.add(groupPath);
            }
        }

        List<GroupedSourceResponse> candidates;
        if (!exactGroups.isEmpty()) {
            candidates = exactGroups;
        } else if (suffixMatchedPaths.size() == 1) {
            candidates = suffixGroups;
        } else {
            // No match, or ambiguous suffix across multiple distinct supplied files
            return null;
        }

        for (GroupedSourceResponse group : candidates) {
            List<ChunkResponse> chunks = group.getChunks();
            if (chunks == null || chunks.isEmpty()) {
                continue;
            }
            for (ChunkResponse chunk : chunks) {
                if ("PACKAGE".equalsIgnoreCase(chunk.getType())) {
                    continue;
                }
                if (linesOverlap(cite, chunk) || symbolMatches(cite, chunk)) {
                    return group;
                }
            }
        }
        return null;
    }

    private static boolean isPackageGroup(GroupedSourceResponse group) {
        return group != null && "PACKAGE".equalsIgnoreCase(group.getSourceType());
    }

    private static String normalizePath(String rawPath) {
        if (rawPath == null) {
            return "";
        }
        String p = rawPath.trim().replace('\\', '/');
        while (p.startsWith("./")) {
            p = p.substring(2);
        }
        while (p.startsWith("/")) {
            p = p.substring(1);
        }
        return p;
    }

    private static boolean linesOverlap(Citation cite, ChunkResponse chunk) {
        if (cite.startLine() == null || cite.endLine() == null) {
            return false;
        }
        int cs = chunk.getStartLine();
        int ce = chunk.getEndLine();
        if (cs <= 0 || ce < cs) {
            return false;
        }
        return cite.startLine() <= ce && cite.endLine() >= cs;
    }

    private static boolean symbolMatches(Citation cite, ChunkResponse chunk) {
        if (!cite.hasSymbol()) {
            return false;
        }
        String rawSym = cite.symbol().trim();
        // Strip trailing parameter list if LLM cited Foo#bar(String)
        int parenIdx = rawSym.indexOf('(');
        String sym = parenIdx > 0 ? rawSym.substring(0, parenIdx).trim() : rawSym;
        if (sym.isEmpty()) {
            return false;
        }
        String elem = chunk.getElementName() != null ? chunk.getElementName().trim() : "";
        String cls = chunk.getClassName() != null ? chunk.getClassName().trim() : "";

        if (!elem.isEmpty() && (sym.equals(elem)
                || sym.endsWith("." + elem)
                || sym.endsWith("#" + elem))) {
            return true;
        }
        if (!cls.isEmpty() && (sym.equals(cls)
                || sym.endsWith("." + cls)
                || sym.endsWith("#" + cls))) {
            return true;
        }
        if (!cls.isEmpty() && !elem.isEmpty()) {
            String dotForm = cls + "." + elem;
            String hashForm = cls + "#" + elem;
            return sym.equals(dotForm) || sym.equals(hashForm)
                    || sym.endsWith("." + dotForm) || sym.endsWith("." + hashForm);
        }
        return false;
    }

    private static boolean isPunctuationOrLineEnd(char c) {
        return c == '.' || c == ',' || c == ';' || c == ':' || c == '!' || c == '?'
                || c == ')' || c == '\n' || c == '\r';
    }
}
