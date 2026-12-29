package dev.changeimpact;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

public final class TestSelector {
    public Model.Selection select(Model.Impact impact, Model.Mapping mapping,
                                  Configuration configuration) throws IOException {
        configuration.validateInputs();
        validateImpact(impact);
        if (!impact.configurationFingerprint().equals(configuration.fingerprint())) {
            throw new IllegalArgumentException("Impact report resolution inputs do not match the current configuration");
        }
        if (mapping == null || mapping.schemaVersion() != Model.SCHEMA_VERSION || mapping.tests() == null
                || mapping.fullSuite() == null || mapping.fullSuite().isBlank()) {
            throw new IllegalArgumentException("Mapping requires schemaVersion 1, fullSuite, and tests");
        }
        if (impact.git() != null) {
            List<String> paths = mapping.tests().stream().map(test -> {
                if (test == null || test.path() == null) {
                    throw new IllegalArgumentException("Each test mapping needs a repository-relative path");
                }
                return test.path();
            }).toList();
            try (GitSnapshots git = new GitSnapshots(configuration)) {
                GitSnapshots.Revision revision = git.read(impact.git().toCommit(), paths);
                return select(impact, mapping, revision.configuration(), revision.analysis().snapshot());
            }
        }
        return select(impact, mapping, configuration, new SourceAnalyzer().analyze(configuration, null).snapshot());
    }

    private Model.Selection select(Model.Impact impact, Model.Mapping mapping,
                                   Configuration configuration, Model.Snapshot current) throws IOException {
        Map<String, Model.Explanation> explanations = new TreeMap<>();
        impact.explanations().forEach(explanation -> explanations.put(explanation.type(), explanation));
        Set<String> knownTypes = new TreeSet<>();
        if (!current.id().equals(impact.newSnapshot())) {
            throw new IllegalArgumentException("Source snapshot does not match the impact report; recompute impact");
        }
        knownTypes.addAll(current.types().keySet());
        knownTypes.addAll(impact.affected());
        Set<String> mapped = new TreeSet<>();
        Map<String, Model.Recommendation> selected = new TreeMap<>();
        Set<String> identifiers = new TreeSet<>();
        for (Model.TestMapping test : mapping.tests()) {
            if (test == null || test.test() == null || test.test().isBlank()
                    || !identifiers.add(test.test()) || test.types() == null || test.types().isEmpty()) {
                throw new IllegalArgumentException("Each mapping needs a unique test identifier and nonempty types");
            }
            configuration.resolveProjectFile(test.path());
            Set<String> matched = new TreeSet<>();
            for (String type : test.types()) {
                if (type == null || !knownTypes.contains(type)) {
                    throw new IllegalArgumentException("Mapping references an unknown source type: " + type);
                }
                if (explanations.containsKey(type)) {
                    matched.add(type);
                }
            }
            mapped.addAll(matched);
            if (!matched.isEmpty()) {
                selected.put(test.test(), new Model.Recommendation(test.test(), List.copyOf(matched),
                        matched.stream().map(explanations::get).toList()));
            }
        }
        Set<String> unmapped = new TreeSet<>(impact.affected());
        unmapped.removeAll(mapped);
        List<Model.Diagnostic> diagnostics = new ArrayList<>(impact.diagnostics());
        for (String type : unmapped) {
            diagnostics.add(new Model.Diagnostic("UNMAPPED_IMPACT", "", 0,
                    "No explicit test mapping covers affected source type " + type));
        }
        boolean uncertain = !impact.complete() || !unmapped.isEmpty();
        return new Model.Selection(Model.SCHEMA_VERSION, impact.oldSnapshot(), impact.newSnapshot(),
                List.copyOf(selected.values()), List.copyOf(unmapped),
                diagnostics.stream().distinct().sorted(SourceAnalyzer.DIAGNOSTIC_ORDER).toList(),
                uncertain, uncertain, mapping.fullSuite(), impact.git());
    }

    static void validateImpact(Model.Impact impact) {
        if (impact == null || impact.schemaVersion() != Model.SCHEMA_VERSION
                || !"conservative-old-new-union".equals(impact.graphPolicy())
                || impact.oldSnapshot() == null || impact.newSnapshot() == null
                || impact.configurationFingerprint() == null || impact.affected() == null
                || impact.explanations() == null || impact.changes() == null || impact.diagnostics() == null
                || impact.complete() != impact.diagnostics().isEmpty()) {
            throw new IllegalArgumentException("Invalid or incompatible impact report");
        }
        Model.GitComparison git = impact.git();
        if (git != null && (git.fromRevision() == null || git.fromRevision().isBlank()
                || git.toRevision() == null || git.toRevision().isBlank()
                || git.fromCommit() == null || !git.fromCommit().matches("(?:[a-f0-9]{40}|[a-f0-9]{64})")
                || git.toCommit() == null || !git.toCommit().matches("(?:[a-f0-9]{40}|[a-f0-9]{64})")
                || git.uncommittedIncluded() || !GitSnapshots.RESOLUTION_POLICY.equals(git.resolutionPolicy()))) {
            throw new IllegalArgumentException("Invalid Git provenance in impact report");
        }
        Set<String> affected = new TreeSet<>(impact.affected());
        Set<String> explained = new TreeSet<>();
        Set<String> changed = new TreeSet<>();
        impact.changes().forEach(change -> changed.add(change.type()));
        for (Model.Explanation explanation : impact.explanations()) {
            List<String> path = explanation.dependencyPath();
            if (!explained.add(explanation.type()) || path == null || path.isEmpty()
                    || !path.get(0).equals(explanation.type()) || !changed.contains(path.get(path.size() - 1))
                    || explanation.edges() == null || explanation.edges().size() != path.size() - 1) {
                throw new IllegalArgumentException("Invalid impact explanation");
            }
            for (int index = 0; index < explanation.edges().size(); index++) {
                Model.Edge edge = explanation.edges().get(index);
                if (!edge.from().equals(path.get(index)) || !edge.to().equals(path.get(index + 1))) {
                    throw new IllegalArgumentException("Impact explanation edges do not match its path");
                }
            }
        }
        if (!affected.equals(explained)) {
            throw new IllegalArgumentException("Impact report has unexplained affected types");
        }
    }
}
