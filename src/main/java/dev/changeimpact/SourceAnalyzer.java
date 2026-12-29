package dev.changeimpact;

import com.github.javaparser.JavaParser;
import com.github.javaparser.ParseResult;
import com.github.javaparser.ParserConfiguration;
import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.ast.Node;
import com.github.javaparser.ast.body.RecordDeclaration;
import com.github.javaparser.ast.body.TypeDeclaration;
import com.github.javaparser.ast.expr.AnnotationExpr;
import com.github.javaparser.ast.expr.Expression;
import com.github.javaparser.ast.expr.FieldAccessExpr;
import com.github.javaparser.ast.expr.MethodCallExpr;
import com.github.javaparser.ast.expr.MethodReferenceExpr;
import com.github.javaparser.ast.expr.NameExpr;
import com.github.javaparser.ast.expr.ObjectCreationExpr;
import com.github.javaparser.ast.stmt.ExplicitConstructorInvocationStmt;
import com.github.javaparser.ast.type.ClassOrInterfaceType;
import com.github.javaparser.resolution.UnsolvedSymbolException;
import com.github.javaparser.resolution.MethodAmbiguityException;
import com.github.javaparser.resolution.declarations.ResolvedFieldDeclaration;
import com.github.javaparser.resolution.declarations.ResolvedValueDeclaration;
import com.github.javaparser.resolution.types.ResolvedType;
import com.github.javaparser.serialization.JavaParserJsonDeserializer;
import com.github.javaparser.serialization.JavaParserJsonSerializer;
import com.github.javaparser.symbolsolver.JavaSymbolSolver;
import com.github.javaparser.symbolsolver.javaparsermodel.JavaParserFactory;
import com.github.javaparser.symbolsolver.resolution.typesolvers.CombinedTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.JarTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.MemoryTypeSolver;
import com.github.javaparser.symbolsolver.resolution.typesolvers.ReflectionTypeSolver;
import jakarta.json.JsonException;
import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

public final class SourceAnalyzer {
    static final Comparator<Model.Edge> EDGE_ORDER = Comparator.comparing(Model.Edge::from)
            .thenComparing(Model.Edge::to).thenComparing(Model.Edge::path)
            .thenComparingInt(Model.Edge::line).thenComparing(Model.Edge::kind);
    static final Comparator<Model.Diagnostic> DIAGNOSTIC_ORDER = Comparator.comparing(Model.Diagnostic::path)
            .thenComparingInt(Model.Diagnostic::line).thenComparing(Model.Diagnostic::code)
            .thenComparing(Model.Diagnostic::message);

    public Model.Analysis analyze(Configuration configuration, Path cachePath) throws IOException {
        long start = System.nanoTime();
        Map<String, Double> phases = new TreeMap<>();
        configuration.validate();
        String fingerprint = configuration.fingerprint();
        recordTime(phases, "configuration", start);
        if (cachePath == null) {
            return run(configuration, fingerprint, null, start, phases);
        }
        long cacheStart = System.nanoTime();
        try (ParseCache cache = ParseCache.open(cachePath, configuration, fingerprint)) {
            recordTime(phases, "cacheRead", cacheStart);
            return run(configuration, fingerprint, cache, start, phases);
        }
    }

