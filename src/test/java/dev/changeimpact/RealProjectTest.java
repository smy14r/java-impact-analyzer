package dev.changeimpact;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfSystemProperty(named = "realProject", matches = ".+")
class RealProjectTest {
    private static final String COMMIT = "e81a871025cd2dd5bc1d3b473c3c495533e7b8f4";
    private static final String PACKAGE = "org.apache.commons.cli.";
    private static final String SOURCE = "src/main/java/org/apache/commons/cli/";

    @TempDir
    Path temporary;

    record Check(String scenario, int filesParsed, int cacheHits, int diagnosticCount,
                 List<String> affected, boolean equivalent, boolean recommendFullSuite) {
    }

    record Sample(double processWallMillis, Model.Statistics statistics, int exitCode,
                  boolean complete, int diagnosticCount) {
    }

    record Pair(String scenario, Sample full, Sample cached, boolean equivalent) {
    }

    private Path upstream() throws Exception {
        Path upstream = Path.of(System.getProperty("realProject")).toAbsolutePath().normalize();
        assertTrue(Files.readString(upstream.resolve("LICENSE.txt")).contains("Apache License"));
        Path output = temporary.resolve("upstream-head.txt");
        Process process = new ProcessBuilder("git", "-C", upstream.toString(), "rev-parse", "HEAD")
                .redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertTrue(process.waitFor(10, TimeUnit.SECONDS), "Git provenance check timed out");
            assertEquals(0, process.exitValue(), Files.readString(output));
            assertEquals(COMMIT, Files.readString(output).strip(), "Use the documented pinned release");
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
        return upstream;
    }

    private Path copySources(Path upstream, String name) throws IOException {
        Path project = temporary.resolve(name);
        for (String root : List.of("src/main/java", "src/test/java")) {
            try (var walk = Files.walk(upstream.resolve(root))) {
                for (Path source : walk.filter(Files::isRegularFile)
                        .filter(path -> path.toString().endsWith(".java")).toList()) {
                    Path destination = project.resolve(upstream.relativize(source));
                    Files.createDirectories(destination.getParent());
                    Files.copy(source, destination);
                }
            }
        }
        return project;
    }

    private Configuration configuration(Path project) {
        return new Configuration(project, List.of("src/main/java"), List.of());
    }

    private Set<String> targets(Model.Snapshot snapshot, String type) {
        Set<String> targets = new TreeSet<>();
        snapshot.edges().stream().filter(edge -> edge.from().equals(PACKAGE + type))
                .forEach(edge -> targets.add(edge.to()));
        return targets;
    }

    private void editOption(Path project) throws IOException {
        Path option = project.resolve(SOURCE + "Option.java");
        String before = Files.readString(option);
        assertTrue(before.contains("private static final long serialVersionUID = 1L;"));
        Files.writeString(option, before.replace("private static final long serialVersionUID = 1L;",
                "private static final long serialVersionUID = 2L;"));
    }

