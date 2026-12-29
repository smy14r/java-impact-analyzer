package dev.changeimpact;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GitComparisonTest {
    @TempDir
    Path project;

    @BeforeEach
    void setup() throws Exception {
        git("init", "--initial-branch=main");
        write("src/main/java/Utility.java", "class Utility {}");
        write("src/main/java/Client.java", "class Client { Utility value; }");
        write("src/test/java/ClientTest.java", "class ClientTest {}");
        commit("baseline");
        git("tag", "before");
    }

    String git(String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("git", "-C", project.toString(),
                "-c", "user.name=Fixture", "-c", "user.email=fixture@example.test"));
        command.addAll(List.of(arguments));
        Path output = Files.createTempFile("change-impact-git-test-", ".txt");
        Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try {
            assertTrue(process.waitFor(15, TimeUnit.SECONDS), "Fixture Git operation timed out");
            String result = Files.readString(output);
            assertEquals(0, process.exitValue(), result);
            return result.strip();
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
            Files.deleteIfExists(output);
        }
    }

    void write(String relative, String source) throws IOException {
        Path path = project.resolve(relative);
        Files.createDirectories(path.getParent());
        Files.writeString(path, source);
    }

    void commit(String message) throws Exception {
        git("add", "--all");
        git("commit", "-m", message + "\n\nCo-authored-by: Copilot <223556219+Copilot@users.noreply.github.com>");
    }

    CliTest.Result compare(String from, String to) {
        return new CliTest().run("impact", "--project", project.toString(), "--from", from,
                "--to", to, "--format", "json");
    }

    Model.Impact impact(CliTest.Result result) throws IOException {
        assertEquals(0, result.code(), result.error());
        return Json.MAPPER.treeToValue(Json.MAPPER.readTree(result.output()).get("result"), Model.Impact.class);
    }

    @Test
    void comparesNamedCommitsAndExcludesStagedUnstagedAndUntrackedSources() throws Exception {
        write("src/main/java/Utility.java", "class Utility { int changed; }");
        commit("change utility");
        String before = git("rev-parse", "before^{commit}");
        String after = git("rev-parse", "HEAD");
        Model.Impact clean = impact(compare("before", "HEAD"));
        assertEquals(List.of("Client", "Utility"), clean.affected());
        assertEquals(List.of("Utility"), clean.changes().stream().map(Model.Change::type).toList());
        assertEquals(before, clean.git().fromCommit());
        assertEquals(after, clean.git().toCommit());
        assertFalse(clean.git().uncommittedIncluded());
        write("src/main/java/Utility.java", "class Utility { Missing staged; }");
        git("add", "--", "src/main/java/Utility.java");
        write("src/main/java/Client.java", "class Client { Missing unstaged; }");
        write("src/main/java/Untracked.java", "class Untracked { Missing value; }");
        String status = git("status", "--porcelain");
        assertEquals(clean, impact(compare("before", "HEAD")));
        assertEquals(status, git("status", "--porcelain"));
        assertEquals("class Client { Missing unstaged; }", Files.readString(project.resolve("src/main/java/Client.java")));
        CliTest.Result text = new CliTest().run("impact", "--project", project.toString(),
                "--from", "before", "--to", "HEAD");
        assertEquals(0, text.code(), text.error());
        assertTrue(text.output().contains("Uncommitted changes included: false"));
        assertTrue(text.output().contains(after));
    }

    @Test
    void preservesDeletedTypesRemovedEdgesAndBothRenamePaths() throws Exception {
        Files.delete(project.resolve("src/main/java/Utility.java"));
        write("src/main/java/Client.java", "class Client {}");
        commit("remove utility and reference");
        Model.Impact deleted = impact(compare("before", "HEAD"));
        assertEquals(List.of("Client", "Utility"), deleted.affected());
        assertTrue(deleted.changes().stream().anyMatch(change -> change.type().equals("Utility")
                && change.kind().equals("DELETED") && change.oldPath().equals("src/main/java/Utility.java")));
        git("tag", "deleted");
        Files.move(project.resolve("src/main/java/Client.java"), project.resolve("src/main/java/Renamed.java"));
        commit("rename source");
        Model.Impact renamed = impact(compare("deleted", "HEAD"));
        assertEquals(2, renamed.changes().size());
        assertTrue(renamed.changes().stream().anyMatch(change -> change.kind().equals("DELETED")
                && change.oldPath().equals("src/main/java/Client.java")));
        assertTrue(renamed.changes().stream().anyMatch(change -> change.kind().equals("ADDED")
                && change.newPath().equals("src/main/java/Renamed.java")));
    }

    @Test
    void supportsEntireRootDeletionAndAdditionWithoutRequiringWorkspaceRoots() throws Exception {
        Files.delete(project.resolve("src/main/java/Utility.java"));
        Files.delete(project.resolve("src/main/java/Client.java"));
        Files.delete(project.resolve("src/main/java"));
        commit("delete source root");
        Model.Impact removed = impact(compare("before", "HEAD"));
        assertEquals(2, removed.changes().size());
        assertTrue(removed.changes().stream().allMatch(change -> change.kind().equals("DELETED")));
        Model.Impact added = impact(compare("HEAD", "before"));
        assertTrue(added.changes().stream().allMatch(change -> change.kind().equals("ADDED")));
        CliTest.Result invalid = new CliTest().run("impact", "--project", project.toString(),
                "--source-root", "wrong-root", "--from", "before", "--to", "HEAD");
        assertEquals(2, invalid.code());
        assertTrue(invalid.error().contains("absent from both"));
    }

    @Test
    void selectsTestsFromTheCapturedCommitDespiteDirtySourcesAndMovingBranches() throws Exception {
        write("src/main/java/Utility.java", "class Utility { int changed; }");
        commit("change utility");
        String captured = git("rev-parse", "HEAD");
        Path report = project.resolve("impact-report.json");
        CliTest.Result compared = new CliTest().run("impact", "--project", project.toString(), "--from", "before",
                "--to", "main", "--output", report.toString());
        assertEquals(0, compared.code(), compared.error());
        write("src/main/java/Utility.java", "class Utility { int newer; }");
        commit("advance main");
        Files.delete(project.resolve("src/test/java/ClientTest.java"));
        write("src/main/java/Client.java", "class Client { Missing dirty; }");
        Path mapping = project.resolve("mapping.json");
        Files.writeString(mapping, """
                {"schemaVersion":1,"fullSuite":"mvn test","tests":[
                  {"test":"ClientTest","path":"src/test/java/ClientTest.java","types":["Client","Utility"]}
                ]}
                """);
        CliTest.Result result = new CliTest().run("select-tests", "--project", project.toString(),
                "--impact", report.toString(), "--mapping", mapping.toString(), "--format", "json");
        assertEquals(0, result.code(), result.error());
        Model.Selection selected = Json.MAPPER.treeToValue(Json.MAPPER.readTree(result.output()).get("result"),
                Model.Selection.class);
        assertEquals(captured, selected.git().toCommit());
        assertEquals("ClientTest", selected.selectedTests().get(0).test());
        assertFalse(selected.uncertain());
    }

    @Test
    void rejectsMissingRevisionsRepositoriesConflictingModesAndUnsafeOptionLikeRevisions() throws Exception {
        assertEquals(2, compare("does-not-exist", "HEAD").code());
        assertEquals(2, compare("--help", "HEAD").code());
        assertEquals(2, compare("HEAD:src/main/java/Utility.java", "HEAD").code());
        assertEquals(2, new CliTest().run("impact", "--project", project.toString(), "--from", "HEAD").code());
        assertEquals(2, new CliTest().run("impact", "--project", project.toString(), "--from", "HEAD",
                "--to", "HEAD", "--before", "before.json").code());
        assertEquals(2, new CliTest().run("impact", "--project", project.toString(), "--from", "HEAD",
                "--to", "HEAD", "--cache", "cache.json").code());
        assertEquals(2, new CliTest().run("impact", "--project", project.resolve("src").toString(),
                "--from", "HEAD", "--to", "HEAD").code());
        Path nonRepository = Files.createTempDirectory(project.getParent(), "change-impact-not-git-");
        try {
            CliTest.Result result = new CliTest().run("impact", "--project", nonRepository.toString(),
                    "--from", "HEAD", "--to", "HEAD");
            assertEquals(2, result.code());
            assertTrue(result.error().contains("Git rev-parse failed"));
        } finally {
            Files.delete(nonRepository);
        }
        assertEquals(List.of(), impact(compare("HEAD", "HEAD")).changes());
    }

    @Test
    void reportsUnsupportedGitSymlinksAndUnresolvedSourcesWithoutReadingTargets() throws Exception {
        Path external = Files.createTempFile("change-impact-outside-", ".java");
        try {
            Files.writeString(external, "class SecretOutside {}");
            Files.createSymbolicLink(project.resolve("src/main/java/Linked.java"), external);
            write("src/main/java/Utility.java", "class Utility { Missing changed; }");
            commit("add symlink and unresolved reference");
            CliTest.Result result = compare("before", "HEAD");
            assertEquals(3, result.code(), result.error());
            Model.Impact impact = Json.MAPPER.treeToValue(Json.MAPPER.readTree(result.output()).get("result"),
                    Model.Impact.class);
            assertFalse(impact.complete());
            assertTrue(impact.diagnostics().stream().anyMatch(issue -> issue.code().equals("UNSUPPORTED_GIT_ENTRY")));
            assertTrue(impact.diagnostics().stream().anyMatch(issue -> issue.code().equals("UNRESOLVED_REFERENCE")));
            assertFalse(impact.affected().contains("SecretOutside"));
        } finally {
            Files.deleteIfExists(external);
        }
    }

    @Test
    void reportsGitSubmodulesInsteadOfSilentlyDroppingTheirSources() throws Exception {
        String commit = git("rev-parse", "HEAD");
        git("update-index", "--add", "--cacheinfo", "160000," + commit + ",src/main/java/vendor");
        git("commit", "-m", "fixture submodule\n\nCo-authored-by: Copilot <223556219+Copilot@users.noreply.github.com>");
        CliTest.Result result = compare("before", "HEAD");
        assertEquals(3, result.code(), result.error());
        Model.Impact impact = Json.MAPPER.treeToValue(Json.MAPPER.readTree(result.output()).get("result"),
                Model.Impact.class);
        assertTrue(impact.diagnostics().stream().anyMatch(issue -> issue.code().equals("UNSUPPORTED_GIT_ENTRY")
                && issue.path().equals("src/main/java/vendor")));
    }

    @Test
    void readsSpacesTabsAndNewlinesInPathsWithoutGitQuotingOrBatchAmbiguity() throws Exception {
        write("src/main/java/name with spaces.java", "class Spaced {}");
        write("src/main/java/tab\tand\nnewline.java", "class OddPath {}");
        commit("add unusual paths");
        Model.Impact impact = impact(compare("before", "HEAD"));
        assertEquals(List.of("OddPath", "Spaced"), impact.affected());
        assertTrue(impact.changes().stream().anyMatch(change ->
                change.newPath().equals("src/main/java/tab\tand\nnewline.java")));
    }

    @Test
    void returnsAnalysisFailureWhenAResolvedCommitTreeCannotBeRead() throws Exception {
        String tree = git("rev-parse", "HEAD^{tree}");
        Files.delete(project.resolve(".git/objects/" + tree.substring(0, 2) + "/" + tree.substring(2)));
        CliTest.Result result = compare("before", "HEAD");
        assertEquals(1, result.code());
        assertTrue(result.error().contains("Git ls-tree failed"));
        assertEquals("", result.output());
    }
}