    private Model.Analysis run(Configuration configuration, String fingerprint,
                               ParseCache cache, long start, Map<String, Double> phases) throws IOException {
        long discoveryStart = System.nanoTime();
        Map<String, CompilationUnit> units = new TreeMap<>();
        Map<String, Model.SourceFile> files = new TreeMap<>();
        Map<String, ParseCache.Entry> current = new TreeMap<>();
        List<Model.Diagnostic> diagnostics = new ArrayList<>();
        int parsed = 0;
        int hits = 0;
        JavaParser parser = new JavaParser(new ParserConfiguration()
                .setLanguageLevel(ParserConfiguration.LanguageLevel.JAVA_17));
        Set<Path> paths = new TreeSet<>();
        for (String sourceRoot : configuration.sourceRoots()) {
            try (var walk = Files.walk(configuration.project().resolve(sourceRoot))) {
                walk.forEach(path -> {
                    if (Files.isSymbolicLink(path)) {
                        diagnostics.add(new Model.Diagnostic("UNSUPPORTED_SYMLINK",
                                Configuration.relative(configuration.project(), path), 0,
                                "Symbolic-link sources or directories are not analyzed"));
                    } else if (path.toString().endsWith(".java")) {
                        paths.add(path);
                    }
                });
            }
        }
        recordTime(phases, "discovery", discoveryStart);
        for (Path path : paths) {
            String relative = Configuration.relative(configuration.project(), path);
            if (!Files.isRegularFile(path)) {
                continue;
            }
            long hashStart = System.nanoTime();
            String source = Files.readString(path);
            String hash = Configuration.sourceHash(source);
            recordTime(phases, "hashing", hashStart);
            ParseCache.Entry entry = cache == null ? null : cache.get(relative, hash);
            CompilationUnit unit = null;
            if (entry != null) {
                try {
                    long deserializeStart = System.nanoTime();
                    unit = deserialize(entry.ast());
                    recordTime(phases, "astDeserialization", deserializeStart);
                    diagnostics.addAll(entry.diagnostics());
                    hits++;
                } catch (JsonException | IllegalArgumentException | IllegalStateException exception) {
                    cache.diagnostic("Discarded cached source model for " + relative + ": " + exception.getMessage());
                    entry = null;
                }
            }
            if (entry == null) {
                parsed++;
                long parseStart = System.nanoTime();
                ParseResult<CompilationUnit> result = parser.parse(source);
                List<Model.Diagnostic> parseDiagnostics = result.getProblems().stream()
                        .map(problem -> new Model.Diagnostic("SYNTAX_ERROR", relative,
                                problem.getLocation().map(location -> location.getBegin().getRange()
                                        .map(range -> range.begin.line).orElse(0)).orElse(0),
                                problem.getMessage())).toList();
                diagnostics.addAll(parseDiagnostics);
                unit = result.isSuccessful() ? result.getResult().orElseThrow() : null;
                recordTime(phases, "parsing", parseStart);
                long serializeStart = System.nanoTime();
                String ast = unit == null || cache == null ? "" : serialize(unit);
                entry = new ParseCache.Entry(hash, Configuration.sourceHash(ast), ast, parseDiagnostics);
                if (cache != null) {
                    recordTime(phases, "astSerialization", serializeStart);
                }
            }
            if (cache != null) {
                current.put(relative, entry);
            }
            if (unit != null) {
                unit.setStorage(path);
                units.put(relative, unit);
                List<String> declared = unit.getTypes().stream()
                        .map(type -> type.getFullyQualifiedName().orElse(type.getNameAsString())).sorted().toList();
                files.put(relative, new Model.SourceFile(hash, declared));
            } else {
                files.put(relative, new Model.SourceFile(hash, List.of()));
            }
        }
        long inventoryStart = System.nanoTime();
        Map<String, Model.SourceType> types = new TreeMap<>();
        Map<String, TypeDeclaration<?>> declarations = new TreeMap<>();
        Map<String, String> owners = new TreeMap<>();
        Set<String> duplicates = new TreeSet<>();
        for (var item : units.entrySet()) {
            CompilationUnit unit = item.getValue();
            Map<String, String> explicitImports = new TreeMap<>();
            unit.getImports().stream().filter(imported -> !imported.isAsterisk() && !imported.isStatic())
                    .forEach(imported -> {
                        String name = imported.getName().getIdentifier();
                        String previous = explicitImports.putIfAbsent(name, imported.getNameAsString());
                        if (previous != null && !previous.equals(imported.getNameAsString())) {
                            diagnostics.add(new Model.Diagnostic("AMBIGUOUS_IMPORT", item.getKey(), line(imported),
                                    "Conflicting explicit imports for " + name));
                        }
                    });
            if (unit.getModule().isPresent()) {
                diagnostics.add(new Model.Diagnostic("UNSUPPORTED_JPMS", item.getKey(), 1,
                        "JPMS module declarations and module-path resolution are unsupported"));
            }
            if (unit.getPackageDeclaration().map(declaration -> !declaration.getAnnotations().isEmpty())
                    .orElse(false)) {
                diagnostics.add(new Model.Diagnostic("UNSUPPORTED_PACKAGE_INFO", item.getKey(), 1,
                        "Package annotations are outside the source-type dependency subset"));
            }
            for (TypeDeclaration<?> top : unit.getTypes()) {
                String owner = top.getFullyQualifiedName().orElse(top.getNameAsString());
                Model.SourceType previous = types.putIfAbsent(owner,
                        new Model.SourceType(item.getKey(), line(top)));
                if (previous != null) {
                    duplicates.add(owner);
                    diagnostics.add(new Model.Diagnostic("DUPLICATE_TYPE", item.getKey(), line(top),
                            "Duplicate source type " + owner + "; also declared in " + previous.path()));
                }
                top.walk(node -> {
                    if (node instanceof TypeDeclaration<?> declaration) {
                        if (declaration instanceof RecordDeclaration) {
                            diagnostics.add(new Model.Diagnostic("UNSUPPORTED_RECORD", item.getKey(), line(node),
                                    "Record declarations are outside the supported subset"));
                        } else if (declaration.getFullyQualifiedName().isPresent()) {
                            String name = declaration.getFullyQualifiedName().orElseThrow();
                            if (declarations.putIfAbsent(name, declaration) != null) {
                                duplicates.add(name);
                            }
                            owners.putIfAbsent(name, owner);
                        } else {
                            diagnostics.add(new Model.Diagnostic("UNSUPPORTED_LOCAL_TYPE", item.getKey(), line(node),
                                    "Local type declarations are outside the supported subset"));
                        }
                    }
                });
            }
        }
        recordTime(phases, "inventory", inventoryStart);
        long resolutionStart = System.nanoTime();
        MemoryTypeSolver memory = new MemoryTypeSolver();
        CombinedTypeSolver solver = new CombinedTypeSolver();
        solver.add(memory);
        solver.add(new ReflectionTypeSolver(true));
        for (Path jar : configuration.classpath()) {
            solver.add(new JarTypeSolver(jar));
        }
        JavaSymbolSolver symbolSolver = new JavaSymbolSolver(solver);
        units.values().forEach(unit -> unit.setData(Node.SYMBOL_RESOLVER_KEY, symbolSolver));
        for (var declaration : declarations.entrySet()) {
            if (!duplicates.contains(declaration.getKey())) {
                memory.addDeclaration(declaration.getKey(), declaration.getValue().resolve());
            }
        }
        Set<Model.Edge> edges = new TreeSet<>(EDGE_ORDER);
        for (var item : units.entrySet()) {
            for (TypeDeclaration<?> top : item.getValue().getTypes()) {
                String owner = top.getFullyQualifiedName().orElse(top.getNameAsString());
                top.walk(node -> resolve(node, owner, item.getKey(), owners, duplicates, solver, edges, diagnostics));
            }
        }
        recordTime(phases, "resolution", resolutionStart);
        long snapshotStart = System.nanoTime();
        List<Model.Diagnostic> sortedDiagnostics = diagnostics.stream().distinct().sorted(DIAGNOSTIC_ORDER).toList();
        Model.Snapshot snapshot = snapshot(fingerprint, files, types, List.copyOf(edges), sortedDiagnostics);
        recordTime(phases, "snapshot", snapshotStart);
        if (cache != null) {
            long publicationStart = System.nanoTime();
            cache.publish(current);
            recordTime(phases, "cachePublication", publicationStart);
        }
        return new Model.Analysis(snapshot,
                new Model.Statistics(parsed, hits, (System.nanoTime() - start) / 1_000_000, phases),
                cache == null ? List.of() : cache.diagnostics());
    }

