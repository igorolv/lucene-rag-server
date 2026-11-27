package ru.it_spectrum.ai.rag.mcp.cli;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.it_spectrum.ai.rag.mcp.TestKnowledge;
import ru.it_spectrum.ai.rag.mcp.config.RagMcpProperties;
import ru.it_spectrum.ai.rag.mcp.index.IndexStore;
import ru.it_spectrum.ai.rag.mcp.index.Manifest;
import ru.it_spectrum.ai.rag.mcp.ingest.StepRegistry;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.it_spectrum.ai.rag.mcp.TestKnowledge.API;
import static ru.it_spectrum.ai.rag.mcp.TestKnowledge.DOCS;

class CommandsTest {

    @TempDir
    Path dataDir;

    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private final PrintStream out = new PrintStream(bytes, true, StandardCharsets.UTF_8);

    private String output() {
        return bytes.toString(StandardCharsets.UTF_8);
    }

    private RagMcpProperties properties() {
        return new RagMcpProperties(dataDir.toString(), null);
    }

    private int index(String... args) {
        return RagIndexCommand.run(args, properties(), StepRegistry.builtIn(), null, out, name -> null, "test");
    }

    private int search(String... args) {
        return RagSearchCommand.run(args, properties(), out);
    }

    @Test
    void indexBuildsOneIndexOrAll() throws IOException {
        TestKnowledge.writeIndexesFile(dataDir);

        assertThat(index(DOCS)).isZero();
        assertThat(output()).contains("Index " + DOCS, "files 3, documents 3", "RESULT: OK (1 index built)");
        assertThat(new IndexStore(dataDir).built()).extracting(Manifest::name).containsExactly(DOCS);

        assertThat(index("--all")).isZero();
        assertThat(output()).contains("RESULT: OK (2 indexes built)");
        assertThat(new IndexStore(dataDir).built()).extracting(Manifest::name).containsExactly(API, DOCS);
    }

    @Test
    void anImportProblemIsReportedAndFailsABuildOfAll() throws IOException {
        Path file = TestKnowledge.writeIndexesFile(dataDir);
        String json = Files.readString(file);
        Files.writeString(file, json.replaceFirst("\\{", "{\"import\": [\"absent/rag-indexes.json\"],"));

        assertThat(index(DOCS)).isZero();
        assertThat(output()).contains("IMPORT: import[0]: ", "does not exist", "RESULT: OK (1 index built)");

        assertThat(index("--all")).isEqualTo(2);
        assertThat(output()).contains("RESULT: FAILED (2 indexes built; 1 import problem)");
        assertThat(new IndexStore(dataDir).built()).extracting(Manifest::name).containsExactly(API, DOCS);
    }

    @Test
    void rebuildingReplacesTheIndexAndLeavesNoBuildDirectory() throws IOException {
        TestKnowledge.writeIndexesFile(dataDir);
        assertThat(index(DOCS)).isZero();
        Files.writeString(dataDir.resolve(DOCS).resolve("stale.txt"), "left by the previous build");

        assertThat(index(DOCS)).isZero();

        assertThat(dataDir.resolve(DOCS).resolve("stale.txt")).doesNotExist();
        try (var children = Files.list(dataDir)) {
            assertThat(children.map(p -> p.getFileName().toString()))
                    .containsExactlyInAnyOrder("indexes.json", DOCS);
        }
    }

    @Test
    void indexReportsUsageAndConfigurationProblems() throws IOException {
        assertThat(index()).isEqualTo(2);
        assertThat(output()).contains("Usage:");
        assertThat(index("--help")).isZero();

        assertThat(index("--all")).isEqualTo(2);
        assertThat(output()).contains("no indexes in").doesNotContain("NOTICE:");

        Files.writeString(dataDir.resolve("collections.json"), "{\"collections\": {}}");
        assertThat(index("--all")).isEqualTo(2);
        assertThat(output()).contains("NOTICE: " + dataDir.resolve("collections.json") + " is not read: "
                + "rename it to indexes.json", "no indexes in");
        Files.delete(dataDir.resolve("collections.json"));

        TestKnowledge.writeIndexesFile(dataDir);
        assertThat(index("unknown")).isEqualTo(2);
        assertThat(output()).contains("'unknown' is not in", DOCS);

        Files.writeString(dataDir.resolve("indexes.json"),
                "{\"indexes\": {\"gone\": {\"sources\": [{\"path\": \"missing-dir\"}]},"
                        + " \"odd\": {\"sources\": [{\"path\": \"a\", \"format\": \"docx\"}]}}}");
        assertThat(index("gone")).isEqualTo(4);
        assertThat(output()).contains("Source path does not exist");
        assertThat(dataDir.resolve("gone")).doesNotExist();
        assertThat(index("odd")).isEqualTo(2);
        assertThat(output()).contains("format \"docx\" is not supported");
    }

    @Test
    void previewPrintsRecordsAndWritesNothing() throws IOException {
        TestKnowledge.writeIndexesFile(dataDir, true);

        assertThat(index("--preview", DOCS)).isZero();

        String output = output();
        assertThat(output).contains("Preview " + DOCS + ": nothing is embedded or written",
                "articles (markdown)", "playbooks (markdown)", "files 2, documents 2, records ",
                "longest record ", "fields: ", "breadcrumb: ", "text, ",
                "total: files 3, documents 3", "RESULT: OK (1 index previewed; nothing written)");
        assertThat(output).doesNotContain("vectors:");
        try (var children = Files.list(dataDir)) {
            assertThat(children.map(p -> p.getFileName().toString())).containsExactly("indexes.json");
        }
    }

