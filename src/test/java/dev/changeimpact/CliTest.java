package dev.changeimpact;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CliTest {
    @TempDir
    Path project;

    record Result(int code, String output, String error) {
    }

    Result run(String... arguments) {
        StringWriter output = new StringWriter();
        StringWriter error = new StringWriter();
        var command = Main.commandLine();
        command.setOut(new PrintWriter(output)).setErr(new PrintWriter(error));
        return new Result(command.execute(arguments), output.toString(), error.toString());
    }

    void fixture() throws IOException {
        Files.createDirectories(project.resolve("src/main/java"));
        Files.writeString(project.resolve("src/main/java/Utility.java"), "class Utility {}");
        Files.writeString(project.resolve("src/main/java/Client.java"), "class Client { Utility value; }");
    }

    @Test
    void runsSnapshotImpactSelectionAndVerificationAsVersionedJson() throws IOException {
        fixture();
        Path snapshot = project.resolve("before.json");
        Result analyze = run("analyze", "--project", project.toString(), "--snapshot", snapshot.toString(),
                "--format", "json");
        assertEquals(0, analyze.code(), analyze.error());
        var document = Json.MAPPER.readTree(analyze.output());
        assertEquals(1, document.path("schemaVersion").asInt());
        assertEquals(2, document.path("result").path("types").size());
        assertTrue(document.path("limitations").size() > 0);
        Files.writeString(project.resolve("src/main/java/Utility.java"), "class Utility { int change; }");
        Path impact = project.resolve("impact.json");
        Result compared = run("impact", "--project", project.toString(), "--before", snapshot.toString(),
                "--output", impact.toString(), "--format", "json");
        assertEquals(0, compared.code(), compared.error());
        Files.writeString(project.resolve("ClientTest.java"), "class ClientTest {}");
        Files.writeString(project.resolve("mapping.json"), """
                {"schemaVersion":1,"fullSuite":"mvn test","tests":[
                  {"test":"ClientTest","path":"ClientTest.java","types":["Client","Utility"]}
                ]}
                """);
        Result selected = run("select-tests", "--project", project.toString(), "--impact", impact.toString(),
                "--mapping", project.resolve("mapping.json").toString(), "--format", "json");
        assertEquals(0, selected.code(), selected.error());
        assertEquals("ClientTest", Json.MAPPER.readTree(selected.output())
                .path("result").path("selectedTests").get(0).path("test").asText());
        Result verified = run("verify-incremental", "--project", project.toString(), "--format", "json");
        assertEquals(0, verified.code(), verified.error());
        assertTrue(Json.MAPPER.readTree(verified.output()).path("result").path("equivalent").asBoolean());
        assertEquals(0, Json.MAPPER.readTree(verified.output()).path("statistics").path("filesParsed").asInt());
    }

    @Test
    void returnsDistinctExitCodesAndKeepsDiagnosticsInBothOutputFormats() throws IOException {
        assertEquals(2, run("impact").code());
        assertEquals(2, run("analyze", "--project", project.resolve("missing").toString()).code());
        fixture();
        Files.writeString(project.resolve("src/main/java/Broken.java"), "class Broken { Missing value; }");
        Result text = run("analyze", "--project", project.toString());
        assertEquals(3, text.code());
        assertTrue(text.output().contains("UNRESOLVED_REFERENCE"));
        assertTrue(text.output().contains("LIMITATION"));
        Result json = run("analyze", "--project", project.toString(), "--format", "json");
        assertEquals(3, json.code());
        assertTrue(Json.MAPPER.readTree(json.output()).path("result").path("diagnostics").size() > 0);
        Path blocked = project.resolve("not-a-directory");
        Files.writeString(blocked, "blocked");
        assertEquals(1, run("analyze", "--project", project.toString(), "--cache",
                blocked.resolve("cache.json").toString()).code());
    }

    @Test
    void rejectsCorruptSnapshotsAndProducesStableSemanticJson() throws IOException {
        fixture();
        Result first = run("analyze", "--project", project.toString(), "--format", "json");
        Result second = run("analyze", "--project", project.toString(), "--format", "json");
        assertEquals(Json.MAPPER.readTree(first.output()).get("result"),
                Json.MAPPER.readTree(second.output()).get("result"));
        Path corrupt = project.resolve("corrupt.json");
        Files.writeString(corrupt, "{}");
        Result result = run("impact", "--project", project.toString(), "--before", corrupt.toString());
        assertEquals(2, result.code());
        assertTrue(result.error().contains("ERROR"));
    }
}
