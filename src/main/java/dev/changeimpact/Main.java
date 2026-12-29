package dev.changeimpact;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Spec;
import picocli.CommandLine.Model.CommandSpec;

@Command(name = "change-impact", mixinStandardHelpOptions = true, version = "change-impact 0.1.0",
        description = "Explain Java source-type change impact without executing analyzed code.",
        subcommands = {Main.Analyze.class, Main.ImpactCommand.class, Main.SelectTests.class,
                Main.VerifyIncremental.class})
public final class Main {
    static final List<String> LIMITATIONS = List.of(
            "Static source-type reachability is not a guarantee of runtime behavior or test safety.",
            "No runtime dispatch, reflection, framework injection, generated sources, records, local types, or JPMS.",
            "Java 17 source syntax; resolution uses the running JDK and explicitly supplied JARs.",
            "Changes outside configured source roots are not analyzed.",
            "Test selection uses user-authored mappings only; repository tests are never executed.");

    record Report(int schemaVersion, String command, Object result, Model.Statistics statistics,
                  List<String> cacheDiagnostics, List<String> limitations) {
    }

    enum Format {
        text, json
    }

    public static void main(String[] args) {
        System.exit(commandLine().execute(args));
    }

    static CommandLine commandLine() {
        return new CommandLine(new Main()).setExecutionExceptionHandler((exception, command, parseResult) -> {
            command.getErr().println("ERROR [" + exception.getClass().getSimpleName() + "]: " + exception.getMessage());
            return exception instanceof IllegalArgumentException || exception instanceof JsonProcessingException ? 2 : 1;
        });
    }

    abstract static class Base implements Callable<Integer> {
        @Spec
        CommandSpec spec;

        @Option(names = "--project", defaultValue = ".", description = "Analyzed repository directory.")
        Path project;

        @Option(names = "--source-root", defaultValue = "src/main/java",
                description = "Repository-relative source root; repeat for multiple roots.")
        List<String> roots;

        @Option(names = "--classpath", description = "Dependency JAR; repeat in resolution order.")
        List<Path> jars = List.of();

        @Option(names = "--format", defaultValue = "text", description = "Output format: ${COMPLETION-CANDIDATES}.")
        Format format;

        @Option(names = "--output", description = "Also atomically save the versioned JSON report.")
        Path output;

        Configuration configuration() throws IOException {
            Configuration configuration = new Configuration(project, roots, jars);
            configuration.validate();
            return configuration;
        }

        int report(String command, Object result, Model.Analysis analysis, boolean complete) throws IOException {
            Report report = new Report(Model.SCHEMA_VERSION, command, result,
                    analysis == null ? null : analysis.statistics(),
                    analysis == null ? List.of() : analysis.cacheDiagnostics(), LIMITATIONS);
            if (output != null) {
                Json.writeAtomic(output, report);
            }
            PrintWriter writer = spec.commandLine().getOut();
            writer.println(format == Format.json ? Json.text(report) : render(report));
            writer.flush();
            return complete ? 0 : 3;
        }

        <T> T input(Path path, Class<T> type) throws IOException {
            if (!Files.isRegularFile(path)) {
                throw new IllegalArgumentException("Input file does not exist: " + path);
            }
            return Json.read(path, type);
        }
    }

    abstract static class Analyzing extends Base {
        @Option(names = "--cache", description = "Parse cache file; defaults to PROJECT/.change-impact/parse-cache.json.")
        Path cache;

        @Option(names = "--full", description = "Bypass the parse cache and perform full analysis.")
        boolean full;

        Model.Analysis analyze(Configuration configuration) throws IOException {
            Path cachePath = cache == null ? configuration.project().resolve(".change-impact/parse-cache.json") : cache;
            return new SourceAnalyzer().analyze(configuration, full ? null : cachePath);
        }
    }

    @Command(name = "analyze", mixinStandardHelpOptions = true, description = "Analyze current Java sources.")
    static final class Analyze extends Analyzing {
        @Option(names = "--snapshot", description = "Atomically save a source snapshot for later comparison.")
        Path snapshot;

