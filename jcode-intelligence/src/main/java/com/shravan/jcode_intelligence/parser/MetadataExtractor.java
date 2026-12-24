package com.shravan.jcode_intelligence.parser;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.ImportDeclaration;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.NodeList;
import com.github.javaparser.ast.body.*;
import com.github.javaparser.ast.comments.JavadocComment;
import com.github.javaparser.ast.nodeTypes.NodeWithModifiers;
import com.github.javaparser.ast.type.ArrayType;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.ast.type.IntersectionType;
import com.github.javaparser.ast.type.PrimitiveType;
import com.github.javaparser.ast.type.Type;
import com.github.javaparser.ast.type.TypeParameter;
import com.github.javaparser.ast.type.UnionType;
import com.github.javaparser.ast.type.VarType;
import com.github.javaparser.ast.type.VoidType;
import com.github.javaparser.ast.type.WildcardType;
import com.shravan.jcode_intelligence.model.CodeChunk;
import org.springframework.stereotype.Component;

import java.lang.ref.SoftReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Extracts AST metadata from JavaParser nodes and populates CodeChunk fields.
 *
 * <p>This class is responsible only for reading the AST — it does NOT
 * determine the content of a chunk. Content is set by the caller
 * (ChunkGenerator, ClassSummaryBuilder, MethodFragmenter).
 */
@Component
public class MetadataExtractor {

    public static final com.github.javaparser.ast.DataKey<String> RELATIVE_FILE_PATH_KEY =
            new com.github.javaparser.ast.DataKey<>() {};

    private record CachedParsedCu(long lastModifiedMillis, SoftReference<CompilationUnit> cuRef) {}
    private record PackageDirKey(java.nio.file.Path dir, String pkg) {}
    private record CachedPackageTypes(long dirLastModifiedMillis, Set<String> typeNames) {}