    @Test
    @Timeout(120)
    void checksRealDependenciesAndEditSequencesWithoutExecutingUpstreamCode() throws Exception {
        Path upstream = upstream();
        Path project = copySources(upstream, "correctness");
        Configuration configuration = configuration(project);
        SourceAnalyzer analyzer = new SourceAnalyzer();
        Path cache = project.resolve("parse-cache.json");
        Model.Snapshot baseline = analyzer.analyze(configuration, null).snapshot();
        assertEquals(23, baseline.files().size());
        assertEquals(22, baseline.types().size());
        assertEquals(Set.of(PACKAGE + "Option", PACKAGE + "OptionGroup", PACKAGE + "ParseException"),
                targets(baseline, "AlreadySelectedException"));
        assertTrue(targets(baseline, "CommandLine").contains(PACKAGE + "Option"));
        assertTrue(targets(baseline, "Parser").contains(PACKAGE + "Options"));
        assertTrue(targets(baseline, "Parser").contains(PACKAGE + "OptionGroup"));
        assertEquals(Set.of(PACKAGE + "OptionValidator"), targets(baseline, "Option"));
        assertTrue(targets(baseline, "Util").isEmpty());
        assertFalse(baseline.complete());
        assertEquals(3, baseline.diagnostics().size());
        assertTrue(baseline.diagnostics().stream().allMatch(issue -> issue.code().equals("UNSUPPORTED_REFLECTION")));
        assertTrue(baseline.edges().stream().allMatch(edge -> edge.line() > 0));
        assertEquals(baseline, analyzer.analyze(configuration, cache).snapshot());
        Model.Analysis warm = analyzer.analyze(configuration, cache);
        assertEquals(baseline, warm.snapshot());
        assertEquals(0, warm.statistics().filesParsed());
        assertEquals(23, warm.statistics().cacheHits());
        Model.Snapshot previous = baseline;
        List<Check> checks = new ArrayList<>();
        for (String scenario : List.of("content-edit", "signature-change", "unresolved-addition",
                "resolve-addition", "deletion")) {
            switch (scenario) {
                case "content-edit" -> editOption(project);
                case "signature-change" -> {
                    Path option = project.resolve(SOURCE + "Option.java");
                    String before = Files.readString(option);
                    assertTrue(before.contains("public String getDescription()"));
                    Files.writeString(option, before.replace("public String getDescription()",
                            "public String getDescriptionChanged()"));
                }
                case "unresolved-addition" -> Files.writeString(project.resolve(SOURCE + "EvaluationClient.java"),
                        "package org.apache.commons.cli; class EvaluationClient { EvaluationDependency value; }");
                case "resolve-addition" -> Files.writeString(project.resolve(SOURCE + "EvaluationDependency.java"),
                        "package org.apache.commons.cli; class EvaluationDependency extends ParseException {"
                                + " EvaluationDependency() { super(\"evaluation\"); } }");
                case "deletion" -> Files.delete(project.resolve(SOURCE + "Util.java"));
                default -> throw new IllegalArgumentException(scenario);
            }
            Model.Analysis incremental = analyzer.analyze(configuration, cache);
            Model.Snapshot full = analyzer.analyze(configuration, null).snapshot();
            assertEquals(full, incremental.snapshot(), scenario);
            Model.Impact impact = new ImpactAnalysis().compare(previous, full);
            assertEquals(impact, new ImpactAnalysis().compare(previous, incremental.snapshot()));
            if (scenario.equals("content-edit")) {
                assertTrue(impact.affected().containsAll(List.of(PACKAGE + "Option", PACKAGE + "CommandLine",
                        PACKAGE + "AlreadySelectedException")));
                assertEquals(List.of(PACKAGE + "Option"), impact.changes().stream().map(Model.Change::type).toList());
                Model.Explanation path = impact.explanations().stream()
                        .filter(explanation -> explanation.type().equals(PACKAGE + "AlreadySelectedException"))
                        .findFirst().orElseThrow();
                assertEquals(List.of(PACKAGE + "AlreadySelectedException", PACKAGE + "Option"), path.dependencyPath());
            } else if (scenario.equals("signature-change")) {
                assertTrue(full.diagnostics().stream().anyMatch(issue -> issue.code().equals("UNRESOLVED_REFERENCE")
                        && issue.path().endsWith("HelpFormatter.java") && issue.message().contains("getDescription")));
            } else if (scenario.equals("resolve-addition")) {
                assertTrue(targets(full, "EvaluationClient").contains(PACKAGE + "EvaluationDependency"));
                assertTrue(targets(full, "EvaluationDependency").contains(PACKAGE + "ParseException"));
                assertFalse(full.diagnostics().stream().anyMatch(issue -> issue.path().endsWith("EvaluationClient.java")));
            } else if (scenario.equals("deletion")) {
                assertTrue(impact.changes().stream().anyMatch(change -> change.type().equals(PACKAGE + "Util")
                        && change.kind().equals("DELETED") && change.oldPath().equals(SOURCE + "Util.java")));
                assertTrue(impact.affected().containsAll(List.of(PACKAGE + "Util", PACKAGE + "DefaultParser")));
                assertFalse(full.types().containsKey(PACKAGE + "Util"));
            }
            Model.Mapping mapping = new Model.Mapping(1, "Run the trusted project's complete suite explicitly",
                    List.of(new Model.TestMapping("org.apache.commons.cli.ValuesTest",
                            "src/test/java/org/apache/commons/cli/ValuesTest.java",
                            List.of(PACKAGE + "Option", PACKAGE + "CommandLine"))));
            Model.Selection selected = new TestSelector().select(impact, mapping, configuration);
            assertEquals(selected, new TestSelector().select(
                    new ImpactAnalysis().compare(previous, incremental.snapshot()), mapping, configuration));
            assertTrue(selected.recommendFullSuite(), "Reflective dependencies must keep selection uncertain");
            checks.add(new Check(scenario, incremental.statistics().filesParsed(), incremental.statistics().cacheHits(),
                    full.diagnostics().size(), impact.affected(), true, selected.recommendFullSuite()));
            previous = full;
        }
        Json.writeAtomic(Path.of("target/real-project-correctness.json"), Map.of(
                "schemaVersion", 1, "repository", "https://github.com/apache/commons-cli",
                "release", "commons-cli-1.5.0", "commit", COMMIT, "license", "Apache-2.0",
                "baseline", baseline, "checks", checks,
                "upstreamCodeExecuted", false,
                "manualChecks", List.of("AlreadySelectedException inheritance, fields, and constructors",
                        "CommandLine generic Option collection and nested builder",
                        "Parser Options/OptionGroup references",
                        "Option's OptionValidator dependency and Util's lack of local dependencies")));
    }

    private record Invocation(Model.Snapshot snapshot, Sample sample) {
    }

