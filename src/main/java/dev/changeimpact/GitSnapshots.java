package dev.changeimpact;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

final class GitSnapshots implements AutoCloseable {
    static final String RESOLUTION_POLICY = "same-running-jdk-and-explicit-jars";
    private final Configuration configuration;
    private final Path temporary;

    record Entry(String mode, String object, String path) {
    }

    record Revision(Configuration configuration, Model.Analysis analysis) {
    }

    GitSnapshots(Configuration configuration) throws IOException {
        configuration.validateInputs();
        this.configuration = configuration;
        temporary = Files.createTempDirectory("change-impact-git-");
        try {
            String inside = text(run(List.of("rev-parse", "--is-inside-work-tree"), null)).strip();
            String prefix = text(run(List.of("rev-parse", "--show-prefix"), null)).strip();
            if (!"true".equals(inside) || !prefix.isEmpty()) {
                throw new IllegalArgumentException("--project must be the root of a Git working-tree repository");
            }
        } catch (IOException | RuntimeException exception) {
            close();
            throw exception;
        }
    }

    String resolve(String revision) throws IOException {
        if (revision == null || revision.isBlank()) {
            throw new IllegalArgumentException("Git revision must not be blank");
        }
        String commit = text(run(List.of("rev-parse", "--verify", "--end-of-options", revision + "^{commit}"),
                null)).strip();
        if (!commit.matches("(?:[a-f0-9]{40}|[a-f0-9]{64})")) {
            throw new IOException("Git returned an invalid commit identity for " + revision);
        }
        return commit;
    }

    Model.Impact compare(String from, String to) throws IOException {
        String oldCommit = resolve(from);
        String newCommit = resolve(to);
        List<Entry> oldEntries = tree(oldCommit);
        List<Entry> newEntries = tree(newCommit);
        for (String root : configuration.sourceRoots()) {
            if (java.util.stream.Stream.concat(oldEntries.stream(), newEntries.stream())
                    .noneMatch(entry -> underRoot(entry.path(), root))) {
                throw new IllegalArgumentException("Source root is absent from both Git revisions: " + root);
            }
        }
        Revision before = materialize(oldEntries, List.of());
        Revision after = materialize(newEntries, List.of());
        Model.Impact impact = new ImpactAnalysis().compare(before.analysis().snapshot(), after.analysis().snapshot());
        return new Model.Impact(impact.schemaVersion(), impact.oldSnapshot(), impact.newSnapshot(),
                impact.configurationFingerprint(), impact.graphPolicy(), impact.changes(), impact.affected(),
                impact.explanations(), impact.diagnostics(), impact.complete(),
                new Model.GitComparison(from, to, oldCommit, newCommit, false, RESOLUTION_POLICY));
    }

    Revision read(String commit, List<String> extraPaths) throws IOException {
        return materialize(tree(resolve(commit)), extraPaths);
    }

    private List<Entry> tree(String commit) throws IOException {
        String listing = text(run(List.of("ls-tree", "-r", "-z", "--full-tree", commit), null));
        List<Entry> entries = new ArrayList<>();
        for (String record : listing.split("\u0000")) {
            if (record.isEmpty()) {
                continue;
            }
            int tab = record.indexOf('\t');
            if (tab < 0) {
                throw new IOException("Git returned an invalid tree entry");
            }
            String[] header = record.substring(0, tab).split(" ");
            String path = record.substring(tab + 1);
            Path relative = Path.of(path);
            if (header.length != 3 || !header[2].matches("(?:[a-f0-9]{40}|[a-f0-9]{64})")
                    || relative.isAbsolute() || !relative.normalize().equals(relative)
                    || !temporary.resolve(relative).normalize().startsWith(temporary)) {
                throw new IOException("Invalid or unsafe Git tree path: " + path);
            }
            entries.add(new Entry(header[0], header[2], path));
        }
        return entries;
    }

    private boolean underRoot(String path, String root) {
        Path file = configuration.project().resolve(path).normalize();
        Path sourceRoot = configuration.project().resolve(root).normalize();
        return file.startsWith(sourceRoot) || sourceRoot.startsWith(file);
    }