    private static void recordTime(Map<String, Double> phases, String phase, long start) {
        phases.merge(phase, (System.nanoTime() - start) / 1_000_000.0, Double::sum);
    }

    private void resolve(Node node, String owner, String path, Map<String, String> owners,
                         Set<String> duplicates, CombinedTypeSolver solver, Set<Model.Edge> edges,
                         List<Model.Diagnostic> diagnostics) {
        try {
            if (node instanceof ClassOrInterfaceType type && !isQualifier(node)) {
                ResolvedType resolved = type.resolve();
                if (!resolved.isReferenceType() || type.getScope().isPresent()
                        || unambiguous(type.getNameAsString(), resolved.asReferenceType().getQualifiedName(),
                                node, owner, path, solver, diagnostics)) {
                    addType(resolved, node, owner, path, "TYPE", owners, duplicates, edges, diagnostics);
                }
            } else if (node instanceof AnnotationExpr annotation) {
                add(annotation.resolve().getQualifiedName(), node, owner, path, "ANNOTATION",
                        owners, duplicates, edges, diagnostics);
            } else if (node instanceof MethodCallExpr call) {
                if (call.getScope().isPresent()) {
                    if (!addScope(call.getScope().orElseThrow(), owner, path, owners, duplicates,
                            solver, edges, diagnostics)) {
                        return;
                    }
                }
                var method = call.resolve();
                String declaring = method.declaringType().getQualifiedName();
                add(declaring, node, owner, path, "METHOD", owners, duplicates, edges, diagnostics);
                addType(call.calculateResolvedType(), node, owner, path, "RETURN_TYPE",
                        owners, duplicates, edges, diagnostics);
                if ((declaring.equals("java.lang.Class") || declaring.equals("java.lang.ClassLoader")
                        || declaring.startsWith("java.lang.reflect."))
                        && !call.getNameAsString().equals("getName")) {
                    diagnostics.add(new Model.Diagnostic("UNSUPPORTED_REFLECTION", path, line(node),
                            "Reflective dependencies are not resolved: " + call));
                }
            } else if (node instanceof MethodReferenceExpr reference) {
                if (!addScope(reference.getScope(), owner, path, owners, duplicates, solver, edges, diagnostics)) {
                    return;
                }
                add(reference.resolve().declaringType().getQualifiedName(), node, owner, path, "METHOD_REFERENCE",
                        owners, duplicates, edges, diagnostics);
            } else if (node instanceof ObjectCreationExpr creation) {
                add(creation.resolve().declaringType().getQualifiedName(), node, owner, path, "CONSTRUCTOR",
                        owners, duplicates, edges, diagnostics);
            } else if (node instanceof ExplicitConstructorInvocationStmt invocation) {
                add(invocation.resolve().declaringType().getQualifiedName(), node, owner, path, "CONSTRUCTOR",
                        owners, duplicates, edges, diagnostics);
            } else if (node instanceof FieldAccessExpr field && !isQualifier(node)) {
                if (!addScope(field.getScope(), owner, path, owners, duplicates, solver, edges, diagnostics)) {
                    return;
                }
                addValue(field.resolve(), node, owner, path, owners, duplicates, edges, diagnostics);
            } else if (node instanceof NameExpr name && !isQualifier(node)) {
                addValue(name.resolve(), node, owner, path, owners, duplicates, edges, diagnostics);
            }
        } catch (UnsolvedSymbolException | MethodAmbiguityException | UnsupportedOperationException
                 | IllegalArgumentException exception) {
            diagnostics.add(new Model.Diagnostic("UNRESOLVED_REFERENCE", path, line(node),
                    "Cannot resolve " + node.getClass().getSimpleName() + " " + node
                            + ": " + exception.getMessage()));
        }
    }

