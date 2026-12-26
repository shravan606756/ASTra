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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lightweight, in-memory verifier and rewriter for inline citations in live chat responses.
 * Reuses {@link CitationParser} for file citations and additionally handles synthetic package
 * citations ({@code [cite: package:<packageName>]}), matching exclusively against supplied
 * context chunks with zero disk or JGit overhead.
 */
@Component
public class LiveCitationResolver {

    private static final Pattern CITE_BLOCK_PATTERN = Pattern.compile("\\[cite:\\s*([^\\]]*)\\]");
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
        if (rawAnswer == null || rawAnswer.isEmpty() || !rawAnswer.contains("[cite:")) {
            return new ResolvedAnswer(rawAnswer, groups, 0);
        }

        Map<GroupedSourceResponse, Integer> assignedIndices = new IdentityHashMap<>();
        int nextIndex = 1;

        StringBuilder out = new StringBuilder(rawAnswer.length());
        Matcher matcher = CITE_BLOCK_PATTERN.matcher(rawAnswer);
        int cursor = 0;

        while (matcher.find()) {
            int matchStart = matcher.start();
            int matchEnd = matcher.end();
            String fullMatch = matcher.group(0);
            String inner = matcher.group(1) != null ? matcher.group(1).trim() : "";

            GroupedSourceResponse matched = matchCitation(fullMatch, inner, groups);
            if (matched != null) {
                Integer idx = assignedIndices.get(matched);
                if (idx == null) {
                    idx = nextIndex++;
                    assignedIndices.put(matched, idx);
                    matched.setCitationIndex(idx);
                }
                out.append(rawAnswer, cursor, matchStart);
                out.append('[').append(idx).append(']');
            } else {
                // Strip unverified/malformed tag without leaving stray space before punctuation or double spaces
                int trimStart = matchStart;
                char nextChar = matchEnd < rawAnswer.length() ? rawAnswer.charAt(matchEnd) : '\n';
                boolean collapseLeadingSpace = isPunctuationOrLineEnd(nextChar) || nextChar == ' ' || nextChar == '\t';
                if (collapseLeadingSpace) {
                    while (trimStart > cursor
                            && (rawAnswer.charAt(trimStart - 1) == ' ' || rawAnswer.charAt(trimStart - 1) == '\t')) {
                        trimStart--;
                    }
                }
                out.append(rawAnswer, cursor, trimStart);
            }
            cursor = matchEnd;
        }
        out.append(rawAnswer, cursor, rawAnswer.length());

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

    private GroupedSourceResponse findMatchingFileGroup(Citation cite, String citedPath, List<GroupedSourceResponse> groups) {
        for (GroupedSourceResponse group : groups) {
            if (isPackageGroup(group)) {
                continue;
            }
            if (!pathsMatch(citedPath, group.getFilePath())) {
                continue;
            }
            List<ChunkResponse> chunks = group.getChunks();
            if (chunks == null || chunks.isEmpty()) {
                continue;
            }
            for (ChunkResponse chunk : chunks) {
                if ("PACKAGE".equalsIgnoreCase(chunk.getType())) {
                    continue;
                }
                if (!pathsMatch(citedPath, chunk.getFilePath())) {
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

    private static boolean pathsMatch(String citedNorm, String rawChunkPath) {
        String chunkNorm = normalizePath(rawChunkPath);
        if (citedNorm.isEmpty() || chunkNorm.isEmpty()) {
            return false;
        }
        if (citedNorm.equals(chunkNorm)) {
            return true;
        }
        if (chunkNorm.endsWith("/" + citedNorm)) {
            return true;
        }
        return chunkNorm.contains("/") && citedNorm.endsWith("/" + chunkNorm);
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
