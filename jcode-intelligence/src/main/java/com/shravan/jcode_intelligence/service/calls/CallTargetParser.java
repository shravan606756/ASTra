package com.shravan.jcode_intelligence.service.calls;

import com.shravan.jcode_intelligence.model.calls.CallTarget;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Parses and validates user input for the {@code calls} command into a structured {@link CallTarget}.
 *
 * <p>Supported forms:
 * <ul>
 *   <li>{@code execute} or {@code execute()} -> method-name lookup (matches all overloads)</li>
 *   <li>{@code execute(BackupJob, ProcessHolder)} or {@code execute(void)} -> explicit signature overload lookup</li>
 *   <li>{@code BackupStrategy.execute} or {@code pkg.BackupStrategy.execute(Job)} -> qualified method lookup</li>
 *   <li>{@code BackupStrategy::execute} or {@code BackupStrategy::new} -> method/constructor reference lookup</li>
 *   <li>{@code ThreadPoolTaskExecutor} or {@code com.example.MyType} -> type/class target lookup</li>
 * </ul>
 */
public final class CallTargetParser {

    private static final Pattern IDENTIFIER_PATTERN = Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*");
    private static final Pattern PARAM_TYPE_PATTERN = Pattern.compile(
            "[A-Za-z_$][A-Za-z0-9_$.]*(?:<[^>]+>)?(?:\\[\\])*(?:\\.\\.\\.)?"
    );

    private CallTargetParser() {
    }

    public static CallTarget parse(String rawInput) {
        if (rawInput == null || rawInput.isBlank()) {
            throw new IllegalArgumentException(usageMessage("Target cannot be empty."));
        }

        String input = rawInput.trim();

        // Reject source file suffixes such as AsyncConfig.java
        if (input.endsWith(".java") || input.endsWith(".class")) {
            throw new IllegalArgumentException(
                    "Use a Java symbol or type name instead of a file name ('" + input + "'). "
                            + usageExamples());
        }

        // Reject obvious multi-word prose outside parentheses (e.g. "who calls execute")
        int openParen = input.indexOf('(');
        String prefixBeforeParen = openParen >= 0 ? input.substring(0, openParen).trim() : input;
        if (prefixBeforeParen.chars().anyMatch(Character::isWhitespace)) {
            throw new IllegalArgumentException(
                    "Unexpected whitespace in target '" + input + "'. " + usageExamples());
        }

        // Check method reference syntax first: Type::method or Type::new
        if (input.contains("::")) {
            return parseMethodReference(input);
        }

        // Parse optional parameter list
        List<String> paramTypes = null;
        String base = input;
        if (openParen >= 0 || input.indexOf(')') >= 0) {
            if (openParen <= 0 || !input.endsWith(")")) {
                throw new IllegalArgumentException(
                        "Malformed parameter list in target '" + input + "'. " + usageExamples());
            }
            base = input.substring(0, openParen).trim();
            String inside = input.substring(openParen + 1, input.length() - 1).trim();
            if (!inside.isEmpty()) {
                paramTypes = parseParameterTypes(inside, input);
            }
            // Empty parens e.g. execute() stays paramTypes == null so it behaves identically to execute
        }

        if (base.isEmpty()) {
            throw new IllegalArgumentException(usageMessage("Missing method or type name in '" + input + "'."));
        }

        String[] segments = splitDotted(base, input);
        if (segments.length == 1) {
            String token = validateIdentifier(segments[0], input);
            if (paramTypes == null && isLikelyTypeName(token)) {
                return new CallTarget(input, CallTarget.TargetKind.TYPE, token, null, null, token);
            }
            String display = formatDisplay(null, token, paramTypes, false);
            return new CallTarget(input, CallTarget.TargetKind.METHOD, null, token, paramTypes, display);
        }

        String last = validateIdentifier(segments[segments.length - 1], input);
        String secondLast = validateIdentifier(segments[segments.length - 2], input);
        for (int i = 0; i < segments.length - 2; i++) {
            validateIdentifier(segments[i], input);
        }

        // Dotted FQN of a class/type without parentheses where last segment is PascalCase (e.g. org.pkg.AsyncConfig)
        if (openParen < 0 && Character.isUpperCase(last.charAt(0))) {
            return new CallTarget(input, CallTarget.TargetKind.TYPE, base, null, null, base);
        }

        // Qualified method: Type.method or pkg.Type.method
        if (!Character.isUpperCase(secondLast.charAt(0))) {
            throw new IllegalArgumentException(
                    "Qualified target '" + input + "' must specify an enclosing type before '." + last + "'. "
                            + usageExamples());
        }
        String ownerType = base.substring(0, base.lastIndexOf('.'));
        String display = formatDisplay(ownerType, last, paramTypes, false);
        return new CallTarget(input, CallTarget.TargetKind.QUALIFIED_METHOD, ownerType, last, paramTypes, display);
    }