    private boolean addScope(Expression scope, String owner, String path, Map<String, String> owners,
                          Set<String> duplicates, CombinedTypeSolver solver, Set<Model.Edge> edges,
                          List<Model.Diagnostic> diagnostics) {
        if (scope instanceof NameExpr || scope instanceof FieldAccessExpr) {
            var context = JavaParserFactory.getContext(scope, solver);
            if (scope instanceof NameExpr name) {
                var value = context.solveSymbol(name.getNameAsString());
                if (value.isSolved()) {
                    addValue(value.getCorrespondingDeclaration(), scope, owner, path,
                            owners, duplicates, edges, diagnostics);
                    return true;
                }
            }
            var type = context.solveType(scope.toString());
            if (type.isSolved() && type.getCorrespondingDeclaration().isReferenceType()) {
                String qualified = type.getCorrespondingDeclaration().getQualifiedName();
                if (!unambiguous(scope.toString(), qualified, scope, owner, path, solver, diagnostics)) {
                    return false;
                }
                add(qualified, scope, owner, path, "RECEIVER_TYPE", owners, duplicates, edges, diagnostics);
                return true;
            }
        }
        addType(scope.calculateResolvedType(), scope, owner, path, "RECEIVER_TYPE",
                owners, duplicates, edges, diagnostics);
        return true;
    }

