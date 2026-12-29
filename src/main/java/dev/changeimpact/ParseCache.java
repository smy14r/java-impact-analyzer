package dev.changeimpact;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

final class ParseCache implements AutoCloseable {
    record Entry(String sourceHash, String astHash, String ast, List<Model.Diagnostic> diagnostics) {
        boolean valid() {
            return sourceHash != null && diagnostics != null && astHash != null
                    && ast != null && astHash.equals(Configuration.sourceHash(ast))
                    && (!ast.isEmpty() || diagnostics.stream()
                            .anyMatch(diagnostic -> diagnostic.code().equals("SYNTAX_ERROR")));
        }
    }

    record Document(int version, String project, String fingerprint, Map<String, Entry> entries) {
    }

    private final Path path;
    private final String project;
    private final String fingerprint;
    private final FileChannel channel;
    private final FileLock lock;
    private final Map<String, Entry> entries = new TreeMap<>();
    private final List<String> diagnostics = new ArrayList<>();
    private boolean compatible;

    private ParseCache(Path path, Configuration configuration, String fingerprint,
                       FileChannel channel, FileLock lock) {
        this.path = path;
        this.project = configuration.project().toString();
        this.fingerprint = fingerprint;
        this.channel = channel;
        this.lock = lock;
    }

    static ParseCache open(Path path, Configuration configuration, String fingerprint) throws IOException {
        Path absolute = path.toAbsolutePath().normalize();
        Files.createDirectories(absolute.getParent());
        FileChannel channel = FileChannel.open(absolute.resolveSibling(absolute.getFileName() + ".lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock lock;
        try {
            lock = channel.tryLock();
        } catch (OverlappingFileLockException exception) {
            channel.close();
            throw new IOException("Another cache writer is active: " + absolute, exception);
        } catch (IOException exception) {
            channel.close();
            throw exception;
        }
        if (lock == null) {
            channel.close();
            throw new IOException("Another cache writer is active: " + absolute);
        }
        ParseCache cache = new ParseCache(absolute, configuration, fingerprint, channel, lock);
        try {
            cache.load();
            return cache;
        } catch (IOException | RuntimeException exception) {
            cache.close();
            throw exception;
        }
    }

    private void load() throws IOException {
        if (!Files.exists(path)) {
            return;
        }
        Document document;
        try {
            document = Json.read(path, Document.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException exception) {
            diagnostics.add("Discarded corrupt parse cache: " + exception.getOriginalMessage());
            return;
        }
        if (document == null || document.entries() == null) {
            diagnostics.add("Discarded corrupt parse cache: missing entries");
            return;
        }
        if (document.version() != Model.SCHEMA_VERSION || !project.equals(document.project())
                || !fingerprint.equals(document.fingerprint())) {
            diagnostics.add("Discarded incompatible parse cache (version, project, or resolution inputs changed)");
            return;
        }
        if (document.entries().values().stream().anyMatch(entry -> entry == null || !entry.valid())) {
            diagnostics.add("Discarded corrupt parse cache: invalid entry checksum or metadata");
            return;
        }
        entries.putAll(document.entries());
        compatible = true;
    }

    Entry get(String file, String hash) {
        Entry entry = entries.get(file);
        return entry != null && hash.equals(entry.sourceHash()) ? entry : null;
    }

    void diagnostic(String message) {
        diagnostics.add(message);
    }

    List<String> diagnostics() {
        return List.copyOf(diagnostics);
    }

    void publish(Map<String, Entry> current) throws IOException {
        if (!compatible || !entries.equals(current)) {
            Json.writeAtomic(path, new Document(Model.SCHEMA_VERSION, project, fingerprint, current));
        }
    }

    @Override
    public void close() throws IOException {
        try {
            lock.release();
        } finally {
            channel.close();
        }
    }
}