    private Revision materialize(List<Entry> entries, List<String> extraPaths) throws IOException {
        Path project = Files.createTempDirectory(temporary, "revision-");
        for (String root : configuration.sourceRoots()) {
            Files.createDirectories(project.resolve(root).normalize());
        }
        Map<String, Entry> selected = new TreeMap<>();
        List<Model.Diagnostic> diagnostics = new ArrayList<>();
        for (Entry entry : entries) {
            boolean inRoot = configuration.sourceRoots().stream().anyMatch(root -> underRoot(entry.path(), root));
            boolean extra = extraPaths.contains(entry.path());
            if (!inRoot && !extra) {
                continue;
            }
            if (!entry.mode().equals("100644") && !entry.mode().equals("100755")) {
                diagnostics.add(new Model.Diagnostic("UNSUPPORTED_GIT_ENTRY", entry.path(), 0,
                        "Git symlinks and submodules are not followed (mode " + entry.mode() + ")"));
            } else if (extra || entry.path().endsWith(".java")) {
                selected.put(entry.path(), entry);
            }
        }
        if (!selected.isEmpty()) {
            Path requests = Files.createTempFile(temporary, "objects-", ".txt");
            Files.writeString(requests, String.join("\n",
                    selected.values().stream().map(Entry::object).toList()) + "\n");
            Path blobs = run(List.of("cat-file", "--batch"), requests);
            try (InputStream input = new BufferedInputStream(Files.newInputStream(blobs))) {
                for (Entry entry : selected.values()) {
                    String[] header = header(input).split(" ");
                    if (header.length != 3 || !entry.object().equals(header[0]) || !"blob".equals(header[1])) {
                        throw new IOException("Git could not read source blob: " + entry.path());
                    }
                    long size;
                    try {
                        size = Long.parseLong(header[2]);
                    } catch (NumberFormatException exception) {
                        throw new IOException("Invalid Git blob size for " + entry.path(), exception);
                    }
                    if (size < 0) {
                        throw new IOException("Invalid Git blob size for " + entry.path());
                    }
                    Path file = project.resolve(entry.path());
                    Files.createDirectories(file.getParent());
                    try (var output = Files.newOutputStream(file)) {
                        byte[] buffer = new byte[8192];
                        while (size > 0) {
                            int count = input.read(buffer, 0, (int) Math.min(size, buffer.length));
                            if (count < 0) {
                                throw new IOException("Truncated Git source blob: " + entry.path());
                            }
                            output.write(buffer, 0, count);
                            size -= count;
                        }
                    }
                    if (input.read() != '\n') {
                        throw new IOException("Invalid Git blob terminator for " + entry.path());
                    }
                }
                if (input.read() != -1) {
                    throw new IOException("Unexpected trailing Git blob data");
                }
            }
        }
        Configuration extracted = new Configuration(project, configuration.sourceRoots(), configuration.classpath());
        Model.Analysis analysis = new SourceAnalyzer().analyze(extracted, null);
        if (!diagnostics.isEmpty()) {
            Model.Snapshot snapshot = analysis.snapshot();
            diagnostics.addAll(snapshot.diagnostics());
            Model.Snapshot augmented = SourceAnalyzer.snapshot(snapshot.configurationFingerprint(),
                    snapshot.files(), snapshot.types(), snapshot.edges(),
                    diagnostics.stream().distinct().sorted(SourceAnalyzer.DIAGNOSTIC_ORDER).toList());
            analysis = new Model.Analysis(augmented, analysis.statistics(), analysis.cacheDiagnostics());
        }
        return new Revision(extracted, analysis);
    }

    private String header(InputStream input) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        int value;
        while ((value = input.read()) != '\n') {
            if (value < 0 || bytes.size() >= 256) {
                throw new IOException("Invalid Git batch header");
            }
            bytes.write(value);
        }
        return bytes.toString(StandardCharsets.US_ASCII);
    }

    private Path run(List<String> arguments, Path input) throws IOException {
        List<String> command = new ArrayList<>(List.of("git", "--no-optional-locks", "-C",
                configuration.project().toString(), "-c", "core.fsmonitor=false"));
        command.addAll(arguments);
        Path stdout = Files.createTempFile(temporary, "git-output-", ".bin");
        Path stderr = Files.createTempFile(temporary, "git-error-", ".txt");
        ProcessBuilder builder = new ProcessBuilder(command).redirectOutput(stdout.toFile()).redirectError(stderr.toFile());
        for (String variable : List.of("GIT_DIR", "GIT_WORK_TREE", "GIT_COMMON_DIR", "GIT_INDEX_FILE",
                "GIT_OBJECT_DIRECTORY", "GIT_ALTERNATE_OBJECT_DIRECTORIES")) {
            builder.environment().remove(variable);
        }
        builder.environment().put("GIT_TERMINAL_PROMPT", "0");
        if (input != null) {
            builder.redirectInput(input.toFile());
        }
        Process process = builder.start();
        try {
            if (input == null) {
                process.getOutputStream().close();
            }
            if (!process.waitFor(60, TimeUnit.SECONDS)) {
                throw new IOException("Git operation timed out: " + arguments.get(0));
            }
            if (process.exitValue() != 0) {
                String message = "Git " + arguments.get(0) + " failed (exit "
                        + process.exitValue() + "): " + Files.readString(stderr).strip();
                if (arguments.get(0).equals("rev-parse")) {
                    throw new IllegalArgumentException(message);
                }
                throw new IOException(message);
            }
            return stdout;
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IOException("Git operation was interrupted", exception);
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                try {
                    process.waitFor(5, TimeUnit.SECONDS);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private String text(Path file) throws IOException {
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(Files.readAllBytes(file))).toString();
    }

    @Override
    public void close() throws IOException {
        try (var walk = Files.walk(temporary)) {
            for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.delete(path);
            }
        }
    }
}