    private boolean unambiguous(String name, String resolved, Node node, String owner, String path,
                                CombinedTypeSolver solver, List<Model.Diagnostic> diagnostics) {
        if (name.contains(".") || resolved.equals(owner) || resolved.startsWith(owner + ".")) {
            return true;
        }
        CompilationUnit unit = node.findCompilationUnit().orElseThrow();
        Set<String> explicit = new TreeSet<>();
        unit.getImports().stream().filter(imported -> !imported.isAsterisk() && !imported.isStatic()
                && imported.getName().getIdentifier().equals(name))
                .forEach(imported -> explicit.add(imported.getNameAsString()));
        if (explicit.size() > 1) {
            diagnostics.add(new Model.Diagnostic("AMBIGUOUS_REFERENCE", path, line(node),
                    "Conflicting explicit imports for " + name + ": " + explicit));
            return false;
        }
        String samePackage = unit.getPackageDeclaration().map(declaration -> declaration.getNameAsString() + ".")
                .orElse("") + name;
        if (resolved.equals(samePackage) || !explicit.isEmpty()) {
            return true;
        }
        Set<String> candidates = new TreeSet<>();
        List<String> prefixes = new ArrayList<>(List.of("java.lang"));
        unit.getImports().stream().filter(imported -> imported.isAsterisk())
                .forEach(imported -> prefixes.add(imported.getNameAsString()));
        for (String prefix : prefixes) {
            var reference = solver.tryToSolveType(prefix + "." + name);
            if (reference.isSolved()) {
                candidates.add(reference.getCorrespondingDeclaration().getQualifiedName());
            }
        }
        if (candidates.contains(resolved) && candidates.size() > 1) {
            diagnostics.add(new Model.Diagnostic("AMBIGUOUS_REFERENCE", path, line(node),
                    "Ambiguous wildcard reference " + name + ": " + candidates));
            return false;
        }
        return true;
    }

    private void addValue(ResolvedValueDeclaration value, Node node, String owner, String path,
                          Map<String, String> owners, Set<String> duplicates, Set<Model.Edge> edges,
                          List<Model.Diagnostic> diagnostics) {
        if (value instanceof ResolvedFieldDeclaration field) {
            add(field.declaringType().getQualifiedName(), node, owner, path, "FIELD",
                    owners, duplicates, edges, diagnostics);
        }
        addType(value.getType(), node, owner, path, "VALUE_TYPE", owners, duplicates, edges, diagnostics);
    }

