package dev.changeimpact;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

public record Configuration(Path project, List<String> sourceRoots, List<Path> classpath) {
    public Configuration {
        project = project.toAbsolutePath().normalize();
        sourceRoots = List.copyOf(sourceRoots);
        classpath = List.copyOf(classpath);
    }

    public void validate() throws IOException {
        validateInputs();
        for (String source : sourceRoots) {
            Path root = project.resolve(source).normalize();
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)
                    || !project.toRealPath().resolve(project.relativize(root)).equals(root.toRealPath())) {
                throw new IllegalArgumentException("Invalid repository-relative source root: " + source);
            }
        }
    }

    public void validateInputs() throws IOException {
        if (!Files.isDirectory(project) || Files.isSymbolicLink(project)) {
            throw new IllegalArgumentException("Project must be an existing, non-symlink directory: " + project);
        }
        if (sourceRoots.isEmpty()) {
            throw new IllegalArgumentException("Configure at least one source root");
        }
        List<Path> roots = new ArrayList<>();
        for (String source : sourceRoots) {
            Path root = project.resolve(source).normalize();
            if (source.isBlank() || Path.of(source).isAbsolute() || !root.startsWith(project)) {
                throw new IllegalArgumentException("Invalid repository-relative source root: " + source);
            }
            for (Path previous : roots) {
                if (root.startsWith(previous) || previous.startsWith(root)) {
                    throw new IllegalArgumentException("Source roots must not overlap: " + source);
                }
            }
            roots.add(root);
        }
        for (Path jar : classpath) {
            if (!Files.isRegularFile(jar) || !jar.toString().endsWith(".jar")) {
                throw new IllegalArgumentException("Classpath entries must be existing JAR files: " + jar);
            }
        }
    }

    public String fingerprint() throws IOException {
        Map<String, Object> inputs = new TreeMap<>();
        inputs.put("analyzer", "0.1.0/schema-1/javaparser-3.27.1");
        inputs.put("languageLevel", "JAVA_17");
        inputs.put("roots", sourceRoots.stream().map(root -> Path.of(root).normalize().toString())
                .sorted().toList());
        inputs.put("jdk", System.getProperty("java.runtime.version"));
        inputs.put("vendor", System.getProperty("java.vendor"));
        Path release = Path.of(System.getProperty("java.home"), "release");
        inputs.put("jdkRelease", Json.hash(Files.readAllBytes(release)));
        List<String> jars = new ArrayList<>();
        for (Path jar : classpath) {
            jars.add(jar.toAbsolutePath().normalize() + ":" + Json.hash(Files.readAllBytes(jar)));
        }
        inputs.put("classpath", jars);
        return Json.hashObject(inputs);
    }

    public Path resolveProjectFile(String relative) throws IOException {
        if (relative == null || relative.isBlank() || Path.of(relative).isAbsolute()) {
            throw new IllegalArgumentException("Expected a repository-relative file path");
        }
        Path file = project.resolve(relative).normalize();
        if (!file.startsWith(project) || !Files.isRegularFile(file)
                || !file.toRealPath().startsWith(project.toRealPath())) {
            throw new IllegalArgumentException("Invalid or missing repository file: " + relative);
        }
        return file;
    }

    static String relative(Path project, Path file) {
        return project.relativize(file).toString().replace('\\', '/');
    }

    static String sourceHash(String source) {
        return Json.hash(source.getBytes(StandardCharsets.UTF_8));
    }
}
