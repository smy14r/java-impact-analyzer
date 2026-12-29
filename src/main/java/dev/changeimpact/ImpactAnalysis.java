package dev.changeimpact;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

public final class ImpactAnalysis {
    public Model.Impact compare(Model.Snapshot before, Model.Snapshot after) throws IOException {
        SourceAnalyzer.validateSnapshot(before);
        SourceAnalyzer.validateSnapshot(after);
        List<Model.Change> changes = new ArrayList<>();
        Set<String> allTypes = new TreeSet<>(before.types().keySet());
        allTypes.addAll(after.types().keySet());
        boolean configurationChanged = !before.configurationFingerprint().equals(after.configurationFingerprint());
        for (String type : allTypes) {
            Model.SourceType oldType = before.types().get(type);
            Model.SourceType newType = after.types().get(type);
            String oldPath = oldType == null ? null : oldType.path();
            String newPath = newType == null ? null : newType.path();
            if (oldType == null) {
                changes.add(new Model.Change(type, "ADDED", null, newPath));
            } else if (newType == null) {
                changes.add(new Model.Change(type, "DELETED", oldPath, null));
            } else if (!oldPath.equals(newPath)) {
                changes.add(new Model.Change(type, "DELETED", oldPath, null));
                changes.add(new Model.Change(type, "ADDED", null, newPath));
            } else if (configurationChanged) {
                changes.add(new Model.Change(type, "CONFIGURATION_CHANGED", oldPath, newPath));
            } else if (!before.files().get(oldPath).hash().equals(after.files().get(newPath).hash())) {
                changes.add(new Model.Change(type, "MODIFIED", oldPath, newPath));
            }
        }
        Set<Model.Edge> union = new TreeSet<>(SourceAnalyzer.EDGE_ORDER);
        union.addAll(before.edges());
        union.addAll(after.edges());
        Map<String, List<Model.Edge>> reverse = new TreeMap<>();
        for (Model.Edge edge : union) {
            reverse.computeIfAbsent(edge.to(), ignored -> new ArrayList<>()).add(edge);
        }
        Map<String, Model.Explanation> explanations = new TreeMap<>();
        ArrayDeque<String> queue = new ArrayDeque<>();
        for (Model.Change change : changes) {
            if (!explanations.containsKey(change.type())) {
                explanations.put(change.type(), new Model.Explanation(change.type(), List.of(change.type()), List.of()));
                queue.add(change.type());
            }
        }
        while (!queue.isEmpty()) {
            String target = queue.remove();
            Model.Explanation targetExplanation = explanations.get(target);
            for (Model.Edge edge : reverse.getOrDefault(target, List.of())) {
                if (!explanations.containsKey(edge.from())) {
                    List<String> path = new ArrayList<>();
                    path.add(edge.from());
                    path.addAll(targetExplanation.dependencyPath());
                    List<Model.Edge> pathEdges = new ArrayList<>();
                    pathEdges.add(edge);
                    pathEdges.addAll(targetExplanation.edges());
                    explanations.put(edge.from(), new Model.Explanation(edge.from(), path, pathEdges));
                    queue.add(edge.from());
                }
            }
        }
        List<Model.Diagnostic> diagnostics = new ArrayList<>(before.diagnostics());
        diagnostics.addAll(after.diagnostics());
        diagnostics = diagnostics.stream().distinct().sorted(SourceAnalyzer.DIAGNOSTIC_ORDER).toList();
        return new Model.Impact(Model.SCHEMA_VERSION, before.id(), after.id(), after.configurationFingerprint(),
                "conservative-old-new-union", List.copyOf(changes), List.copyOf(explanations.keySet()),
                List.copyOf(explanations.values()), diagnostics, before.complete() && after.complete());
    }
}