    private static CallTarget parseMethodReference(String input) {
        if (input.indexOf('(') >= 0 || input.indexOf(')') >= 0) {
            throw new IllegalArgumentException(
                    "Method references cannot include parameter lists ('" + input + "'). Use 'ClassName::methodName'.");
        }
        int idx = input.indexOf("::");
        if (idx <= 0 || idx != input.lastIndexOf("::")) {
            throw new IllegalArgumentException(
                    "Malformed method reference '" + input + "'. Use 'ClassName::methodName' or 'ClassName::new'.");
        }
        String ownerPart = input.substring(0, idx).trim();
        String memberPart = input.substring(idx + 2).trim();
        if (ownerPart.isEmpty() || memberPart.isEmpty()) {
            throw new IllegalArgumentException(
                    "Malformed method reference '" + input + "'. Use 'ClassName::methodName' or 'ClassName::new'.");
        }
        String[] ownerSegs = splitDotted(ownerPart, input);
        for (String seg : ownerSegs) {
            validateIdentifier(seg, input);
        }
        String methodName;
        if ("new".equals(memberPart)) {
            methodName = "<init>";
        } else {
            methodName = validateIdentifier(memberPart, input);
        }
        String display = ownerPart + "::" + ("<init>".equals(methodName) ? "new" : methodName);
        return new CallTarget(input, CallTarget.TargetKind.METHOD_REFERENCE, ownerPart, methodName, null, display);
    }

    private static List<String> parseParameterTypes(String inside, String fullInput) {
        if ("void".equals(inside)) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int angleDepth = 0;
        for (int i = 0; i < inside.length(); i++) {
            char c = inside.charAt(i);
            if (c == '<') {
                angleDepth++;
                current.append(c);
            } else if (c == '>') {
                angleDepth--;
                if (angleDepth < 0) {
                    throw new IllegalArgumentException("Unbalanced '<>' in signature '" + fullInput + "'.");
                }
                current.append(c);
            } else if (c == ',' && angleDepth == 0) {
                addParamToken(current.toString(), result, fullInput);
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        if (angleDepth != 0) {
            throw new IllegalArgumentException("Unbalanced '<>' in signature '" + fullInput + "'.");
        }
        addParamToken(current.toString(), result, fullInput);
        return List.copyOf(result);
    }

    private static void addParamToken(String rawParam, List<String> result, String fullInput) {
        String trimmed = rawParam.trim().replaceAll("\\s+", "");
        if (trimmed.isEmpty() || !PARAM_TYPE_PATTERN.matcher(trimmed).matches()) {
            throw new IllegalArgumentException(
                    "Invalid parameter type '" + rawParam.trim() + "' in target '" + fullInput + "'.");
        }
        result.add(trimmed);
    }

    private static String[] splitDotted(String base, String fullInput) {
        if (base.startsWith(".") || base.endsWith(".") || base.contains("..")) {
            throw new IllegalArgumentException("Malformed qualified name '" + fullInput + "'. " + usageExamples());
        }
        return base.split("\\.");
    }

    private static String validateIdentifier(String token, String fullInput) {
        if (!IDENTIFIER_PATTERN.matcher(token).matches()) {
            throw new IllegalArgumentException(
                    "Invalid Java identifier '" + token + "' in target '" + fullInput + "'. " + usageExamples());
        }
        return token;
    }

    private static boolean isLikelyTypeName(String token) {
        return !token.isEmpty() && Character.isUpperCase(token.charAt(0));
    }

    private static String formatDisplay(String ownerType, String methodName, List<String> paramTypes, boolean ref) {
        StringBuilder sb = new StringBuilder();
        if (ownerType != null && !ownerType.isBlank()) {
            sb.append(ownerType).append(ref ? "::" : ".");
        }
        sb.append(methodName);
        if (paramTypes != null) {
            String args = paramTypes.isEmpty() ? "void" : String.join(", ", paramTypes);
            sb.append("(").append(args).append(")");
        } else if (!ref) {
            sb.append("()");
        }
        return sb.toString();
    }

    private static String usageMessage(String prefix) {
        return prefix + " " + usageExamples();
    }

    public static String usageExamples() {
        return "Usage: calls <method | method() | Class.method | Class.method(Type1, Type2) | Class::method | ClassName>";
    }
}
