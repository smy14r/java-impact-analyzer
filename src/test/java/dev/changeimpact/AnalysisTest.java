package dev.changeimpact;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AnalysisTest {
    @TempDir
    Path project;
    Configuration configuration;
    final SourceAnalyzer analyzer = new SourceAnalyzer();

    @BeforeEach
    void setup() throws IOException {
        Files.createDirectories(project.resolve("src"));
        configuration = new Configuration(project, List.of("src"), List.of());
    }

    Path source(String name, String text) throws IOException {
        Path path = project.resolve("src/" + name + ".java");
        Files.createDirectories(path.getParent());
        Files.writeString(path, text);
        return path;
    }

    Model.Analysis full() throws IOException {
        return analyzer.analyze(configuration, null);
    }

    Set<String> relationships(Model.Snapshot snapshot) {
        Set<String> relationships = new TreeSet<>();
        snapshot.edges().forEach(edge -> relationships.add(edge.from() + "->" + edge.to()));
        return relationships;
    }

    @Test
    void resolvesSourceReferencesInsteadOfUnusedImports() throws IOException {
        source("p/A", "package p; public class A {}");
        source("p/Unused", "package p; public class Unused {}");
        source("q/B", "package q; import p.*; import p.Unused; public class B { A field; }");
        source("p/C", "package p; class C extends A { q.B method(A value) { return null; } }");
        Model.Snapshot snapshot = full().snapshot();
        assertTrue(snapshot.complete(), snapshot.diagnostics().toString());
        assertEquals(Set.of("q.B->p.A", "p.C->p.A", "p.C->q.B"), relationships(snapshot));
        assertTrue(snapshot.edges().stream().allMatch(edge -> edge.line() > 0));
    }

    @Test
    void resolvesStaticMembersNestedTypesAnnotationsAndGenerics() throws IOException {
        source("p/A", """
                package p;
                public class A {
                    public static final int VALUE = 3;
                    public static class Nested {}
                    public static int value() { return VALUE; }
                }
                """);
        source("p/Marker", "package p; public @interface Marker {}");
        source("q/B", """
                package q;
                import static p.A.VALUE;
                import static p.A.value;
                import p.A.Nested;
                @p.Marker public class B {
                    java.util.List<Nested> items;
                    int method() { return VALUE + value(); }
                    class Inner { p.A dependency; }
                }
                """);
        Model.Snapshot snapshot = full().snapshot();
        assertTrue(snapshot.complete(), snapshot.diagnostics().toString());
        assertEquals(Set.of("q.B->p.A", "q.B->p.Marker"), relationships(snapshot));
        assertEquals(Set.of("p.A", "p.Marker", "q.B"), snapshot.types().keySet());
        assertTrue(snapshot.edges().stream().anyMatch(edge -> edge.kind().equals("FIELD")));
    }

    @Test
    void resolvesInheritedMemberDeclaringTypeAndInferredReturnTypes() throws IOException {
        source("p/Base", "package p; public class Base { public static Target make() { return null; } }");
        source("p/Child", "package p; public class Child extends Base {}");
        source("p/Target", "package p; public class Target {}");
        source("p/Client", "package p; class Client { Object run() { var x = Child.make(); return x; } }");
        Model.Snapshot snapshot = full().snapshot();
        assertTrue(snapshot.complete(), snapshot.diagnostics().toString());
        assertTrue(relationships(snapshot).containsAll(Set.of("p.Client->p.Base", "p.Client->p.Target",
                "p.Client->p.Child")));
    }

    @Test
    void reportsSyntaxErrorsUnresolvedSymbolsAndDuplicateDeclarations() throws IOException {
        source("p/Bad", "package p; class Bad { Missing value; }");
        source("Broken", "class Broken {");
        source("p/First", "package p; class Duplicate {}");
        source("p/Second", "package p; class Duplicate {}");
        Model.Snapshot snapshot = full().snapshot();
        assertFalse(snapshot.complete());
        assertTrue(snapshot.diagnostics().stream().anyMatch(issue -> issue.code().equals("SYNTAX_ERROR")));
        assertTrue(snapshot.diagnostics().stream().anyMatch(issue -> issue.code().equals("UNRESOLVED_REFERENCE")));
        assertTrue(snapshot.diagnostics().stream().anyMatch(issue -> issue.code().equals("DUPLICATE_TYPE")));
    }

    @Test
    void preservesWildcardAmbiguityButHonorsExplicitAndSamePackageBindings() throws IOException {
        source("p/A", "package p; public class A {}");
        source("q/A", "package q; public class A {}");
        source("r/Ambiguous", "package r; import p.*; import q.*; class Ambiguous { A value; }");
        source("r/Explicit", "package r; import p.A; import p.*; import q.*; class Explicit { A value; }");
        source("p/Local", "package p; import q.*; class Local { A value; }");
        Model.Snapshot snapshot = full().snapshot();
        assertFalse(snapshot.complete());
        assertTrue(snapshot.diagnostics().stream().anyMatch(issue -> issue.code().equals("AMBIGUOUS_REFERENCE")));
        assertFalse(snapshot.edges().stream().anyMatch(edge -> edge.from().equals("r.Ambiguous")));
        assertTrue(relationships(snapshot).containsAll(Set.of("r.Explicit->p.A", "p.Local->p.A")));
    }

    @Test
    void serializesComplexReferenceModelsWithoutLosingLocationsOrResolution() throws IOException {
        resolvesStaticMembersNestedTypesAnnotationsAndGenerics();
        Path cache = project.resolve("cache.json");
        Model.Analysis cold = analyzer.analyze(configuration, cache);
        Model.Analysis warm = analyzer.analyze(configuration, cache);
        assertEquals(cold.snapshot(), warm.snapshot());
        assertEquals(full().snapshot(), warm.snapshot());
        assertEquals(0, warm.statistics().filesParsed());
        assertTrue(warm.snapshot().edges().stream().allMatch(edge -> edge.line() > 0));
    }

    @Test
    void reportsUnsupportedDynamicAndModuleConstructs() throws IOException {
        source("p/R", "package p; public record R(int value) {}");
        source("p/Dynamic", """
                package p; class Dynamic {
                    Class<?> find() throws Exception { return Class.forName("p.R"); }
                }
                """);
        source("module-info", "module demo {}");
        Model.Snapshot snapshot = full().snapshot();
        assertFalse(snapshot.complete());
        assertTrue(snapshot.diagnostics().stream().anyMatch(issue -> issue.code().equals("UNSUPPORTED_RECORD")));
        assertTrue(snapshot.diagnostics().stream().anyMatch(issue -> issue.code().equals("UNSUPPORTED_REFLECTION")));
        assertTrue(snapshot.diagnostics().stream().anyMatch(issue -> issue.code().equals("UNSUPPORTED_JPMS")));
    }

    @Test
    void acceptsDocumentationOnlyPackageInfoButReportsPackageAnnotations() throws IOException {
        source("p/package-info", "/** Package documentation. */ package p;");
        source("p/A", "package p; class A {}");
        assertTrue(full().snapshot().complete());
        source("p/package-info", "@Deprecated package p;");
        Model.Snapshot annotated = full().snapshot();
        assertFalse(annotated.complete());
        assertTrue(annotated.diagnostics().stream()
                .anyMatch(issue -> issue.code().equals("UNSUPPORTED_PACKAGE_INFO")));
    }

    @Test
    void attributesMultipleTopLevelAndNestedTypeDependenciesCorrectly() throws IOException {
        source("p/Types", "package p; class One { class Nested { Two value; } } class Two {}");
        Model.Snapshot snapshot = full().snapshot();
        assertTrue(snapshot.complete(), snapshot.diagnostics().toString());
        assertEquals(Set.of("p.One", "p.Two"), snapshot.types().keySet());
        assertEquals(Set.of("p.One->p.Two"), relationships(snapshot));
    }

    @Test
    void reusesSerializedModelsAndDetectsEditsWithUnchangedModificationTime() throws IOException {
        Path edited = source("p/A", "package p; class A {}");
        source("p/B", "package p; class B { A value; }");
        Path cache = project.resolve("cache.json");
        Model.Analysis cold = analyzer.analyze(configuration, cache);
        assertEquals(2, cold.statistics().filesParsed());
        Model.Analysis warm = analyzer.analyze(configuration, cache);
        assertEquals(cold.snapshot(), warm.snapshot());
        assertEquals(0, warm.statistics().filesParsed());
        assertEquals(2, warm.statistics().cacheHits());
        FileTime time = Files.getLastModifiedTime(edited);
        Files.writeString(edited, "package p; class A { int change; }");
        Files.setLastModifiedTime(edited, time);
        Model.Analysis incremental = analyzer.analyze(configuration, cache);
        assertEquals(1, incremental.statistics().filesParsed());
        assertEquals(1, incremental.statistics().cacheHits());
        assertEquals(full().snapshot(), incremental.snapshot());
        assertNotEquals(cold.snapshot().id(), incremental.snapshot().id());
    }

    @Test
    void leavesCompatibleUnchangedCachesUntouchedButPublishesSourceEdits() throws IOException {
        source("A", "class A {}");
        Path cache = project.resolve("cache.json");
        Model.Analysis initial = analyzer.analyze(configuration, cache);
        FileTime sentinel = FileTime.fromMillis(1234567890000L);
        Files.setLastModifiedTime(cache, sentinel);
        String original = Files.readString(cache);
        Model.Analysis warm = analyzer.analyze(configuration, cache);
        assertEquals(initial.snapshot(), warm.snapshot());
        assertEquals(sentinel, Files.getLastModifiedTime(cache));
        assertEquals(original, Files.readString(cache));
        source("A", "class A { int change; }");
        Model.Analysis changed = analyzer.analyze(configuration, cache);
        assertEquals(full().snapshot(), changed.snapshot());
        assertNotEquals(sentinel, Files.getLastModifiedTime(cache));
        assertNotEquals(original, Files.readString(cache));
    }

    @Test
    void reResolvesUnchangedFilesAfterTypeAdditionsAndSignatureChanges() throws IOException {
        source("p/Client", "package p; class Client { Object run() { return Factory.make(); } }");
        source("p/Factory", "package p; class Factory { static Target make() { return null; } }");
        Path cache = project.resolve("cache.json");
        assertFalse(analyzer.analyze(configuration, cache).snapshot().complete());
        source("p/Target", "package p; class Target {}");
        Model.Analysis added = analyzer.analyze(configuration, cache);
        assertEquals(full().snapshot(), added.snapshot());
        assertTrue(added.snapshot().complete(), added.snapshot().diagnostics().toString());
        assertTrue(relationships(added.snapshot()).contains("p.Client->p.Target"));
        source("p/Other", "package p; class Other {}");
        source("p/Factory", "package p; class Factory { static Other make() { return null; } }");
        Model.Analysis changed = analyzer.analyze(configuration, cache);
        assertEquals(full().snapshot(), changed.snapshot());
        assertTrue(relationships(changed.snapshot()).contains("p.Client->p.Other"));
        assertFalse(relationships(changed.snapshot()).contains("p.Client->p.Target"));
    }

    @Test
    void preservesParseDiagnosticsAcrossWarmRuns() throws IOException {
        source("Broken", "class Broken {");
        Path cache = project.resolve("cache.json");
        Model.Analysis first = analyzer.analyze(configuration, cache);
        Model.Analysis second = analyzer.analyze(configuration, cache);
        assertEquals(first.snapshot(), second.snapshot());
        assertEquals(0, second.statistics().filesParsed());
        assertEquals(1, second.statistics().cacheHits());
    }

    @Test
    void invalidatesCorruptIncompatibleAndCrossProjectCachesVisibly() throws IOException {
        source("A", "class A {}");
        Path cache = project.resolve("cache.json");
        Files.writeString(cache, "{corrupt");
        Model.Analysis recovered = analyzer.analyze(configuration, cache);
        assertEquals(full().snapshot(), recovered.snapshot());
        assertEquals(1, recovered.statistics().filesParsed());
        assertFalse(recovered.cacheDiagnostics().isEmpty());
        var document = Json.read(cache, ParseCache.Document.class);
        Json.writeAtomic(cache, new ParseCache.Document(999, document.project(), document.fingerprint(), document.entries()));
        assertFalse(analyzer.analyze(configuration, cache).cacheDiagnostics().isEmpty());
        Path another = project.resolve("another");
        Files.createDirectories(another.resolve("src"));
        Files.writeString(another.resolve("src/B.java"), "class B {}");
        Configuration other = new Configuration(another, List.of("src"), List.of());
        Model.Analysis result = analyzer.analyze(other, cache);
        assertEquals(Set.of("B"), result.snapshot().types().keySet());
        assertFalse(result.cacheDiagnostics().isEmpty());
    }

    @Test
    void rejectsEmptySuccessShapedCachedModelsAndRemovesDeletedNodes() throws IOException {
        Path source = source("A", "class A {}");
        source("B", "class B { A value; }");
        Path cache = project.resolve("cache.json");
        analyzer.analyze(configuration, cache);
        ParseCache.Document document = Json.read(cache, ParseCache.Document.class);
        var entries = new java.util.TreeMap<>(document.entries());
        ParseCache.Entry old = entries.get("src/A.java");
        entries.put("src/A.java", new ParseCache.Entry(old.sourceHash(), Configuration.sourceHash(""), "", List.of()));
        Json.writeAtomic(cache, new ParseCache.Document(document.version(), document.project(),
                document.fingerprint(), entries));
        Model.Analysis recovered = analyzer.analyze(configuration, cache);
        assertEquals(full().snapshot(), recovered.snapshot());
        assertFalse(recovered.cacheDiagnostics().isEmpty());
        Files.delete(source);
        source("B", "class B {}");
        Model.Analysis deleted = analyzer.analyze(configuration, cache);
        assertEquals(full().snapshot(), deleted.snapshot());
        assertEquals(Set.of("B"), deleted.snapshot().types().keySet());
        assertTrue(deleted.snapshot().edges().isEmpty());
        assertFalse(Json.read(cache, ParseCache.Document.class).entries().containsKey("src/A.java"));
    }

    @Test
    void resolvesExplicitJarsAndInvalidatesCacheWhenTheirContentChanges() throws IOException {
        source("Client", "class Client { Object run() { return api.Library.value(); } }");
        Path dependency = project.resolve("dependency");
        Files.createDirectories(dependency.resolve("api"));
        Path java = dependency.resolve("api/Library.java");
        Path jar = project.resolve("library.jar");
        for (String returnType : List.of("String", "Integer")) {
            Files.writeString(java, "package api; public class Library { public static "
                    + returnType + " value() { return null; } }");
            assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null,
                    "--release", "17", "-d", dependency.toString(), java.toString()));
            try (JarOutputStream output = new JarOutputStream(Files.newOutputStream(jar))) {
                output.putNextEntry(new JarEntry("api/Library.class"));
                output.write(Files.readAllBytes(dependency.resolve("api/Library.class")));
                output.closeEntry();
            }
            Configuration withJar = new Configuration(project, List.of("src"), List.of(jar));
            Model.Analysis result = analyzer.analyze(withJar, project.resolve("cache.json"));
            assertTrue(result.snapshot().complete(), result.snapshot().diagnostics().toString());
            assertEquals(Set.of("Client"), result.snapshot().types().keySet());
            assertTrue(result.snapshot().edges().isEmpty());
            assertEquals(1, result.statistics().filesParsed());
            if (returnType.equals("Integer")) {
                assertFalse(result.cacheDiagnostics().isEmpty());
            }
            assertEquals(analyzer.analyze(withJar, null).snapshot(), result.snapshot());
        }
    }

    @Test
    void rejectsConcurrentCacheWritersWithoutLosingTheExistingCache() throws IOException {
        source("A", "class A {}");
        Path path = project.resolve("cache.json");
        analyzer.analyze(configuration, path);
        String original = Files.readString(path);
        try (ParseCache cache = ParseCache.open(path, configuration, configuration.fingerprint())) {
            assertEquals(List.of(), cache.diagnostics());
            assertThrows(IOException.class, () -> analyzer.analyze(configuration, path));
        }
        assertEquals(original, Files.readString(path));
    }

    @Test
    void rejectsInvalidRootsAndClasspathAndReportsSymlinkedSources() throws IOException {
        assertThrows(IllegalArgumentException.class,
                () -> new Configuration(project, List.of("missing"), List.of()).validate());
        assertThrows(IllegalArgumentException.class,
                () -> new Configuration(project, List.of("src", "src"), List.of()).validate());
        assertThrows(IllegalArgumentException.class,
                () -> new Configuration(project, List.of("src"), List.of(project.resolve("missing.jar"))).validate());
        Path external = project.resolve("external");
        Files.createDirectories(external);
        Files.writeString(external.resolve("A.java"), "class A {}");
        Files.createSymbolicLink(project.resolve("src/linked"), external);
        assertTrue(full().snapshot().diagnostics().stream()
                .anyMatch(issue -> issue.code().equals("UNSUPPORTED_SYMLINK")));
    }
}