    private void addType(ResolvedType type, Node node, String owner, String path, String kind,
                         Map<String, String> owners, Set<String> duplicates, Set<Model.Edge> edges,
                         List<Model.Diagnostic> diagnostics) {
        if (type.isArray()) {
            addType(type.asArrayType().getComponentType(), node, owner, path, kind,
                    owners, duplicates, edges, diagnostics);
        } else if (type.isReferenceType()) {
            add(type.asReferenceType().getQualifiedName(), node, owner, path, kind,
                    owners, duplicates, edges, diagnostics);
            for (ResolvedType argument : type.asReferenceType().typeParametersValues()) {
                addType(argument, node, owner, path, kind, owners, duplicates, edges, diagnostics);
            }
        } else if (type.isWildcard() && type.asWildcard().isBounded()) {
            addType(type.asWildcard().getBoundedType(), node, owner, path, kind,
                    owners, duplicates, edges, diagnostics);
        }
    }

    private void add(String target, Node node, String owner, String path, String kind,
                     Map<String, String> owners, Set<String> duplicates, Set<Model.Edge> edges,
                     List<Model.Diagnostic> diagnostics) {
        if (duplicates.contains(target)) {
            diagnostics.add(new Model.Diagnostic("AMBIGUOUS_REFERENCE", path, line(node),
                    "Reference targets duplicate source type " + target));
            return;
        }
        String normalized = owners.get(target);
        if (normalized != null && !owner.equals(normalized)) {
            edges.add(new Model.Edge(owner, normalized, path, line(node), kind));
        }
    }

    private boolean isQualifier(Node node) {
        Node parent = node.getParentNode().orElse(null);
        return parent instanceof ClassOrInterfaceType type && type.getScope().orElse(null) == node
                || parent instanceof FieldAccessExpr field && field.getScope() == node
                || parent instanceof MethodCallExpr call && call.getScope().orElse(null) == node
                || parent instanceof MethodReferenceExpr reference && reference.getScope() == node;
    }

    private static int line(Node node) {
        return node.getRange().map(range -> range.begin.line).orElse(0);
    }

    private static String serialize(CompilationUnit unit) {
        StringWriter writer = new StringWriter();
        try (var generator = jakarta.json.Json.createGenerator(writer)) {
            new JavaParserJsonSerializer().serialize(unit, generator);
        }
        return writer.toString();
    }

    private static CompilationUnit deserialize(String ast) {
        if (ast.isEmpty()) {
            return null;
        }
        try (var reader = jakarta.json.Json.createReader(new StringReader(ast))) {
            Node node = new JavaParserJsonDeserializer().deserializeObject(reader);
            if (!(node instanceof CompilationUnit unit)) {
                throw new IllegalArgumentException("Cached model is not a compilation unit");
            }
            return unit;
        }
    }

    static Model.Snapshot snapshot(String fingerprint, Map<String, Model.SourceFile> files,
                                   Map<String, Model.SourceType> types, List<Model.Edge> edges,
                                   List<Model.Diagnostic> diagnostics) throws IOException {
        String id = Json.hashObject(List.of(Model.SCHEMA_VERSION, fingerprint, files, types, edges, diagnostics));
        return new Model.Snapshot(Model.SCHEMA_VERSION, id, fingerprint,
                new TreeMap<>(files), new TreeMap<>(types), edges, diagnostics, diagnostics.isEmpty());
    }

    public static void validateSnapshot(Model.Snapshot snapshot) throws IOException {
        if (snapshot == null || snapshot.schemaVersion() != Model.SCHEMA_VERSION
                || !snapshot.equals(snapshot(snapshot.configurationFingerprint(), snapshot.files(),
                        snapshot.types(), snapshot.edges(), snapshot.diagnostics()))) {
            throw new IllegalArgumentException("Invalid, incompatible, or modified snapshot");
        }
        for (Model.Edge edge : snapshot.edges()) {
            if (!snapshot.types().containsKey(edge.from()) || !snapshot.types().containsKey(edge.to())
                    || !snapshot.files().containsKey(edge.path())) {
                throw new IllegalArgumentException("Snapshot contains an invalid dependency edge");
            }
        }
    }
}
