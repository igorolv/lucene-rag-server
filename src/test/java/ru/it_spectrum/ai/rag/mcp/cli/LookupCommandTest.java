package ru.it_spectrum.ai.rag.mcp.cli;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.it_spectrum.ai.rag.mcp.TestKnowledge;
import ru.it_spectrum.ai.rag.mcp.config.RagMcpProperties;
import ru.it_spectrum.ai.rag.mcp.ingest.StepRegistry;
import ru.it_spectrum.ai.rag.mcp.search.LookupTestData;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class LookupCommandTest {

    @TempDir
    static Path dataDir;

    static RagMcpProperties properties;

    @BeforeAll
    static void build() throws IOException {
        Path file = LookupTestData.writeIndexesFile(dataDir);
        properties = new RagMcpProperties(dataDir.toString(), file.toString());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int code = RagIndexCommand.run(new String[]{"--all"}, properties, StepRegistry.builtIn(), null,
                new PrintStream(out, true, StandardCharsets.UTF_8), name -> null, "test");
        assertThat(code).as(out.toString(StandardCharsets.UTF_8)).isZero();
    }

    private static String search(int expectedCode, String... args) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int code = RagSearchCommand.run(args, properties, new PrintStream(out, true, StandardCharsets.UTF_8));
        String text = out.toString(StandardCharsets.UTF_8);
        assertThat(code).as(text).isEqualTo(expectedCode);
        return text;
    }

    @Test
    void lookupPrintsTheRecordsWithTheValue() {
        assertThat(search(0, LookupTestData.CATALOGS, "--lookup", "2003"))
                .contains("Очередь разбора", "RESULT: OK (1 found, 1 shown)");
        assertThat(search(0, LookupTestData.CATALOGS, "--lookup", "nothing-like-this"))
                .contains("RESULT: OK (0 found, 0 shown)");
    }

    @Test
    void lookupTakesNoQueryOrModeAndNeedsKeys() {
        assertThat(search(2, LookupTestData.CATALOGS, "words", "--lookup", "2003")).contains("Usage:");
        assertThat(search(2, LookupTestData.CATALOGS, "--lookup", "2003", "--mode", "lexical")).contains("Usage:");
        assertThat(search(2, LookupTestData.NOTES, "--lookup", "2003")).contains("has no key fields");
    }

    @Test
    void lookupAcceptsFiltersAndExpressionsTogether() {
        assertThat(search(0, LookupTestData.CATALOGS, "--lookup", "2003", "--filter", "id=2003"))
                .contains("RESULT: OK (1 found, 1 shown)");
        assertThat(search(0, LookupTestData.CATALOGS, "--lookup", "2003", "--filter-expression", "id == '2003'"))
                .contains("RESULT: OK (1 found, 1 shown)");
        assertThat(search(0, LookupTestData.CATALOGS, "--lookup", "2003", "--filter", "id=2003",
                "--filter-expression", "id == 'other'" )).contains("RESULT: OK (0 found, 0 shown)");
        assertThat(search(2, LookupTestData.CATALOGS, "--lookup", "2003", "--filter", "unknown=x"))
                .contains("Unknown filter field");
        assertThat(search(2, LookupTestData.CATALOGS, "--lookup", "2003", "--filter-expression", "id =="))
                .contains("not a filter expression");
    }

    @Test
    void lookupHonorsPerDocumentFlag(@TempDir Path dir) throws IOException {
        String root = TestKnowledge.root().toString().replace('\\', '/');
        Path file = dir.resolve("indexes.json");
        Files.writeString(file, """
                {"indexes": {
                  "articles@billing": {"sources": [
                    {"path": "%s/articles", "map": {"keys": ["tables"]}}
                  ]}
                }}
                """.formatted(root));
        var props = new RagMcpProperties(dir.toString(), file.toString());
        var indexOut = new ByteArrayOutputStream();
        assertThat(RagIndexCommand.run(new String[]{"--all"}, props, StepRegistry.builtIn(), null,
                new PrintStream(indexOut, true, StandardCharsets.UTF_8), name -> null, "test")).isZero();

        var out1 = new ByteArrayOutputStream();
        assertThat(RagSearchCommand.run(new String[]{"articles@billing", "--lookup", "PAYMENT"},
                props, new PrintStream(out1, true, StandardCharsets.UTF_8))).isZero();
        assertThat(out1.toString(StandardCharsets.UTF_8)).contains("RESULT: OK (7 found, 2 shown)");

        var out2 = new ByteArrayOutputStream();
        assertThat(RagSearchCommand.run(new String[]{"articles@billing", "--lookup", "PAYMENT", "--per-document", "2"},
                props, new PrintStream(out2, true, StandardCharsets.UTF_8))).isZero();
        assertThat(out2.toString(StandardCharsets.UTF_8)).contains("RESULT: OK (7 found, 4 shown)");

        var outBad = new ByteArrayOutputStream();
        assertThat(RagSearchCommand.run(new String[]{"articles@billing", "--lookup", "PAYMENT", "--per-document", "0"},
                props, new PrintStream(outBad, true, StandardCharsets.UTF_8))).isEqualTo(2);
        assertThat(outBad.toString(StandardCharsets.UTF_8)).contains("perDocument");
    }
}