        @Override
        public Integer call() throws IOException {
            Model.Analysis analysis = analyze(configuration());
            if (snapshot != null) {
                Json.writeAtomic(snapshot, analysis.snapshot());
            }
            return report("analyze", analysis.snapshot(), analysis, analysis.snapshot().complete());
        }
    }

    @Command(name = "impact", mixinStandardHelpOptions = true,
            description = "Compare source snapshots or two committed Git revisions.")
    static final class ImpactCommand extends Analyzing {
        @Option(names = "--before", description = "Previous source snapshot JSON; cannot be combined with --from/--to.")
        Path before;

        @Option(names = "--after", description = "New source snapshot JSON; otherwise analyze the workspace.")
        Path after;

        @Option(names = "--from", description = "Old Git revision; requires --to. Uncommitted work is excluded.")
        String from;

        @Option(names = "--to", description = "New Git revision; requires --from. Uncommitted work is excluded.")
        String to;

        @Override
        public Integer call() throws IOException {
            if (from != null || to != null) {
                if (from == null || to == null || before != null || after != null || cache != null) {
                    throw new IllegalArgumentException("Use --from and --to together, without --before, --after, or --cache");
                }
                Configuration configuration = new Configuration(project, roots, jars);
                try (GitSnapshots git = new GitSnapshots(configuration)) {
                    Model.Impact impact = git.compare(from, to);
                    return report("impact", impact, null, impact.complete());
                }
            }
            if (before == null) {
                throw new IllegalArgumentException("Supply --before, or both --from and --to");
            }
            Model.Snapshot oldSnapshot = input(before, Model.Snapshot.class);
            Configuration configuration = configuration();
            Model.Analysis analysis = after == null ? analyze(configuration) : null;
            Model.Snapshot newSnapshot = after == null ? analysis.snapshot() : input(after, Model.Snapshot.class);
            Model.Impact impact = new ImpactAnalysis().compare(oldSnapshot, newSnapshot);
            return report("impact", impact, analysis, impact.complete());
        }
    }

    @Command(name = "select-tests", mixinStandardHelpOptions = true,
            description = "Recommend tests from an impact report and explicit mappings; never execute tests.")
    static final class SelectTests extends Base {
        @Option(names = "--impact", required = true, description = "JSON report saved by the impact command.")
        Path impactPath;

        @Option(names = "--mapping", required = true, description = "Versioned test-to-type mapping JSON.")
        Path mapping;

        @Override
        public Integer call() throws IOException {
            JsonNode document = input(impactPath, JsonNode.class);
            if (document == null || document.path("schemaVersion").asInt() != Model.SCHEMA_VERSION
                    || !"impact".equals(document.path("command").asText())) {
                throw new IllegalArgumentException("Expected an impact command JSON report with schemaVersion 1");
            }
            Model.Impact impact = Json.MAPPER.treeToValue(document.get("result"), Model.Impact.class);
            Configuration configuration = new Configuration(project, roots, jars);
            Model.Selection selection = new TestSelector().select(impact,
                    input(mapping, Model.Mapping.class), configuration);
            return report("select-tests", selection, null, !selection.uncertain());
        }
    }

    @Command(name = "verify-incremental", mixinStandardHelpOptions = true,
            description = "Compare cached and full semantic analysis, excluding timing/cache metadata.")
    static final class VerifyIncremental extends Analyzing {
        @Override
        public Integer call() throws IOException {
            if (full) {
                throw new IllegalArgumentException("verify-incremental cannot be combined with --full");
            }
            Configuration configuration = configuration();
            Model.Analysis incremental = analyze(configuration);
            Model.Analysis reference = new SourceAnalyzer().analyze(configuration, null);
            boolean equivalent = incremental.snapshot().equals(reference.snapshot());
            Model.Verification verification = new Model.Verification(Model.SCHEMA_VERSION, equivalent,
                    incremental, reference);
            int code = report("verify-incremental", verification, incremental,
                    equivalent && incremental.snapshot().complete());
            return equivalent ? code : 1;
        }
    }

