package dev.changeimpact;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ImpactTest {
    @TempDir
    Path project;
    Configuration configuration;
    final SourceAnalyzer analyzer = new SourceAnalyzer();
    final ImpactAnalysis impact = new ImpactAnalysis();

    @BeforeEach
    void setup() throws IOException {
        Files.createDirectories(project.resolve("src"));
        Files.createDirectories(project.resolve("tests"));
        configuration = new Configuration(project, List.of("src"), List.of());
    }

    Path source(String name, String text) throws IOException {
        Path path = project.resolve("src/" + name + ".java");
        Files.writeString(path, text);
        return path;
    }

    Model.Snapshot snapshot() throws IOException {
        return analyzer.analyze(configuration, null).snapshot();
    }

    Model.Mapping mapping(String... types) throws IOException {
        Files.writeString(project.resolve("tests/RegressionTest.java"), "class RegressionTest {}");
        return new Model.Mapping(1, "mvn test",
                List.of(new Model.TestMapping("RegressionTest", "tests/RegressionTest.java", List.of(types))));
    }

    @Test
    void followsReversePathsThroughCyclesWithoutAffectingIndependentTypes() throws IOException {
        source("A", "class A { B value; }");
        source("B", "class B { C value; }");
        source("C", "class C { A value; }");
        source("Independent", "class Independent {}");
        Model.Snapshot old = snapshot();
        source("C", "class C { A value; int changed; }");
        Model.Impact report = impact.compare(old, snapshot());
        assertEquals(List.of("A", "B", "C"), report.affected());
        assertEquals(List.of("A", "B", "C"), report.explanations().stream()
                .filter(explanation -> explanation.type().equals("A")).findFirst().orElseThrow().dependencyPath());
        assertEquals(List.of("C"), report.changes().stream().map(Model.Change::type).toList());
        assertTrue(report.complete());
    }

    @Test
    void retainsDeletedTypesAndRemovedEdgesUsingBothSnapshots() throws IOException {
        Path removed = source("Utility", "class Utility {}");
        source("Client", "class Client { Utility value; }");
        Model.Snapshot old = snapshot();
        Files.delete(removed);
        source("Client", "class Client {}");
        Model.Impact report = impact.compare(old, snapshot());
        assertEquals(List.of("Client", "Utility"), report.affected());
        Model.Change deletion = report.changes().stream().filter(change -> change.type().equals("Utility"))
                .findFirst().orElseThrow();
        assertEquals("DELETED", deletion.kind());
        assertEquals("src/Utility.java", deletion.oldPath());
        assertEquals("conservative-old-new-union", report.graphPolicy());
        source("Utility", "class Utility {}");
        Model.Impact addition = impact.compare(old, snapshot());
        assertEquals(List.of("Client"), addition.affected());
        assertTrue(addition.explanations().stream().allMatch(explanation -> explanation.dependencyPath().size() == 1));
    }

    @Test
    void treatsRenamesAsDeletionAndAdditionAndChangesAllTypesInEditedFiles() throws IOException {
        Path file = source("Multiple", "class A {} class B { A value; }");
        Model.Snapshot old = snapshot();
        Files.move(file, project.resolve("src/Renamed.java"));
        Model.Impact renamed = impact.compare(old, snapshot());
        assertEquals(4, renamed.changes().size());
        assertEquals(Set.of("ADDED", "DELETED"),
                new TreeSet<>(renamed.changes().stream().map(Model.Change::kind).toList()));
        Model.Snapshot beforeEdit = snapshot();
        source("Renamed", "class A { int change; } class B { A value; }");
        assertEquals(List.of("A", "B"), impact.compare(beforeEdit, snapshot()).affected());
    }

    @Test
    void mapsTestsAndFallsBackForUnmappedOrUnresolvedImpact() throws IOException {
        source("A", "class A {}");
        source("B", "class B { A value; }");
        Model.Snapshot old = snapshot();
        source("A", "class A { int change; }");
        Model.Impact report = impact.compare(old, snapshot());
        Model.Selection complete = new TestSelector().select(report, mapping("A", "B"), configuration);
        assertFalse(complete.uncertain());
        assertFalse(complete.recommendFullSuite());
        assertEquals(1, complete.selectedTests().size());
        assertEquals(List.of("A", "B"), complete.selectedTests().get(0).mappedTypes());
        Model.Selection partial = new TestSelector().select(report, mapping("B"), configuration);
        assertTrue(partial.uncertain());
        assertTrue(partial.recommendFullSuite());
        assertEquals(List.of("A"), partial.unmappedTypes());
        source("A", "class A { Missing change; }");
        Model.Impact unresolved = impact.compare(old, snapshot());
        assertTrue(new TestSelector().select(unresolved, mapping("A", "B"), configuration).recommendFullSuite());
    }

    @Test
    void validatesMappingsAndRejectsStaleOrMalformedReports() throws IOException {
        source("A", "class A {}");
        Model.Snapshot old = snapshot();
        source("A", "class A { int change; }");
        Model.Impact report = impact.compare(old, snapshot());
        assertThrows(IllegalArgumentException.class,
                () -> new TestSelector().select(report, mapping("Missing"), configuration));
        Model.Mapping invalid = new Model.Mapping(1, "mvn test",
                List.of(new Model.TestMapping("Test", "../outside.java", List.of("A"))));
        assertThrows(IllegalArgumentException.class,
                () -> new TestSelector().select(report, invalid, configuration));
        Model.Mapping valid = mapping("A");
        source("A", "class A { int newerChange; }");
        assertThrows(IllegalArgumentException.class,
                () -> new TestSelector().select(report, valid, configuration));
        Model.Impact malformed = new Model.Impact(1, old.id(), report.newSnapshot(),
                report.configurationFingerprint(), report.graphPolicy(), report.changes(),
                List.of("Unexplained"), report.explanations(), report.diagnostics(), report.complete());
        assertThrows(IllegalArgumentException.class, () -> TestSelector.validateImpact(malformed));
    }

    @Test
    void configurationChangesInvalidateTheWholeSourceInventory() throws IOException {
        source("A", "class A {}");
        source("B", "class B {}");
        Model.Snapshot old = snapshot();
        Files.createDirectories(project.resolve("other"));
        Configuration changed = new Configuration(project, List.of("src", "other"), List.of());
        Model.Impact report = impact.compare(old, analyzer.analyze(changed, null).snapshot());
        assertEquals(List.of("A", "B"), report.affected());
        assertTrue(report.changes().stream().allMatch(change -> change.kind().equals("CONFIGURATION_CHANGED")));
    }

    @Test
    void seededEditSequencesMatchExpectedGraphsFullImpactAndTestSelection() throws IOException {
        int count = 12;
        for (int index = 0; index < count; index++) {
            source("Type" + index, "class Type" + index + " {}");
        }
        String[] allTypes = java.util.stream.IntStream.range(0, count).mapToObj(index -> "Type" + index)
                .toArray(String[]::new);
        Model.Mapping mapping = mapping(allTypes);
        Path cache = project.resolve("cache.json");
        Random random = new Random(7183);
        int[] dependencies = new int[count];
        java.util.Arrays.fill(dependencies, -1);
        Model.Snapshot old = analyzer.analyze(configuration, cache).snapshot();
        for (int edit = 0; edit < 35; edit++) {
            int changed = random.nextInt(count);
            int dependency = random.nextInt(count);
            dependencies[changed] = dependency == changed ? -1 : dependency;
            source("Type" + changed, "class Type" + changed + " { "
                    + (dependencies[changed] < 0 ? "" : "Type" + dependencies[changed] + " value;")
                    + " int revision = " + edit + "; }");
            Model.Analysis incremental = analyzer.analyze(configuration, cache);
            Model.Snapshot full = snapshot();
            assertEquals(full, incremental.snapshot(), "Edit " + edit);
            Set<String> expected = new TreeSet<>();
            for (int index = 0; index < count; index++) {
                if (dependencies[index] >= 0) {
                    expected.add("Type" + index + "->Type" + dependencies[index]);
                }
            }
            Set<String> actual = new TreeSet<>();
            full.edges().forEach(edge -> actual.add(edge.from() + "->" + edge.to()));
            assertEquals(expected, actual, "Independent expected graph at edit " + edit);
            Model.Impact cachedImpact = impact.compare(old, incremental.snapshot());
            Model.Impact fullImpact = impact.compare(old, full);
            assertEquals(fullImpact, cachedImpact);
            assertEquals(new TestSelector().select(fullImpact, mapping, configuration),
                    new TestSelector().select(cachedImpact, mapping, configuration));
            old = full;
        }
    }
}