    private Invocation invoke(Path project, boolean full, String label) throws Exception {
        Path stdout = temporary.resolve(label + ".stdout.json");
        Path stderr = temporary.resolve(label + ".stderr.txt");
        Path executable = Path.of(System.getProperty("java.home"), "bin", "java");
        List<String> command = new ArrayList<>(List.of(executable.toString(), "-Xms64m", "-Xmx512m",
                "-jar", Path.of("target/change-impact.jar").toAbsolutePath().toString(), "analyze",
                "--project", project.toString(), "--format", "json"));
        if (full) {
            command.add("--full");
        }
        long start = System.nanoTime();
        Process process = new ProcessBuilder(command).redirectOutput(stdout.toFile()).redirectError(stderr.toFile()).start();
        try {
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), "CLI benchmark timed out");
            double wallMillis = (System.nanoTime() - start) / 1_000_000.0;
            int code = process.exitValue();
            assertTrue(code == 0 || code == 3, "CLI failed: " + code + " " + Files.readString(stderr));
            var report = Json.MAPPER.readTree(stdout.toFile());
            Model.Snapshot snapshot = Json.MAPPER.treeToValue(report.get("result"), Model.Snapshot.class);
            SourceAnalyzer.validateSnapshot(snapshot);
            Model.Statistics statistics = Json.MAPPER.treeToValue(report.get("statistics"), Model.Statistics.class);
            assertEquals(snapshot.complete() ? 0 : 3, code);
            return new Invocation(snapshot, new Sample(wallMillis, statistics, code,
                    snapshot.complete(), snapshot.diagnostics().size()));
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    @Test
    @Timeout(180)
    void measuresFreshProcessesWithRawSamplesAndSemanticChecks() throws Exception {
        Path upstream = upstream();
        assertTrue(Files.isRegularFile(Path.of("target/change-impact.jar")), "Package the current CLI first");
        List<Pair> results = new ArrayList<>();
        for (String scenario : List.of("cold-cache", "warm-no-change", "small-edit")) {
            for (int repeat = 0; repeat < 5; repeat++) {
                String label = scenario + "-" + repeat;
                Path project = copySources(upstream, label);
                if (!scenario.equals("cold-cache")) {
                    invoke(project, false, label + "-prime");
                }
                if (scenario.equals("small-edit")) {
                    editOption(project);
                }
                Invocation full;
                Invocation cached;
                if (repeat % 2 == 0) {
                    full = invoke(project, true, label + "-full");
                    cached = invoke(project, false, label + "-cached");
                } else {
                    cached = invoke(project, false, label + "-cached");
                    full = invoke(project, true, label + "-full");
                }
                assertEquals(full.snapshot(), cached.snapshot(), label);
                assertEquals(23, full.sample().statistics().filesParsed());
                assertEquals(scenario.equals("cold-cache") ? 23 : scenario.equals("small-edit") ? 1 : 0,
                        cached.sample().statistics().filesParsed());
                results.add(new Pair(scenario, full.sample(), cached.sample(), true));
            }
        }
        Map<String, Object> summary = new TreeMap<>();
        for (String scenario : List.of("cold-cache", "warm-no-change", "small-edit")) {
            List<Pair> pairs = results.stream().filter(pair -> pair.scenario().equals(scenario)).toList();
            double fullMedian = median(pairs.stream().map(pair -> pair.full().processWallMillis()).toList());
            double cachedMedian = median(pairs.stream().map(pair -> pair.cached().processWallMillis()).toList());
            summary.put(scenario, Map.of("fullMedianMillis", fullMedian, "cachedMedianMillis", cachedMedian,
                    "fullOverCachedRatio", fullMedian / cachedMedian));
        }
        Json.writeAtomic(Path.of("target/real-project-benchmarks.json"), Map.of(
                "schemaVersion", 1, "repository", "https://github.com/apache/commons-cli",
                "commit", COMMIT,
                "environment", Map.of("java", System.getProperty("java.runtime.version"),
                        "os", System.getProperty("os.name"), "architecture", System.getProperty("os.arch"),
                        "processors", Runtime.getRuntime().availableProcessors(),
                        "parentJvmOptions", ManagementFactory.getRuntimeMXBean().getInputArguments(),
                        "childJvmOptions", List.of("-Xms64m", "-Xmx512m")),
                "cliJarSha256", Json.hash(Files.readAllBytes(Path.of("target/change-impact.jar"))),
                "methodology", "Five fresh JVM samples per mode; alternating full/cached order; OS caches uncontrolled;"
                        + " wall time includes startup, analysis, JSON output and exit; phase timings exclude CLI serialization."
                        + " Incomplete reflective analysis remains visible and is not counted as complete.",
                "summary", summary, "samples", results,
                "upstreamCodeExecuted", false));
    }

    private double median(List<Double> values) {
        List<Double> sorted = values.stream().sorted().toList();
        return sorted.get(sorted.size() / 2);
    }
}