    @Test
    void previewSpreadsItsRecordsOverTheFiles() throws IOException {
        TestKnowledge.writeIndexesFile(dataDir);

        assertThat(index("--records", "2", "--preview", DOCS)).isZero();

        List<String> documents = output().lines().filter(line -> line.startsWith("      document: ")).toList();
        // Two articles give one record each, the single playbook gives two.
        assertThat(documents).hasSize(4);
        assertThat(documents.get(0)).isNotEqualTo(documents.get(1));
        assertThat(documents.get(2)).isEqualTo(documents.get(3));
        assertThat(output().lines().filter(line -> line.startsWith("    record "))).hasSize(4);
    }

    @Test
    void previewReportsUsageAndProblemsAsABuildDoes() throws IOException {
        TestKnowledge.writeIndexesFile(dataDir);
        assertThat(index("--records", "2", DOCS)).isEqualTo(2);
        assertThat(output()).contains("Usage:");
        assertThat(index("--preview", "--records", "51", DOCS)).isEqualTo(2);
        assertThat(index("--preview", "--records", "x", DOCS)).isEqualTo(2);
        assertThat(index("--preview", "--verbose", DOCS)).isEqualTo(2);

        assertThat(index("--preview", "--records", "0", "--all")).isZero();
        assertThat(output()).contains("RESULT: OK (2 indexes previewed; nothing written)")
                .doesNotContain("    record ");

        Files.writeString(dataDir.resolve("indexes.json"),
                "{\"indexes\": {\"gone\": {\"sources\": [{\"path\": \"missing-dir\"}]},"
                        + " \"twice\": {\"sources\": [{\"path\": \"" + TestKnowledge.root().toString().replace('\\', '/')
                        + "/articles\", \"map\": {\"id\": \"same\"}}]}}}");
        assertThat(index("--preview", "gone")).isEqualTo(4);
        assertThat(output()).contains("Source path does not exist");
        assertThat(index("--preview", "twice")).isEqualTo(2);
        assertThat(output()).contains("Two records share the id 'same'");
    }

    @Test
    void anUnknownKeyIsAWarningThatFailsNothing() throws IOException {
        Path file = TestKnowledge.writeIndexesFile(dataDir);
        Files.writeString(file, Files.readString(file).replaceFirst("\\{\"path\"", "{\"exlude\": \"x\", \"path\""));

        assertThat(index(DOCS)).isZero();
        assertThat(output()).contains("WARNING: " + file + ": indexes." + DOCS + ".sources[0]: unknown key "
                + "\"exlude\" is ignored; did you mean \"exclude\"?", "RESULT: OK (1 index built)");
        assertThat(index("--preview", DOCS)).isZero();
        assertThat(output().lines().filter(line -> line.startsWith("WARNING: "))).hasSize(2);
    }

    @Test
    void searchPrintsHitsWithTheirSource() throws IOException {
        TestKnowledge.build(dataDir);

        assertThat(search(DOCS + "," + API, "ручная", "привязка", "--limit", "2")).isZero();

        assertThat(output())
                .contains("1. Платежи › Привязка к счёту")
                .contains("id: " + DOCS + "/article.billing.payments#привязка-к-счёту   source: payments.md")
                .contains("### **Ручная** **привязка**")
                .containsPattern("RESULT: OK \\(\\d+ found, 2 shown, lexical\\)");

        assertThat(search(DOCS, "ручная", "привязка", "--per-document", "3", "--limit", "3")).isZero();
        assertThat(output()).containsPattern("RESULT: OK \\(\\d+ found, 3 shown, lexical\\)");
    }

    @Test
    void searchAcceptsFiltersWithoutAQuery() throws IOException {
        TestKnowledge.build(dataDir);

        assertThat(search(DOCS, "--filter", "kind=playbook")).isZero();

        assertThat(output()).contains("Платёж не привязался к счёту › Симптом").doesNotContain("Возвраты");

        assertThat(search(DOCS, "--filter-expression", "tags in ['refunds'] && kind == 'article'")).isZero();
        String second = output().substring(output().indexOf("RESULT: OK") + 1);
        assertThat(second).contains("Возвраты").doesNotContain("Платёж не привязался");
    }

    @Test
    void searchReportsUsageAndUnknownNames() throws IOException {
        assertThat(search()).isEqualTo(2);
        assertThat(search(DOCS)).isEqualTo(2);
        assertThat(search(DOCS, "x", "--limit", "many")).isEqualTo(2);
        assertThat(search(DOCS, "x", "--per-document", "many")).isEqualTo(2);
        assertThat(search(DOCS, "--lookup", "x", "--per-document", "many")).isEqualTo(2);
        assertThat(search(DOCS, "--lookup", "x", "--mode", "lexical")).isEqualTo(2);
        assertThat(output()).contains("Usage:");

        TestKnowledge.build(dataDir);
        assertThat(search("nope", "x")).isEqualTo(2);
        assertThat(output()).contains("Unknown index 'nope'");
        assertThat(search(DOCS, "x", "--filter", "colour=red")).isEqualTo(2);
        assertThat(output()).contains("Unknown filter field 'colour'");
        assertThat(search(DOCS, "--filter-expression", "kind ==")).isEqualTo(2);
        assertThat(output()).contains("not a filter expression");
        assertThat(search(DOCS, "--lookup", "x", "--filter-expression", "kind == 'a'")).isEqualTo(2);
    }
}