    private static final com.github.javaparser.JavaParser TYPE_LOOKUP_PARSER =
            new com.github.javaparser.JavaParser(
                    new com.github.javaparser.ParserConfiguration()
                            .setLanguageLevel(com.github.javaparser.ParserConfiguration.LanguageLevel.JAVA_21));
    private static final int MAX_PARSED_CU_CACHE = 256;
    private static final Map<java.nio.file.Path, CachedParsedCu> PARSED_CU_CACHE =
            java.util.Collections.synchronizedMap(new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<java.nio.file.Path, CachedParsedCu> eldest) {
                    return size() > MAX_PARSED_CU_CACHE;
                }
            });
    private static final Map<PackageDirKey, CachedPackageTypes> PACKAGE_TOP_LEVEL_TYPES_CACHE =
            java.util.Collections.synchronizedMap(new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<PackageDirKey, CachedPackageTypes> eldest) {
                    return size() > MAX_PARSED_CU_CACHE;
                }
            });

    // ── CompilationUnit-level extraction ──────────────────────

    public String getPackageName(CompilationUnit cu) {
        return cu.getPackageDeclaration()
                .map(pd -> pd.getNameAsString())
                .orElse("");
    }

    public List<String> getImports(CompilationUnit cu) {
        return cu.getImports()
                .stream()
                .map(ImportDeclaration::getNameAsString)
                .toList();
    }

    public String getFilePath(CompilationUnit cu) {
        return getFilePath(cu, null);
    }

    public String getFilePath(CompilationUnit cu, java.nio.file.Path checkoutRoot) {
        if (cu != null && cu.containsData(RELATIVE_FILE_PATH_KEY)) {
            String rel = cu.getData(RELATIVE_FILE_PATH_KEY);
            if (rel != null && !rel.isBlank()) {
                return com.shravan.jcode_intelligence.util.DocumentIdGenerator.normalizeFilePath(rel, checkoutRoot);
            }
        }
        return cu != null && cu.getStorage().isPresent()
                ? cu.getStorage().map(storage -> com.shravan.jcode_intelligence.util.DocumentIdGenerator.normalizeFilePath(storage.getPath().toString(), checkoutRoot))
                        .orElse("")
                : "";
    }

    // ── Type-level extraction ─────────────────────────────────

    /**
     * Returns the name of the nearest enclosing TypeDeclaration.
     * Used for members (methods, constructors, fields) that need
     * their owning class name.
     */
    public String getEnclosingClassName(Node node) {
        return node.findAncestor(TypeDeclaration.class)
                .map(TypeDeclaration::getNameAsString)
                .orElse("");
    }

    /**
     * Returns the extended superclass name, or empty string if none.
     */
    public String getSuperClass(ClassOrInterfaceDeclaration declaration) {
        return declaration.getExtendedTypes()
                .stream()
                .findFirst()
                .map(ClassOrInterfaceType::getNameAsString)
                .orElse("");
    }

    /**
     * Returns the list of implemented interface names.
     */
    public List<String> getImplementedInterfaces(ClassOrInterfaceDeclaration declaration) {
        return declaration.getImplementedTypes()
                .stream()
                .map(ClassOrInterfaceType::getNameAsString)
                .toList();
    }

    // ── Member-level extraction ───────────────────────────────

    public List<String> getAnnotations(BodyDeclaration<?> node) {
        return node.getAnnotations()
                .stream()
                .map(a -> a.toString().trim())
                .toList();
    }

    public List<String> getModifiers(Node node) {
        if (node instanceof NodeWithModifiers<?> modifiable) {
            return modifiable.getModifiers()
                    .stream()
                    .map(modifier -> modifier.getKeyword().asString())
                    .toList();
        }
        return List.of();
    }

    /**
     * Extracts the JavaDoc comment from a body declaration, or null if absent.
     */
    public String getJavadoc(BodyDeclaration<?> node) {
        return node.getComment()
                .filter(c -> c instanceof JavadocComment)
                .map(c -> c.getContent().trim())
                .orElse(null);
    }

    // ── Position extraction ───────────────────────────────────

    public int getStartLine(Node node) {
        return node.getBegin()
                .map(position -> position.line)
                .orElse(-1);
    }

    public int getEndLine(Node node) {
        return node.getEnd()
                .map(position -> position.line)
                .orElse(-1);
    }

    // ── Field-specific extraction ─────────────────────────────

    /**
     * Builds a field declaration string including annotations, modifiers,
     * type, and variable names. Example output:
     * <pre>
     *   {@literal @}Autowired
     *   private final UserRepository userRepository;
     * </pre>
     */
    public String getFieldDeclaration(FieldDeclaration field) {
        StringBuilder sb = new StringBuilder();

        // Annotations
        field.getAnnotations().forEach(a -> sb.append(a.toString().trim()).append("\n"));

        // Modifiers
        field.getModifiers().forEach(m -> sb.append(m.getKeyword().asString()).append(" "));

        // Type
        sb.append(field.getElementType().asString()).append(" ");

        // Variable names (may be multiple: int x, y, z;)
        sb.append(field.getVariables().stream()
                .map(v -> {
                    String name = v.getNameAsString();
                    return v.getInitializer()
                            .map(init -> name + " = " + init)
                            .orElse(name);
                })
                .reduce((a, b) -> a + ", " + b)
                .orElse(""));

        sb.append(";");
        return sb.toString();
    }

    /**
     * Returns the primary variable name of a field declaration.
     */
    public String getFieldName(FieldDeclaration field) {
        return field.getVariables().stream()
                .findFirst()
                .map(v -> v.getNameAsString())
                .orElse("");
    }

    /**
     * Returns all declared variable names for a multi-variable field declaration.
     */
    public List<String> getAllFieldNames(FieldDeclaration field) {
        return field.getVariables().stream()
                .map(v -> v.getNameAsString())
                .toList();
    }

    /**
     * Extracts a concise one-line class purpose summary from a class Javadoc comment.
     */
    public String extractClassPurpose(String javadoc) {
        if (javadoc == null || javadoc.isBlank()) {
            return "";
        }
        String clean = javadoc.replaceAll("/\\*+\\s*", "")
                .replaceAll("\\s*\\*+/", "")
                .replaceAll("(?m)^\\s*\\*\\s*", "")
                .trim();
        if (clean.isBlank()) {
            return "";
        }
        int periodIdx = clean.indexOf('.');
        int newlineIdx = clean.indexOf('\n');
        int endIdx = clean.length();
        if (periodIdx > 0 && periodIdx < endIdx) endIdx = periodIdx + 1;
        if (newlineIdx > 0 && newlineIdx < endIdx) endIdx = newlineIdx;

        String firstSentence = clean.substring(0, Math.min(clean.length(), Math.max(1, endIdx))).trim();
        if (firstSentence.length() > 180) {
            firstSentence = firstSentence.substring(0, 177) + "...";
        }
        return firstSentence;
    }

    // ── Signature extraction ──────────────────────────────────

    public String getMethodSignature(MethodDeclaration method) {
        return method.getDeclarationAsString(true, true, true);
    }

    public String getConstructorSignature(ConstructorDeclaration constructor) {
        return constructor.getDeclarationAsString(true, true, true);
    }

    // ── Identity key & AST erasure extraction ─────────────────

    /**
     * Erased parameter type spelling paired with whether the type was uniquely qualified
     * from AST declarations, explicit imports, owner types, or language primitives/bounds.
     */
    public record ErasedType(String spelling, boolean verifiedQualified) {
    }

    public String getMethodIdentityKey(MethodDeclaration method) {
        if (method == null) {
            return "";
        }
        CompilationUnit cu = method.findCompilationUnit().orElse(null);
        String paramTypes = method.getParameters().stream()
                .map(p -> resolveErasedParameterType(p, method, cu).spelling())
                .collect(Collectors.joining(","));
        return method.getNameAsString() + "(" + paramTypes + ")";
    }

    public String getConstructorIdentityKey(ConstructorDeclaration constructor) {
        if (constructor == null) {
            return "";
        }
        CompilationUnit cu = constructor.findCompilationUnit().orElse(null);
        String paramTypes = constructor.getParameters().stream()
                .map(p -> resolveErasedParameterType(p, constructor, cu).spelling())
                .collect(Collectors.joining(","));
        return constructor.getNameAsString() + "(" + paramTypes + ")";
    }

    public String getCompactConstructorIdentityKey(CompactConstructorDeclaration compactCtor) {
        if (compactCtor == null) {
            return "";
        }
        CompilationUnit cu = compactCtor.findCompilationUnit().orElse(null);
        String paramTypes = compactCtor.findAncestor(RecordDeclaration.class)
                .map(rec -> rec.getParameters().stream()
                        .map(p -> resolveErasedParameterType(p, rec, cu).spelling())
                        .collect(Collectors.joining(",")))
                .orElse("");
        return compactCtor.getNameAsString() + "(" + paramTypes + ")";
    }

    public ErasedType resolveErasedParameterType(Parameter param, Node contextNode) {
        CompilationUnit cu = contextNode != null
                ? contextNode.findCompilationUnit().orElse(null)
                : (param != null ? param.findCompilationUnit().orElse(null) : null);
        return resolveErasedParameterType(param, contextNode, cu);
    }

    private ErasedType resolveErasedParameterType(Parameter param, Node contextNode, CompilationUnit cu) {
        if (param == null || param.getType() == null) {
            return new ErasedType("", false);
        }
        return resolveErasedType(param.getType(), param.isVarArgs(), contextNode, cu, new HashSet<>());
    }

    public ErasedType resolveErasedType(Type type, boolean isVarArgs, Node contextNode) {
        CompilationUnit cu = contextNode != null
                ? contextNode.findCompilationUnit().orElse(null)
                : (type != null ? type.findCompilationUnit().orElse(null) : null);
        return resolveErasedType(type, isVarArgs, contextNode, cu, new HashSet<>());
    }

    private ErasedType resolveErasedType(Type type,
                                         boolean isVarArgs,
                                         Node contextNode,
                                         CompilationUnit cu,
                                         Set<String> visitedTypeVars) {
        if (type == null) {
            return new ErasedType("", false);
        }
        int arrayDepth = isVarArgs ? 1 : 0;
        Type base = type;
        while (base instanceof ArrayType arrayType) {
            arrayDepth++;
            base = arrayType.getComponentType();
        }
        String arraySuffix = "[]".repeat(arrayDepth);

        if (base instanceof PrimitiveType pt) {
            return new ErasedType(pt.getType().asString() + arraySuffix, true);
        }
        if (base instanceof VoidType) {
            return new ErasedType("void" + arraySuffix, true);
        }
        if (base instanceof WildcardType wt) {
            if (wt.getExtendedType().isPresent()) {
                ErasedType bound = resolveErasedType(
                        wt.getExtendedType().get(), false, contextNode, cu, visitedTypeVars);
                return new ErasedType(bound.spelling() + arraySuffix, bound.verifiedQualified());
            }
            return new ErasedType("java.lang.Object" + arraySuffix, true);
        }
        if (base instanceof IntersectionType it) {
            if (it.getElements().isEmpty()) {
                return new ErasedType("java.lang.Object" + arraySuffix, true);
            }
            ErasedType leftmost = resolveErasedType(
                    it.getElements().get(0), false, contextNode, cu, visitedTypeVars);
            return new ErasedType(leftmost.spelling() + arraySuffix, leftmost.verifiedQualified());
        }
        if (base instanceof UnionType ut) {
            if (ut.getElements().isEmpty()) {
                return new ErasedType("java.lang.Throwable" + arraySuffix, true);
            }
            ErasedType first = resolveErasedType(
                    ut.getElements().get(0), false, contextNode, cu, visitedTypeVars);
            return new ErasedType(first.spelling() + arraySuffix, first.verifiedQualified());
        }
        if (base instanceof VarType) {
            return new ErasedType("var" + arraySuffix, false);
        }
        if (base instanceof ClassOrInterfaceType cit) {
            List<String> segments = extractRawTypeSegments(cit);
            if (segments.isEmpty()) {
                return new ErasedType("java.lang.Object" + arraySuffix, false);
            }
            if (segments.size() == 1) {
                String singleName = segments.get(0);
                Map<String, TypeParameter> typeVars = collectVisibleTypeParameters(contextNode);
                TypeParameter tp = typeVars.get(singleName);
                if (tp != null) {
                    ErasedType boundResult = eraseTypeParameter(tp, contextNode, cu, visitedTypeVars);
                    return new ErasedType(boundResult.spelling() + arraySuffix, boundResult.verifiedQualified());
                }
            }
            ErasedType resolved = resolveClassOrInterfaceSegments(segments, contextNode, cu);
            return new ErasedType(resolved.spelling() + arraySuffix, resolved.verifiedQualified());
        }
        return new ErasedType(base.asString().replaceAll("\\s+", "") + arraySuffix, false);
    }

    private ErasedType eraseTypeParameter(TypeParameter tp,
                                            Node contextNode,
                                            CompilationUnit cu,
                                            Set<String> visitedTypeVars) {
        String name = tp.getNameAsString();
        if (!visitedTypeVars.add(name)) {
            return new ErasedType("java.lang.Object", true);
        }
        try {
            NodeList<ClassOrInterfaceType> bounds = tp.getTypeBound();
            if (bounds == null || bounds.isEmpty()) {
                return new ErasedType("java.lang.Object", true);
            }
            Node tpScope = tp.getParentNode().orElse(contextNode);
            return resolveErasedType(bounds.get(0), false, tpScope, cu, visitedTypeVars);
        } finally {
            visitedTypeVars.remove(name);
        }
    }

    private List<String> extractRawTypeSegments(ClassOrInterfaceType cit) {
        List<String> segments = new ArrayList<>();
        ClassOrInterfaceType cursor = cit;
        while (cursor != null) {
            segments.add(0, cursor.getNameAsString());
            cursor = cursor.getScope().orElse(null);
        }
        return segments;
    }

    private Map<String, TypeParameter> collectVisibleTypeParameters(Node contextNode) {
        Map<String, TypeParameter> map = new LinkedHashMap<>();
        Node cursor = contextNode;
        while (cursor != null) {
            if (cursor instanceof MethodDeclaration md) {
                for (TypeParameter tp : md.getTypeParameters()) {
                    map.putIfAbsent(tp.getNameAsString(), tp);
                }
                if (md.isStatic()) {
                    break;
                }
            } else if (cursor instanceof ConstructorDeclaration cd) {
                for (TypeParameter tp : cd.getTypeParameters()) {
                    map.putIfAbsent(tp.getNameAsString(), tp);
                }
            } else if (cursor instanceof InitializerDeclaration init) {
                if (init.isStatic()) {
                    break;
                }
            } else if (cursor instanceof ClassOrInterfaceDeclaration cid) {
                for (TypeParameter tp : cid.getTypeParameters()) {
                    map.putIfAbsent(tp.getNameAsString(), tp);
                }
                if (cid.isStatic() || isNestedInsideStaticContainer(cid)) {
                    break;
                }
            } else if (cursor instanceof RecordDeclaration rd) {
                for (TypeParameter tp : rd.getTypeParameters()) {
                    map.putIfAbsent(tp.getNameAsString(), tp);
                }
                if (rd.getParentNode().filter(TypeDeclaration.class::isInstance).isPresent()) {
                    break;
                }
            } else if (cursor instanceof EnumDeclaration ed) {
                if (ed.getParentNode().filter(TypeDeclaration.class::isInstance).isPresent()) {
                    break;
                }
            }
            cursor = cursor.getParentNode().orElse(null);
        }
        return map;
    }

    private static boolean isNestedInsideStaticContainer(ClassOrInterfaceDeclaration cid) {
        Optional<Node> parentOpt = cid.getParentNode();
        if (parentOpt.isEmpty()) {
            return false;
        }
        Node parent = parentOpt.get();
        if (parent instanceof ClassOrInterfaceDeclaration outerClass && outerClass.isInterface()) {
            return true;
        }
        return parent instanceof EnumDeclaration || parent instanceof RecordDeclaration;
    }

    private ErasedType resolveClassOrInterfaceSegments(List<String> segments,
                                                       Node contextNode,
                                                       CompilationUnit cu) {
        String pkg = cu != null ? getPackageName(cu) : "";
        String first = segments.get(0);
        String tail = segments.size() > 1 ? "." + String.join(".", segments.subList(1, segments.size())) : "";

        // 1. Enclosing owner / member types in enclosing type chain and inherited supertypes
        if (segments.size() >= 2) {
            String qualifiedFqn = resolveQualifiedMemberReference(segments, contextNode, cu);
            if (qualifiedFqn != null) {
                return new ErasedType(qualifiedFqn, true);
            }
        }
        Node cursor = contextNode;
        while (cursor != null) {
            if (cursor instanceof TypeDeclaration<?> ownerTd) {
                TypeDeclaration<?> memberMatch = findDirectMemberType(ownerTd, first);
                if (memberMatch != null) {
                    return new ErasedType(buildTypeFqn(memberMatch, pkg) + tail, true);
                }
                String inheritedMemberFqn = resolveInheritedMemberType(ownerTd, first, cu, new HashSet<>());
                if (inheritedMemberFqn != null) {
                    return new ErasedType(inheritedMemberFqn + tail, true);
                }
                if (ownerTd.getNameAsString().equals(first)) {
                    return new ErasedType(buildTypeFqn(ownerTd, pkg) + tail, true);
                }
            }
            cursor = cursor.getParentNode().orElse(null);
        }

        // 2. Top-level types declared in the same CompilationUnit
        if (cu != null) {
            for (TypeDeclaration<?> topTd : cu.getTypes()) {
                if (topTd.getNameAsString().equals(first)) {
                    String topFqn = pkg.isBlank() ? first : pkg + "." + first;
                    return new ErasedType(topFqn + tail, true);
                }
            }
        }

        // 3. Explicit single-type / static nested imports
        Map<String, String> explicitImports = new HashMap<>();
        List<String> wildcardImports = new ArrayList<>();
        if (cu != null) {
            for (ImportDeclaration imp : cu.getImports()) {
                String impName = imp.getNameAsString();
                if (imp.isAsterisk()) {
                    if (!imp.isStatic()) {
                        wildcardImports.add(impName);
                    }
                    continue;
                }
                int lastDot = impName.lastIndexOf('.');
                String simple = lastDot >= 0 ? impName.substring(lastDot + 1) : impName;
                explicitImports.putIfAbsent(simple, impName);
            }
        }
        if (explicitImports.containsKey(first)) {
            return new ErasedType(explicitImports.get(first) + tail, true);
        }

        // 4. Same-package (including default package) type declared in another source file (takes precedence over java.lang.*)
        if (hasSamePackageTypeDeclaration(first, pkg, cu)) {
            String ref = String.join(".", segments);
            return new ErasedType(pkg.isBlank() ? ref : pkg + "." + ref, true);
        }

        // 5. Implicit java.lang.* built-in types (only when not shadowed by CU/imports/same-package type)
        if (isJavaLangClass(segments)) {
            return new ErasedType("java.lang." + String.join(".", segments), true);
        }

        // 5. Explicitly package-qualified reference in source (e.g. java.util.List or com.ext.Foo)
        String joined = String.join(".", segments);
        if (segments.size() >= 2 && Character.isLowerCase(first.charAt(0))) {
            return new ErasedType(joined, true);
        }

        // 6. External or same-package type without explicit import or CU declaration:
        //    - If wildcard imports exist or package is blank, cannot uniquely qualify -> deterministic simple spelling, unverified
        //    - If package is explicit and no wildcard imports exist, resolve via package deterministically without treating as verified resolver match
        if (!wildcardImports.isEmpty() || pkg.isBlank()) {
            return new ErasedType(joined, false);
        }
        return new ErasedType(pkg + "." + joined, false);
    }

    private String resolveInheritedMemberType(TypeDeclaration<?> ownerTd,
                                                String targetSimpleName,
                                                CompilationUnit originCu,
                                                Set<String> visitedOwnerFqns) {
        ResolvedOwnerType owner = resolveInheritedMemberTypeOwner(ownerTd, targetSimpleName, originCu, visitedOwnerFqns);
        return (owner != null && owner.typeDecl() != null) ? buildTypeFqn(owner.typeDecl(), owner.packageName()) : null;
    }

    private ResolvedOwnerType resolveInheritedMemberTypeOwner(TypeDeclaration<?> ownerTd,
                                                              String targetSimpleName,
                                                              CompilationUnit originCu,
                                                              Set<String> visitedOwnerFqns) {
        if (ownerTd == null || targetSimpleName == null || originCu == null) {
            return null;
        }
        String originPkg = getPackageName(originCu);
        String ownerFqn = buildTypeFqn(ownerTd, originPkg);
        if (!visitedOwnerFqns.add(ownerFqn)) {
            return null;
        }

        List<ClassOrInterfaceType> directParents = new ArrayList<>();
        if (ownerTd instanceof ClassOrInterfaceDeclaration cid) {
            directParents.addAll(cid.getExtendedTypes());
            directParents.addAll(cid.getImplementedTypes());
        } else if (ownerTd instanceof RecordDeclaration rd) {
            directParents.addAll(rd.getImplementedTypes());
        } else if (ownerTd instanceof EnumDeclaration ed) {
            directParents.addAll(ed.getImplementedTypes());
        }

        for (ClassOrInterfaceType parentRef : directParents) {
            List<String> parentSegs = extractRawTypeSegments(parentRef);
            if (parentSegs.isEmpty()) {
                continue;
            }
            // Start parent lookup from ownerTd's parent scope without re-entering inheritance lookup on ownerTd
            Node parentLookupContext = ownerTd.getParentNode().orElse(originCu);
            ResolvedOwnerType anc = resolveOwnerTypeDeclaration(parentSegs, parentLookupContext, originCu, false);
            if (anc == null || anc.typeDecl() == null) {
                continue;
            }
            TypeDeclaration<?> memberMatch = findDirectMemberType(anc.typeDecl(), targetSimpleName);
            if (memberMatch != null && isInheritedTypeAccessible(anc.typeDecl(), anc.packageName(), memberMatch, originPkg)) {
                return new ResolvedOwnerType(memberMatch, anc.cu(), anc.packageName());
            }
            ResolvedOwnerType deeper = resolveInheritedMemberTypeOwner(
                    anc.typeDecl(), targetSimpleName, anc.cu(), visitedOwnerFqns);
            if (deeper != null) {
                TypeDeclaration<?> deeperDeclaringOwner = deeper.typeDecl()
                        .findAncestor(TypeDeclaration.class)
                        .orElse(anc.typeDecl());
                String deeperPackage = deeper.packageName() != null ? deeper.packageName() : anc.packageName();
                if (isInheritedTypeAccessible(deeperDeclaringOwner, deeperPackage, deeper.typeDecl(), originPkg)) {
                    return deeper;
                }
            }
        }
        return null;
    }

    private String resolveQualifiedMemberReference(List<String> segments, Node contextNode, CompilationUnit cu) {
        if (segments == null || segments.size() < 2 || cu == null) {
            return null;
        }
        ResolvedOwnerType resolved = resolveOwnerTypeDeclaration(segments, contextNode, cu);
        if (resolved != null && resolved.typeDecl() != null) {
            return buildTypeFqn(resolved.typeDecl(), resolved.packageName());
        }
        return null;
    }

    private static boolean isInheritedTypeAccessible(TypeDeclaration<?> declaringOwner,
                                                     String ownerPackage,
                                                     TypeDeclaration<?> memberType,
                                                     String accessorPackage) {
        if (memberType == null) {
            return false;
        }
        if (memberType.isPrivate()) {
            return false;
        }
        if (declaringOwner instanceof ClassOrInterfaceDeclaration cid && cid.isInterface()) {
            return true;
        }
        if (memberType.isPublic() || memberType.isProtected()) {
            return true;
        }
        String normOwner = ownerPackage != null ? ownerPackage : "";
        String normAccessor = accessorPackage != null ? accessorPackage : "";
        return normOwner.equals(normAccessor);
    }

    private static boolean isQualifiedTypeAccessible(ResolvedOwnerType owner,
                                                     TypeDeclaration<?> memberType,
                                                     CompilationUnit accessorCu) {
        if (memberType == null) {
            return false;
        }
        if (memberType.isPublic()) {
            return true;
        }
        if (owner != null && owner.cu() != null && accessorCu != null && sameCompilationUnit(owner.cu(), accessorCu)) {
            return true;
        }
        if (memberType.isPrivate()) {
            return false;
        }
        String ownerPkg = owner != null && owner.packageName() != null ? owner.packageName() : "";
        String accessorPkg = accessorCu != null ? getStaticPackageName(accessorCu) : "";
        return ownerPkg.equals(accessorPkg);
    }

    private static boolean sameCompilationUnit(CompilationUnit a, CompilationUnit b) {
        if (a == b) {
            return true;
        }
        Optional<java.nio.file.Path> pa = a.getStorage().map(s -> s.getPath().toAbsolutePath().normalize());
        Optional<java.nio.file.Path> pb = b.getStorage().map(s -> s.getPath().toAbsolutePath().normalize());
        return pa.isPresent() && pb.isPresent() && pa.get().equals(pb.get());
    }

    private record ResolvedOwnerType(TypeDeclaration<?> typeDecl, CompilationUnit cu, String packageName) {}

    private ResolvedOwnerType resolveOwnerTypeDeclaration(List<String> segments, Node contextNode, CompilationUnit cu) {
        return resolveOwnerTypeDeclaration(segments, contextNode, cu, true);
    }

    private ResolvedOwnerType resolveOwnerTypeDeclaration(List<String> segments,
                                                          Node contextNode,
                                                          CompilationUnit cu,
                                                          boolean allowInheritedLookup) {
        if (segments == null || segments.isEmpty() || cu == null) {
            return null;
        }
        String first = segments.get(0);
        String pkg = getPackageName(cu);

        // 1. Check lexically enclosing types (direct members, optional accessible inherited members, or enclosing type itself)
        ResolvedOwnerType resolvedHead = null;
        Node cursor = contextNode;
        while (cursor != null && resolvedHead == null) {
            if (cursor instanceof TypeDeclaration<?> ownerTd) {
                TypeDeclaration<?> direct = findDirectMemberType(ownerTd, first);
                if (direct != null) {
                    resolvedHead = new ResolvedOwnerType(direct, cu, pkg);
                    break;
                }
                if (allowInheritedLookup) {
                    ResolvedOwnerType inherited = resolveInheritedMemberTypeOwner(ownerTd, first, cu, new HashSet<>());
                    if (inherited != null) {
                        resolvedHead = inherited;
                        break;
                    }
                }
                if (ownerTd.getNameAsString().equals(first)) {
                    resolvedHead = new ResolvedOwnerType(ownerTd, cu, pkg);
                    break;
                }
            }
            cursor = cursor.getParentNode().orElse(null);
        }
        if (resolvedHead == null) {
            for (TypeDeclaration<?> top : cu.getTypes()) {
                if (top.getNameAsString().equals(first)) {
                    resolvedHead = new ResolvedOwnerType(top, cu, pkg);
                    break;
                }
            }
        }
        if (resolvedHead != null) {
            ResolvedOwnerType step = resolveQualifiedChain(resolvedHead, segments.subList(1, segments.size()), cu);
            if (step != null) {
                return step;
            }
        }

        // 2. Qualify FQN via imports or same-package name
        String candidateFqn = null;
        for (ImportDeclaration imp : cu.getImports()) {
            if (!imp.isAsterisk() && !imp.isStatic()) {
                String impName = imp.getNameAsString();
                int lastDot = impName.lastIndexOf('.');
                String simple = lastDot >= 0 ? impName.substring(lastDot + 1) : impName;
                if (simple.equals(first)) {
                    String tail = segments.size() > 1 ? "." + String.join(".", segments.subList(1, segments.size())) : "";
                    candidateFqn = impName + tail;
                    break;
                }
            }
        }
        if (candidateFqn == null) {
            if (segments.size() >= 2 && Character.isLowerCase(first.charAt(0))) {
                candidateFqn = String.join(".", segments);
            } else if (!pkg.isBlank()) {
                candidateFqn = pkg + "." + String.join(".", segments);
            } else {
                candidateFqn = String.join(".", segments);
            }
        }

        CompilationUnit targetCu = loadCuForTypeFqn(cu, candidateFqn);
        if (targetCu != null) {
            String targetPkg = getPackageName(targetCu);
            String remainder = candidateFqn;
            if (!targetPkg.isBlank() && candidateFqn.startsWith(targetPkg + ".")) {
                remainder = candidateFqn.substring(targetPkg.length() + 1);
            }
            List<String> relSegs = List.of(remainder.split("\\."));
            ResolvedOwnerType found = resolveTypeInCuChain(targetCu, targetPkg, relSegs, cu);
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    private ResolvedOwnerType resolveTypeInCuChain(CompilationUnit targetCu,
                                                   String targetPkg,
                                                   List<String> segments,
                                                   CompilationUnit accessorCu) {
        if (targetCu == null || segments == null || segments.isEmpty()) {
            return null;
        }
        TypeDeclaration<?> topMatch = null;
        for (TypeDeclaration<?> top : targetCu.getTypes()) {
            if (top.getNameAsString().equals(segments.get(0))) {
                topMatch = top;
                break;
            }
        }
        if (topMatch == null) {
            return null;
        }
        ResolvedOwnerType head = new ResolvedOwnerType(topMatch, targetCu, targetPkg);
        if (!sameCompilationUnit(targetCu, accessorCu) && !isQualifiedTypeAccessible(head, topMatch, accessorCu)) {
            return null;
        }
        return resolveQualifiedChain(head, segments.subList(1, segments.size()), accessorCu);
    }

    private ResolvedOwnerType resolveQualifiedChain(ResolvedOwnerType current,
                                                    List<String> tailSegments,
                                                    CompilationUnit accessorCu) {
        ResolvedOwnerType cursor = current;
        for (String seg : tailSegments) {
            if (cursor == null || cursor.typeDecl() == null) {
                return null;
            }
            TypeDeclaration<?> direct = findDirectMemberType(cursor.typeDecl(), seg);
            if (direct != null) {
                if (!isQualifiedTypeAccessible(cursor, direct, accessorCu)) {
                    return null;
                }
                cursor = new ResolvedOwnerType(direct, cursor.cu(), cursor.packageName());
                continue;
            }
            ResolvedOwnerType inherited = resolveInheritedMemberTypeOwner(
                    cursor.typeDecl(), seg, cursor.cu(), new HashSet<>());
            if (inherited == null) {
                return null;
            }
            cursor = inherited;
        }
        return cursor;
    }

    private static TypeDeclaration<?> findTypeInCuBySegments(CompilationUnit cu, List<String> segments) {
        if (cu == null || segments == null || segments.isEmpty()) {
            return null;
        }
        TypeDeclaration<?> current = null;
        for (TypeDeclaration<?> top : cu.getTypes()) {
            if (top.getNameAsString().equals(segments.get(0))) {
                current = top;
                break;
            }
        }
        for (int i = 1; i < segments.size() && current != null; i++) {
            current = findDirectMemberType(current, segments.get(i));
        }
        return current;
    }

    private static boolean hasSamePackageTypeDeclaration(String simpleName, String pkg, CompilationUnit cu) {
        if (simpleName == null || simpleName.isBlank() || pkg == null || cu == null) {
            return false;
        }
        Optional<java.nio.file.Path> dirOpt = cu.getStorage().map(s -> s.getDirectory());
        if (dirOpt.isEmpty()) {
            return false;
        }
        java.nio.file.Path packageDir = dirOpt.get().toAbsolutePath().normalize();
        String normPkg = pkg.trim();
        Set<String> topTypes = getOrBuildPackageTopLevelTypes(packageDir, normPkg);
        return topTypes.contains(simpleName);
    }

    private static Set<String> getOrBuildPackageTopLevelTypes(java.nio.file.Path packageDir, String normPkg) {
        try {
            long dirMtime = java.nio.file.Files.getLastModifiedTime(packageDir).toMillis();
            PackageDirKey key = new PackageDirKey(packageDir, normPkg);
            CachedPackageTypes cached = PACKAGE_TOP_LEVEL_TYPES_CACHE.get(key);
            if (cached != null && cached.dirLastModifiedMillis() == dirMtime) {
                return cached.typeNames();
            }
            Set<String> discovered = new HashSet<>();
            try (var stream = java.nio.file.Files.list(packageDir)) {
                for (java.nio.file.Path candidate : (Iterable<java.nio.file.Path>) stream::iterator) {
                    if (!java.nio.file.Files.isRegularFile(candidate)
                            || !candidate.getFileName().toString().endsWith(".java")) {
                        continue;
                    }
                    CompilationUnit parsed = parseCachedCu(candidate);
                    if (parsed != null && normPkg.equals(getStaticPackageName(parsed))) {
                        for (TypeDeclaration<?> td : parsed.getTypes()) {
                            discovered.add(td.getNameAsString());
                        }
                    }
                }
            }
            Set<String> frozen = java.util.Collections.unmodifiableSet(discovered);
            PACKAGE_TOP_LEVEL_TYPES_CACHE.put(key, new CachedPackageTypes(dirMtime, frozen));
            return frozen;
        } catch (Exception ignored) {
            return Set.of();
        }
    }

    private static CompilationUnit loadCuForTypeFqn(CompilationUnit originCu, String fqn) {
        if (originCu == null || fqn == null || fqn.isBlank()) {
            return null;
        }
        Optional<java.nio.file.Path> dirOpt = originCu.getStorage().map(s -> s.getDirectory());
        if (dirOpt.isEmpty()) {
            return null;
        }
        java.nio.file.Path sourceRoot = deriveSourceRoot(dirOpt.get(), getStaticPackageName(originCu));
        if (sourceRoot == null) {
            return null;
        }
        // Walk from longest FQN prefix down to resolve top-level or nested type files
        String candidate = fqn;
        while (!candidate.isBlank()) {
            java.nio.file.Path javaFile = sourceRoot.resolve(candidate.replace('.', '/') + ".java");
            if (java.nio.file.Files.isRegularFile(javaFile)) {
                return parseCachedCu(javaFile);
            }
            int lastDot = candidate.lastIndexOf('.');
            if (lastDot <= 0) {
                break;
            }
            candidate = candidate.substring(0, lastDot);
        }
        return null;
    }

    private static java.nio.file.Path deriveSourceRoot(java.nio.file.Path packageDir, String packageName) {
        if (packageDir == null) {
            return null;
        }
        if (packageName == null || packageName.isBlank()) {
            return packageDir;
        }
        String[] parts = packageName.split("\\.");
        java.nio.file.Path cur = packageDir.toAbsolutePath().normalize();
        for (int i = parts.length - 1; i >= 0; i--) {
            if (cur == null || cur.getFileName() == null || !parts[i].equals(cur.getFileName().toString())) {
                return packageDir;
            }
            cur = cur.getParent();
        }
        return cur;
    }

    private static String getStaticPackageName(CompilationUnit cu) {
        return cu.getPackageDeclaration().map(pd -> pd.getNameAsString()).orElse("");
    }

    private static CompilationUnit parseCachedCu(java.nio.file.Path file) {
        try {
            java.nio.file.Path norm = file.toAbsolutePath().normalize();
            long mtime = java.nio.file.Files.getLastModifiedTime(norm).toMillis();
            CachedParsedCu cached = PARSED_CU_CACHE.get(norm);
            if (cached != null && cached.lastModifiedMillis() == mtime) {
                CompilationUnit hit = cached.cuRef() != null ? cached.cuRef().get() : null;
                if (hit != null) {
                    return hit;
                }
                PARSED_CU_CACHE.remove(norm, cached);
            }
            synchronized (TYPE_LOOKUP_PARSER) {
                cached = PARSED_CU_CACHE.get(norm);
                if (cached != null && cached.lastModifiedMillis() == mtime) {
                    CompilationUnit hit = cached.cuRef() != null ? cached.cuRef().get() : null;
                    if (hit != null) {
                        return hit;
                    }
                    PARSED_CU_CACHE.remove(norm, cached);
                }
                var res = TYPE_LOOKUP_PARSER.parse(norm);
                if (res.isSuccessful() && res.getResult().isPresent()) {
                    CompilationUnit parsed = res.getResult().get();
                    PARSED_CU_CACHE.put(norm, new CachedParsedCu(mtime, new SoftReference<>(parsed)));
                    return parsed;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static TypeDeclaration<?> findDirectMemberType(TypeDeclaration<?> owner, String name) {
        for (BodyDeclaration<?> member : owner.getMembers()) {
            if (member instanceof TypeDeclaration<?> td && td.getNameAsString().equals(name)) {
                return td;
            }
        }
        return null;
    }

    private static String buildTypeFqn(TypeDeclaration<?> type, String packageName) {
        List<String> chain = new ArrayList<>();
        chain.add(type.getNameAsString());
        Node current = type.getParentNode().orElse(null);
        while (current != null) {
            if (current instanceof TypeDeclaration<?> parentType) {
                chain.add(0, parentType.getNameAsString());
            }
            current = current.getParentNode().orElse(null);
        }
        String joined = String.join(".", chain);
        return (packageName == null || packageName.isBlank()) ? joined : packageName + "." + joined;
    }

    private static boolean isJavaLangClass(List<String> segments) {
        if (segments.isEmpty()) {
            return false;
        }
        String binaryTail = String.join("$", segments);
        try {
            Class<?> cls = Class.forName("java.lang." + binaryTail, false, Object.class.getClassLoader());
            return !cls.isSynthetic();
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }

    // ── Chunk population ──────────────────────────────────────

    /**
     * Populates common metadata fields on a CodeChunk from the given
     * AST node and CompilationUnit.
     *
     * <p>This method sets everything EXCEPT {@code content} and
     * hierarchy-specific fields (parentChunkId, fragmentIndex, etc.).
     * Those are set by the caller based on the chunking strategy.
     */
    public void populateCommonMetadata(CodeChunk chunk,
                                       Node node,
                                       CompilationUnit cu) {
        populateCommonMetadata(chunk, node, cu, null);
    }

    public void populateCommonMetadata(CodeChunk chunk,
                                       Node node,
                                       CompilationUnit cu,
                                       java.nio.file.Path checkoutRoot) {

        chunk.setPackageName(getPackageName(cu));
        chunk.setImports(getImports(cu));
        if (chunk.getFilePath() == null || chunk.getFilePath().isBlank()) {
            chunk.setFilePath(getFilePath(cu, checkoutRoot));
        }

        if (node instanceof TypeDeclaration<?> type) {

            chunk.setClassName(type.getNameAsString());
            chunk.setElementName(type.getNameAsString());

        } else {

            chunk.setClassName(getEnclosingClassName(node));

            if (node instanceof MethodDeclaration method) {

                chunk.setElementName(method.getNameAsString());
                chunk.setSignature(getMethodSignature(method));
                chunk.setIdentityKey(getMethodIdentityKey(method));

            } else if (node instanceof ConstructorDeclaration constructor) {

                chunk.setElementName(constructor.getNameAsString());
                chunk.setSignature(getConstructorSignature(constructor));
                chunk.setIdentityKey(getConstructorIdentityKey(constructor));

            } else if (node instanceof CompactConstructorDeclaration compactCtor) {

                String idKey = getCompactConstructorIdentityKey(compactCtor);
                chunk.setElementName(compactCtor.getNameAsString());
                chunk.setSignature(idKey);
                chunk.setIdentityKey(idKey);

            } else if (node instanceof FieldDeclaration field) {

                chunk.setElementName(getFieldName(field));
                chunk.setSignature(getFieldDeclaration(field));

            } else if (node instanceof EnumDeclaration enumDecl) {

                chunk.setElementName(enumDecl.getNameAsString());

            } else if (node instanceof RecordDeclaration recordDecl) {

                chunk.setElementName(recordDecl.getNameAsString());
            }
        }

        if (node instanceof BodyDeclaration<?> body) {
            chunk.setAnnotations(getAnnotations(body));
            chunk.setJavadoc(getJavadoc(body));
        } else {
            chunk.setAnnotations(List.of());
        }

        chunk.setModifiers(getModifiers(node));
        chunk.setStartLine(getStartLine(node));
        chunk.setEndLine(getEndLine(node));
        chunk.setLanguage("Java");

        // NOTE: content is NOT set here — callers provide it.
    }
}