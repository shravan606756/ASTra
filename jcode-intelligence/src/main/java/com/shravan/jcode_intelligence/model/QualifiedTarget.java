package com.shravan.jcode_intelligence.model;

import java.util.List;
import java.util.Map;

/**
 * Immutable representation of an extracted Java target keeping owner, member,
 * entity kind, and optional erased parameter signature coupled.
 */
public record QualifiedTarget(String owner, String member, EntityKind kind, List<String> erasedSignature) {
    public enum EntityKind { TYPE, METHOD, FIELD, CONSTRUCTOR, MEMBER }

    public QualifiedTarget {
        owner = (owner != null && !owner.isBlank()) ? owner.trim() : null;
        member = (member != null && !member.isBlank()) ? member.trim() : null;
        kind = (kind != null) ? kind : (member != null ? EntityKind.MEMBER : EntityKind.TYPE);
        erasedSignature = (erasedSignature == null) ? null : List.copyOf(erasedSignature);
    }

    public String symbol() {
        if (member == null) {
            return owner;
        }
        String sig = erasedSignature == null
                ? ""
                : "(" + (erasedSignature.isEmpty() ? "void" : String.join(",", erasedSignature)) + ")";
        if ("<init>".equals(member) && owner != null) {
            return owner + "::new" + sig;
        }
        return (owner == null ? "" : owner + ".") + member + sig;
    }

