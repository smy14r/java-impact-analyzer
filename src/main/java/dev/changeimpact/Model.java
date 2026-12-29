package dev.changeimpact;

import java.util.List;
import java.util.Map;
import java.util.Objects;

public final class Model {
    public static final int SCHEMA_VERSION = 1;

    private Model() {
    }

    public record Diagnostic(String code, String path, int line, String message) {
        public Diagnostic {
            Objects.requireNonNull(code);
            Objects.requireNonNull(path);
            Objects.requireNonNull(message);
        }
    }

    public record SourceFile(String hash, List<String> types) {
        public SourceFile {
            Objects.requireNonNull(hash);
            types = List.copyOf(types);
        }
    }

    public record SourceType(String path, int line) {
    }

    public record Edge(String from, String to, String path, int line, String kind) {
    }

    public record Snapshot(int schemaVersion, String id, String configurationFingerprint,
                           Map<String, SourceFile> files, Map<String, SourceType> types,
                           List<Edge> edges, List<Diagnostic> diagnostics, boolean complete) {
        public Snapshot {
            Objects.requireNonNull(id);
            Objects.requireNonNull(configurationFingerprint);
            Objects.requireNonNull(files);
            Objects.requireNonNull(types);
            edges = List.copyOf(edges);
            diagnostics = List.copyOf(diagnostics);
        }
    }

    public record Statistics(int filesParsed, int cacheHits, long elapsedMillis,
                             Map<String, Double> phaseMillis) {
        public Statistics {
            phaseMillis = Map.copyOf(phaseMillis);
        }
    }

    public record Analysis(Snapshot snapshot, Statistics statistics, List<String> cacheDiagnostics) {
    }

    public record Change(String type, String kind, String oldPath, String newPath) {
    }

    public record Explanation(String type, List<String> dependencyPath, List<Edge> edges) {
    }

    public record GitComparison(String fromRevision, String toRevision, String fromCommit, String toCommit,
                                boolean uncommittedIncluded, String resolutionPolicy) {
    }

    public record Impact(int schemaVersion, String oldSnapshot, String newSnapshot,
                         String configurationFingerprint, String graphPolicy, List<Change> changes,
                         List<String> affected, List<Explanation> explanations,
                         List<Diagnostic> diagnostics, boolean complete, GitComparison git) {
        public Impact(int schemaVersion, String oldSnapshot, String newSnapshot,
                      String configurationFingerprint, String graphPolicy, List<Change> changes,
                      List<String> affected, List<Explanation> explanations,
                      List<Diagnostic> diagnostics, boolean complete) {
            this(schemaVersion, oldSnapshot, newSnapshot, configurationFingerprint, graphPolicy,
                    changes, affected, explanations, diagnostics, complete, null);
        }
    }

    public record Mapping(int schemaVersion, String fullSuite, List<TestMapping> tests) {
    }

    public record TestMapping(String test, String path, List<String> types) {
    }

    public record Recommendation(String test, List<String> mappedTypes,
                                 List<Explanation> explanations) {
    }

    public record Selection(int schemaVersion, String oldSnapshot, String newSnapshot,
                            List<Recommendation> selectedTests, List<String> unmappedTypes,
                            List<Diagnostic> diagnostics, boolean uncertain,
                            boolean recommendFullSuite, String fullSuite, GitComparison git) {
        public Selection(int schemaVersion, String oldSnapshot, String newSnapshot,
                         List<Recommendation> selectedTests, List<String> unmappedTypes,
                         List<Diagnostic> diagnostics, boolean uncertain,
                         boolean recommendFullSuite, String fullSuite) {
            this(schemaVersion, oldSnapshot, newSnapshot, selectedTests, unmappedTypes, diagnostics,
                    uncertain, recommendFullSuite, fullSuite, null);
        }
    }

    public record Verification(int schemaVersion, boolean equivalent, Analysis incremental,
                               Analysis full) {
    }
}
