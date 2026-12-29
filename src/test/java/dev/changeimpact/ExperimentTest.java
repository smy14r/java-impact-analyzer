package dev.changeimpact;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.platform.engine.DiscoverySelector;
import org.junit.platform.engine.discovery.DiscoverySelectors;
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder;
import org.junit.platform.launcher.core.LauncherFactory;
import org.junit.platform.launcher.listeners.SummaryGeneratingListener;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ExperimentTest {
    @TempDir
    Path temporary;

    record Measurement(double elapsedMillis, int filesParsed, int cacheHits) {
    }

    record BenchmarkRun(Measurement full, Measurement incremental, boolean equivalent) {
    }

    record Benchmark(String scenario, List<BenchmarkRun> runs) {
    }

    record Suite(boolean buildFailed, List<String> compilationDiagnostics, long failedTests,
                 long executedTests, double elapsedMillis) {
    }

    record Regression(String scenario, List<String> affected, int recommendedTests, int totalTests,
                      double fractionSelected, boolean fullSuiteFallback, Suite full, Suite selected,
                      boolean missedTestRegression) {
    }

    private Measurement measure(Model.Analysis analysis, long start) {
        return new Measurement((System.nanoTime() - start) / 1_000_000.0,
                analysis.statistics().filesParsed(), analysis.statistics().cacheHits());
    }

    @Test
    void benchmarksOnlySemanticallyEquivalentFullAndIncrementalRuns() throws IOException {
        int typeCount = 100;
        int repetitions = 5;
        List<Benchmark> results = new ArrayList<>();
        SourceAnalyzer analyzer = new SourceAnalyzer();
        for (String scenario : List.of("cold-full", "warm-no-change", "small-edit", "hub-edit",
                "addition", "deletion", "configuration-change")) {
            List<BenchmarkRun> runs = new ArrayList<>();
            for (int repeat = 0; repeat < repetitions; repeat++) {
                Path project = temporary.resolve(scenario + "-" + repeat);
                Path sources = project.resolve("src/main/java");
                Files.createDirectories(sources);
                Files.writeString(sources.resolve("Hub.java"), "class Hub { int value = 1; }");
                for (int index = 0; index < typeCount; index++) {
                    Files.writeString(sources.resolve("Type" + index + ".java"),
                            "class Type" + index + " { Hub dependency; }");
                }
                Configuration configuration = new Configuration(project, List.of("src/main/java"), List.of());
                Path cache = project.resolve("cache.json");
                analyzer.analyze(configuration, null);
                if (!scenario.equals("cold-full")) {
                    analyzer.analyze(configuration, cache);
                }
                switch (scenario) {
                    case "small-edit" -> Files.writeString(sources.resolve("Type99.java"),
                            "class Type99 { Hub dependency; int changed; }");
                    case "hub-edit" -> Files.writeString(sources.resolve("Hub.java"), "class Hub { int value = 2; }");
                    case "addition" -> Files.writeString(sources.resolve("Extra.java"), "class Extra { Hub value; }");
                    case "deletion" -> Files.delete(sources.resolve("Type99.java"));
                    case "configuration-change" -> {
                        Files.createDirectories(project.resolve("extra-src"));
                        configuration = new Configuration(project, List.of("src/main/java", "extra-src"), List.of());
                    }
                    default -> {
                        assertTrue(scenario.equals("cold-full") || scenario.equals("warm-no-change"));
                    }
                }
                long start = System.nanoTime();
                Model.Analysis full = analyzer.analyze(configuration, null);
                Measurement fullMeasurement = measure(full, start);
                start = System.nanoTime();
                Model.Analysis incremental = analyzer.analyze(configuration, cache);
                Measurement incrementalMeasurement = measure(incremental, start);
                assertEquals(full.snapshot(), incremental.snapshot(), scenario);
                assertTrue(full.snapshot().complete(), full.snapshot().diagnostics().toString());
                int expectedParsed = switch (scenario) {
                    case "cold-full", "configuration-change" -> typeCount + 1;
                    case "warm-no-change", "deletion" -> 0;
                    default -> 1;
                };
                assertEquals(expectedParsed, incremental.statistics().filesParsed(), scenario);
                runs.add(new BenchmarkRun(fullMeasurement, incrementalMeasurement, true));
            }
            results.add(new Benchmark(scenario, runs));
        }
        Json.writeAtomic(Path.of("target/benchmark-results.json"), Map.of(
                "schemaVersion", 1,
                "environment", Map.of(
                        "java", System.getProperty("java.runtime.version"),
                        "parser", "3.27.1",
                        "os", System.getProperty("os.name"),
                        "architecture", System.getProperty("os.arch"),
                        "processors", Runtime.getRuntime().availableProcessors(),
                        "jvmOptions", ManagementFactory.getRuntimeMXBean().getInputArguments()),
                "measurement", "In-process warmed JVM; includes validation, hashing, resolution, and cache I/O; excludes JVM startup",
                "baselineTypeCount", typeCount + 1,
                "baselineEdgeCount", typeCount,
                "classpath", List.of(),
                "runCount", repetitions,
                "results", results));
    }

    @Test
    void evaluatesActualJUnitRegressionsAndKeepsBuildFailuresVisible() throws Exception {
        List<Regression> results = new ArrayList<>();
        List<String> allTests = List.of("demo.ServiceTest", "demo.IndependentTest");
        for (String scenario : List.of("shared-utility", "independent-type", "deleted-utility", "unresolved-reference")) {
            Path project = temporary.resolve(scenario);
            copyJava(Path.of("examples/demo/before/src/main/java"), project.resolve("src/main/java"));
            copyJava(Path.of("examples/demo/after/src/test/java"), project.resolve("src/test/java"));
            Configuration configuration = new Configuration(project, List.of("src/main/java"), List.of());
            SourceAnalyzer analyzer = new SourceAnalyzer();
            Model.Snapshot before = analyzer.analyze(configuration, null).snapshot();
            Suite baseline = runSuite(project, allTests, "baseline");
            assertFalse(baseline.buildFailed(), baseline.compilationDiagnostics().toString());
            assertEquals(0, baseline.failedTests());
            Path utility = project.resolve("src/main/java/demo/Utility.java");
            switch (scenario) {
                case "shared-utility" -> Files.writeString(utility, Files.readString(utility).replace("* 2", "* 3"));
                case "independent-type" -> {
                    Path file = project.resolve("src/main/java/demo/Independent.java");
                    Files.writeString(file, Files.readString(file).replace("return 7", "return 8"));
                }
                case "deleted-utility" -> Files.delete(utility);
                case "unresolved-reference" -> Files.writeString(utility,
                        "package demo; public class Utility { public static int doubleValue(int x) { return Missing.value; } }");
                default -> throw new IllegalArgumentException(scenario);
            }
            Model.Snapshot after = analyzer.analyze(configuration, project.resolve("cache.json")).snapshot();
            Model.Impact impact = new ImpactAnalysis().compare(before, after);
            Model.Mapping mapping = Json.read(Path.of("examples/demo/after/test-mapping.json"), Model.Mapping.class);
            Model.Selection selection = new TestSelector().select(impact, mapping, configuration);
            List<String> recommended = selection.selectedTests().stream().map(Model.Recommendation::test).toList();
            List<String> effective = selection.recommendFullSuite() ? allTests : recommended;
            Suite full = runSuite(project, allTests, "full");
            Suite selected = runSuite(project, effective, "selected");
            boolean missed = !full.buildFailed() && full.failedTests() > 0
                    && !selected.buildFailed() && selected.failedTests() == 0;
            results.add(new Regression(scenario, impact.affected(), recommended.size(), allTests.size(),
                    (double) effective.size() / allTests.size(), selection.recommendFullSuite(), full, selected, missed));
            assertFalse(missed, scenario);
            if (scenario.equals("shared-utility") || scenario.equals("independent-type")) {
                assertEquals(1, full.failedTests(), scenario);
                assertEquals(1, selected.failedTests(), scenario);
                assertEquals(1, effective.size(), scenario);
            } else {
                assertTrue(selection.recommendFullSuite(), scenario);
                assertTrue(full.buildFailed(), scenario);
            }
        }
        long fullDetected = results.stream().filter(result -> !result.full().buildFailed()
                && result.full().failedTests() > 0).count();
        long missed = results.stream().filter(Regression::missedTestRegression).count();
        Json.writeAtomic(Path.of("target/regression-results.json"), Map.of(
                "schemaVersion", 1,
                "measurement", "Trusted synthetic fixtures only; runtime includes in-process compilation and JUnit execution",
                "fullSuiteDetectedTestRegressions", fullDetected,
                "missedTestRegressions", missed,
                "detectionRate", (double) (fullDetected - missed) / fullDetected,
                "buildFailuresReportedSeparately", results.stream().filter(result -> result.full().buildFailed()).count(),
                "results", results,
                "limitations", "Small controlled fixtures, not evidence of general regression-prevention quality"));
    }

    private void copyJava(Path from, Path to) throws IOException {
        try (var walk = Files.walk(from)) {
            for (Path source : walk.filter(path -> path.toString().endsWith(".java")).toList()) {
                Path destination = to.resolve(from.relativize(source));
                Files.createDirectories(destination.getParent());
                Files.copy(source, destination);
            }
        }
    }

    private Suite runSuite(Path project, List<String> tests, String label) throws Exception {
        long start = System.nanoTime();
        Path classes = project.resolve("classes-" + label);
        Files.createDirectories(classes);
        List<Path> sources = new ArrayList<>();
        try (var walk = Files.walk(project.resolve("src"))) {
            sources.addAll(walk.filter(path -> path.toString().endsWith(".java")).toList());
        }
        var compiler = ToolProvider.getSystemJavaCompiler();
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        boolean built;
        try (var manager = compiler.getStandardFileManager(diagnostics, null, null)) {
            built = compiler.getTask(null, manager, diagnostics,
                    List.of("--release", "17", "-d", classes.toString(), "-classpath",
                            System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"))),
                    null, manager.getJavaFileObjectsFromPaths(sources)).call();
        }
        if (!built) {
            return new Suite(true, diagnostics.getDiagnostics().stream().map(Object::toString).toList(),
                    0, 0, (System.nanoTime() - start) / 1_000_000.0);
        }
        try (URLClassLoader loader = new URLClassLoader(new java.net.URL[]{classes.toUri().toURL()},
                getClass().getClassLoader())) {
            List<DiscoverySelector> selectors = new ArrayList<>();
            for (String test : tests) {
                selectors.add(DiscoverySelectors.selectClass(loader.loadClass(test)));
            }
            var listener = new SummaryGeneratingListener();
            var request = LauncherDiscoveryRequestBuilder.request().selectors(selectors).build();
            var launcher = LauncherFactory.create();
            launcher.registerTestExecutionListeners(listener);
            launcher.execute(request);
            var summary = listener.getSummary();
            assertTrue(summary.getTestsFoundCount() > 0, "Fixture tests must actually execute");
            return new Suite(false, List.of(), summary.getTestsFailedCount(), summary.getTestsStartedCount(),
                    (System.nanoTime() - start) / 1_000_000.0);
        }
    }
}