    /**
     * Parses a canonical symbol or binding target key (including constructor overload
     * keys such as {@code Owner::new(String)} and {@code Owner.<init>(String)}).
     * Returns {@code null} when {@code raw} is not a valid structural symbol key.
     */
    public static QualifiedTarget parseTargetKey(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        String parseable = trimmed.endsWith("()")
                ? trimmed.substring(0, trimmed.length() - 2) + "(void)"
                : trimmed;
        int ctorRefSig = parseable.indexOf("::new(");
        if (ctorRefSig > 0 && parseable.endsWith(")")) {
            String owner = parseable.substring(0, ctorRefSig).trim();
            String sigSuffix = parseable.substring(ctorRefSig + "::new".length());
            try {
                var parsed = com.shravan.jcode_intelligence.service.calls.CallTargetParser.parse(owner + ".__ctor__" + sigSuffix);
                return new QualifiedTarget(parsed.ownerType(), "<init>", EntityKind.CONSTRUCTOR, parsed.parameterTypes());
            } catch (IllegalArgumentException ignored) {
                return null;
            }
        }
        int initIdx = parseable.indexOf(".<init>");
        if (initIdx > 0) {
            String owner = parseable.substring(0, initIdx).trim();
            String suffix = parseable.substring(initIdx + ".<init>".length()).trim();
            if (suffix.isEmpty()) {
                try {
                    var parsed = com.shravan.jcode_intelligence.service.calls.CallTargetParser.parse(owner + "::new");
                    return new QualifiedTarget(parsed.ownerType(), "<init>", EntityKind.CONSTRUCTOR, null);
                } catch (IllegalArgumentException ignored) {
                    return null;
                }
            }
            if (suffix.startsWith("(") && suffix.endsWith(")")) {
                try {
                    var parsed = com.shravan.jcode_intelligence.service.calls.CallTargetParser.parse(owner + ".__ctor__" + suffix);
                    return new QualifiedTarget(parsed.ownerType(), "<init>", EntityKind.CONSTRUCTOR, parsed.parameterTypes());
                } catch (IllegalArgumentException ignored) {
                    return null;
                }
            }
        }
        try {
            var parsed = com.shravan.jcode_intelligence.service.calls.CallTargetParser.parse(parseable);
            EntityKind kind;
            if ("<init>".equals(parsed.methodName())) {
                kind = EntityKind.CONSTRUCTOR;
            } else if (parsed.methodName() == null) {
                kind = EntityKind.TYPE;
            } else {
                kind = EntityKind.METHOD;
            }
            return new QualifiedTarget(parsed.ownerType(), parsed.methodName(), kind, parsed.parameterTypes());
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    /**
     * Returns whether {@code metadata} has the same owner as this target.
     * Unqualified targets ({@code owner == null}) impose no owner constraint and return {@code true}.
     */
    public boolean matchesOwner(Map<String, Object> metadata) {
        if (owner == null) {
            return true;
        }
        if (metadata == null) {
            return false;
        }
        String simple = textValue(metadata.get("className"));
        String pkg = textValue(metadata.get("packageName"));
        if (owner.equals(simple)) {
            return true;
        }
        if (!pkg.isEmpty() && !simple.isEmpty() && owner.equals(pkg + "." + simple)) {
            return true;
        }
        String chunkOwner = extractChunkIdOwner(metadata.get("chunkId"));
        if (!chunkOwner.isEmpty()) {
            return owner.equals(chunkOwner) || chunkOwner.endsWith("." + owner);
        }
        return false;
    }

    /**
     * Returns {@code true} if this target specifies an {@code owner} and the candidate
     * metadata does not match that owner.
     */
    public boolean conflictsWithOwner(Map<String, Object> metadata) {
        return owner != null && !matchesOwner(metadata);
    }

    /**
     * Returns whether {@code metadata} matches this target's member name (including method fragments
     * and constructors).
     */
    public boolean matchesMember(Map<String, Object> metadata) {
        if (member == null) {
            return true;
        }
        if (metadata == null) {
            return false;
        }
        String elementName = textValue(metadata.get("elementName"));
        String methodName = textValue(metadata.get("methodName"));
        String type = textValue(metadata.get("type"));
        if (member.equalsIgnoreCase(elementName)
                || member.equalsIgnoreCase(methodName)
                || elementName.startsWith(member + "#")) {
            return true;
        }
        if ("<init>".equals(member) && "CONSTRUCTOR".equalsIgnoreCase(type)) {
            return owner == null || matchesOwner(metadata);
        }
        return false;
    }

    /**
     * Returns whether {@code metadata} satisfies this target's supplied erased parameter signature.
     * Targets without an explicit signature ({@code erasedSignature == null}) match any overload.
     */
    public boolean matchesSignature(Map<String, Object> metadata) {
        if (erasedSignature == null) {
            return true;
        }
        if (metadata == null) {
            return false;
        }
        String identity = textValue(metadata.get("identityKey"));
        if (identity.isEmpty()) {
            identity = textValue(metadata.get("signature"));
        }
        int open = identity.indexOf('(');
        int close = identity.lastIndexOf(')');
        if (open < 0 || close <= open) {
            return false;
        }
        String args = identity.substring(open + 1, close).trim();
        List<String> actual;
        if (args.isEmpty() || "void".equals(args)) {
            actual = List.of();
        } else {
            // Remove balanced generic parameters before splitting the erased signature.
            StringBuilder erased = new StringBuilder();
            int genericDepth = 0;
            for (char ch : args.toCharArray()) {
                if (ch == '<') genericDepth++;
                else if (ch == '>') genericDepth--;
                else if (genericDepth == 0) erased.append(ch);
            }
            if (genericDepth != 0) return false;
            String[] parts = erased.toString().split(",");
            List<String> parsedActual = new java.util.ArrayList<>(parts.length);
            for (String part : parts) {
                String trimmed = part.trim();
                int spaceIdx = trimmed.lastIndexOf(' ');
                if (spaceIdx > 0) trimmed = trimmed.substring(0, spaceIdx).trim();
                parsedActual.add(trimmed.replaceAll("\\s+", "").replace("...", "[]"));
            }
            actual = parsedActual;
        }
        if (actual.size() != erasedSignature.size()) {
            return false;
        }
        for (int i = 0; i < actual.size(); i++) {
            String expected = erasedSignature.get(i)
                    .replaceAll("<[^>]*>", "")
                    .replaceAll("\\s+", "")
                    .replace("...", "[]");
            String found = actual.get(i);
            if (!found.equals(expected) && (expected.contains(".") || !found.endsWith("." + expected))) {
                return false;
            }
        }
        return true;
    }

    private static String extractChunkIdOwner(Object rawChunkId) {
        String chunkId = textValue(rawChunkId);
        int sep = chunkId.indexOf("::");
        return sep > 0 ? chunkId.substring(0, sep) : "";
    }

    private static String textValue(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }
}