    private static String render(Report report) {
        StringBuilder text = new StringBuilder(report.command()).append('\n');
        List<Model.Diagnostic> diagnostics = List.of();
        if (report.result() instanceof Model.Snapshot snapshot) {
            text.append("Snapshot: ").append(snapshot.id()).append('\n')
                    .append("Types: ").append(snapshot.types().size()).append("; edges: ")
                    .append(snapshot.edges().size()).append("; complete: ").append(snapshot.complete()).append('\n');
            snapshot.types().forEach((type, source) -> text.append("  ").append(type).append(" [")
                    .append(source.path()).append(':').append(source.line()).append("]\n"));
            snapshot.edges().forEach(edge -> text.append("  ").append(edge.from()).append(" -> ")
                    .append(edge.to()).append(" [").append(edge.path()).append(':').append(edge.line())
                    .append(' ').append(edge.kind()).append("]\n"));
            diagnostics = snapshot.diagnostics();
        } else if (report.result() instanceof Model.Impact impact) {
            text.append("Snapshots: ").append(impact.oldSnapshot()).append(" -> ").append(impact.newSnapshot())
                    .append("\nGraph policy: ").append(impact.graphPolicy()).append('\n')
                    .append("Complete: ").append(impact.complete()).append('\n');
            renderGit(text, impact.git());
            impact.changes().forEach(change -> text.append("  ").append(change.kind()).append(' ')
                    .append(change.type()).append(" [").append(change.oldPath()).append(" -> ")
                    .append(change.newPath()).append("]\n"));
            impact.explanations().forEach(explanation -> {
                text.append("  Affected: ").append(String.join(" -> ", explanation.dependencyPath())).append('\n');
                explanation.edges().forEach(edge -> text.append("    ").append(edge.path()).append(':')
                        .append(edge.line()).append(' ').append(edge.kind()).append('\n'));
            });
            diagnostics = impact.diagnostics();
        } else if (report.result() instanceof Model.Selection selection) {
            renderGit(text, selection.git());
            text.append("Uncertain: ").append(selection.uncertain()).append('\n');
            selection.selectedTests().forEach(test -> {
                text.append("  Test: ").append(test.test()).append(" <- ").append(test.mappedTypes()).append('\n');
                test.explanations().forEach(explanation -> text.append("    ")
                        .append(String.join(" -> ", explanation.dependencyPath())).append('\n'));
            });
            if (selection.recommendFullSuite()) {
                text.append("Run the configured full suite: ").append(selection.fullSuite()).append('\n');
            }
            diagnostics = selection.diagnostics();
        } else if (report.result() instanceof Model.Verification verification) {
            text.append("Equivalent: ").append(verification.equivalent()).append('\n')
                    .append("Complete: ").append(verification.full().snapshot().complete()).append('\n')
                    .append("Full files parsed: ").append(verification.full().statistics().filesParsed()).append('\n');
            diagnostics = verification.full().snapshot().diagnostics();
        }
        if (report.statistics() != null) {
            text.append("Files parsed: ").append(report.statistics().filesParsed()).append("; cache hits: ")
                    .append(report.statistics().cacheHits()).append("; elapsed ms: ")
                    .append(report.statistics().elapsedMillis()).append('\n');
        }
        diagnostics.forEach(diagnostic -> text.append("  ").append(diagnostic.code()).append(" [")
                .append(diagnostic.path()).append(':').append(diagnostic.line()).append("]: ")
                .append(diagnostic.message()).append('\n'));
        report.cacheDiagnostics().forEach(diagnostic -> text.append("CACHE: ").append(diagnostic).append('\n'));
        report.limitations().forEach(limitation -> text.append("LIMITATION: ").append(limitation).append('\n'));
        return text.toString().stripTrailing();
    }

    private static void renderGit(StringBuilder text, Model.GitComparison git) {
        if (git != null) {
            text.append("Git revisions: ").append(git.fromRevision()).append(" -> ").append(git.toRevision())
                    .append("\nGit commits: ").append(git.fromCommit()).append(" -> ").append(git.toCommit())
                    .append("\nUncommitted changes included: ").append(git.uncommittedIncluded())
                    .append("\nGit resolution policy: ").append(git.resolutionPolicy()).append('\n');
        }
    }
}
