package ru.it_spectrum.ai.rag.mcp.cli;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.it_spectrum.ai.rag.mcp.TestKnowledge;
import ru.it_spectrum.ai.rag.mcp.definition.IndexDefinition;
import ru.it_spectrum.ai.rag.mcp.definition.IndexesLoader;
import ru.it_spectrum.ai.rag.mcp.config.RagMcpProperties;
import ru.it_spectrum.ai.rag.mcp.embedding.EmbeddingModels;
import ru.it_spectrum.ai.rag.mcp.embedding.FakeEmbeddingModel;
import ru.it_spectrum.ai.rag.mcp.eval.QuestionSet;
import ru.it_spectrum.ai.rag.mcp.eval.References;
import ru.it_spectrum.ai.rag.mcp.index.IndexBuilder;
import ru.it_spectrum.ai.rag.mcp.ingest.StepRegistry;
import ru.it_spectrum.ai.rag.mcp.search.SearchHit;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Measures the synthetic question set against a docs index with vectors and a data index. */
class RagEvalCommandTest {

    static final String DOCS = TestKnowledge.DOCS;
    static final String DATA = "data@billing";
    static final String QUEUE = "queue@billing";

    @TempDir
    static Path dataDir;

    static RagMcpProperties properties;
    static EmbeddingModels models;
    static String questions;

    @BeforeAll
    static void build() throws IOException {
        String root = TestKnowledge.root().toString().replace('\\', '/');
        models = FakeEmbeddingModel.models(dataDir, "fake");
        Path file = dataDir.resolve("indexes.json");
        Files.writeString(file, """
                {"models": {"fake": {"type": "fake", "queryPrefix": "query: ", "passagePrefix": "passage: "}},
                 "indexes": {
                  "%s": {"vectors": {"model": "fake"},
                         "sources": [{"path": "%s/articles"}, {"path": "%s/playbooks"}]},
                  "%s": {"sources": [{"path": "%s/data/tables", "include": "*.yaml",
                                      "map": {"text": "{body}", "fields": {"table": "{yaml.table}"}}}]},
                  "%s": {"sources": [{"path": "%s/queue/symptoms.md", "split": {"tableRows": true},
                                      "map": {"title": "{column.2}", "fields": {"number": "{column.1}"}}}]}
                 }}
                """.formatted(DOCS, root, root, DATA, root, QUEUE, root));
        for (IndexDefinition definition : StepRegistry.builtIn().checked(IndexesLoader.load(file, n -> null))) {
            IndexBuilder.build(definition, StepRegistry.builtIn(), models, dataDir, "test");
        }
        properties = new RagMcpProperties(dataDir.toString(), null);
        questions = TestKnowledge.root().resolve("eval").resolve("questions.jsonl").toString();
    }

    private record Run(int code, String out) {
    }

    private static Run eval(String... args) {
        var bytes = new ByteArrayOutputStream();
        int code = RagEvalCommand.run(args, properties, models, new PrintStream(bytes, true, StandardCharsets.UTF_8));
        return new Run(code, bytes.toString(StandardCharsets.UTF_8));
    }

    @Test
    void everyModeOfTheIndexesIsMeasured() {
        Run run = eval(DOCS + "," + DATA + "," + QUEUE, questions, "--ref", "data=table", "--ref", "symptom=number",
                "--details");

        assertThat(run.code()).as(run.out()).isZero();
        assertThat(run.out())
                .contains("Questions: 3 read, 3 measured, 0 left out (0 without references")
                .contains("References that name no record: 1 (spec: 1)")
                .containsPattern("lexical +\\d/3 +\\d/3 +3/3")
                .containsPattern("hybrid +\\d/3")
                .containsPattern("vector +\\d/3")
                .containsPattern("q-0003: lexical \\d+ vector [-\\d]+ hybrid \\d+; names no record: "
                        + "spec:billing-payments/payment-queue")
                .contains("RESULT: OK (3 questions measured in 3 modes, depth 10)");
    }

    @Test
    void withoutTheMappingADataReferenceNamesNoRecord() {
        Run run = eval(DOCS + "," + DATA, questions, "--modes", "lexical");

        assertThat(run.code()).as(run.out()).isZero();
        assertThat(run.out()).contains("(data: 1, spec: 1, symptom: 1)").contains("in 1 mode,");
    }

    @Test
    void anIndexWithVectorsGetsTheVectorModeToo() {
        Run run = eval(DOCS, questions, "--limit", "3");

        assertThat(run.code()).as(run.out()).isZero();
        assertThat(run.out()).containsPattern("vector +\\d/2 +\\d/2 +\\d/2").contains("depth 3)");
    }

    @Test
    void measuresAreGroupedByAKeyOfTheQuestions() {
        Run run = eval(DOCS + "," + DATA + "," + QUEUE, questions, "--ref", "data=table", "--ref", "symptom=number",
                "--modes", "lexical", "--group-by", "type", "--group-by", "subsystem");

        assertThat(run.code()).as(run.out()).isZero();
        assertThat(run.out())
                .containsPattern("type +mode +@1")
                // A question with two values counts in both groups, one without the key in (none).
                .containsPattern("diagnostics +lexical +\\d/1")
                .containsPattern("how-to +lexical +\\d/1")
                .containsPattern("status +lexical +\\d/1")
                .containsPattern("\\(none\\) +lexical +\\d/1")
                .containsPattern("subsystem +mode")
                .containsPattern("billing +lexical +\\d/3 +\\d/3 +3/3");
        assertThat(run.out().indexOf("diagnostics")).isLessThan(run.out().indexOf("how-to"));
        assertThat(run.out().indexOf("status")).isLessThan(run.out().indexOf("(none)"));
        assertThat(eval(DOCS, questions, "--group-by", " ").code()).isEqualTo(2);
    }

    @Test
    void usageAndBadInputAreReported() throws IOException {
        assertThat(eval().code()).isEqualTo(2);
        assertThat(eval(DOCS).code()).isEqualTo(2);
        assertThat(eval(DOCS, questions, "--ref", "data").code()).isEqualTo(2);
        assertThat(eval(DOCS, questions, "--limit", "0").out()).contains("--limit must be from 1 to 100");
        assertThat(eval(DOCS, "missing.jsonl").out()).contains("question file missing.jsonl does not exist");
        assertThat(eval("nope", questions).out()).contains("Unknown index 'nope'");
        assertThat(eval(DATA, questions, "--modes", "vector").out()).contains("no vectors");
        Path bad = dataDir.resolve("bad.jsonl");
        Files.writeString(bad, "{\"id\": \"x\", \"expected\": []}\n");
        Run run = eval(DOCS, bad.toString());
        assertThat(run.code()).isEqualTo(2);
        assertThat(run.out()).contains("bad.jsonl, line 1 has no question");
    }

    @Test
    void aQuestionSetLineNeedsAQuestionAndMayLackTheRest() throws IOException {
        Path file = dataDir.resolve("set.jsonl");
        Files.writeString(file, """
                {"question": "Почему?", "expected": "article.billing.refunds"}

                {"id": 7, "question": " Где? ", "expected": ["a", 5, {"x": 1}, ""]}
                """);

        assertThat(QuestionSet.read(file)).containsExactly(
                new QuestionSet.Question("line 1", "Почему?", List.of("article.billing.refunds")),
                new QuestionSet.Question("7", "Где?", List.of("a", "5")));
        Files.writeString(file, """
                {"question": "Q", "type": ["how-to", 2, {"x": 1}, ""], "subsystem": " ssv ", "meta": {"a": 1}, "no": []}
                """);
        QuestionSet.Question question = QuestionSet.read(file).getFirst();
        assertThat(question.values()).containsOnlyKeys("type", "subsystem");
        assertThat(question.values("type")).containsExactly("how-to", "2");
        assertThat(question.values("subsystem")).containsExactly("ssv");
        assertThat(question.values("origin")).isEmpty();
        Files.writeString(file, "not json\n");
        assertThatThrownBy(() -> QuestionSet.read(file)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("line 1 is not valid JSON");
    }

    @Test
    void questionSetParsesFiltersLookupAndNotExpectedAndRejectsInvalidCombinations() throws IOException {
        Path file = dataDir.resolve("extended.jsonl");
        Files.writeString(file, """
                {"id": "f-1", "filters": {"kind": "article"}, "filterExpression": "tags in ['refunds']", "expected": ["article.billing.refunds"], "notExpected": "article.billing.payments", "subsystem": "billing"}
                {"id": "l-1", "lookup": "PAYMENT", "expected": ["article.billing.payments"], "notExpected": ["playbook.billing.payment-not-matched"], "subsystem": "catalog"}
                {"id": "q-1", "question": "Возврат", "filters": {"subsystem": "billing"}, "expected": ["article.billing.refunds"]}
                """);

        List<QuestionSet.Question> read = QuestionSet.read(file);
        assertThat(read).hasSize(3);

        QuestionSet.Question filterOnly = read.get(0);
        assertThat(filterOnly.isFilterOnly()).isTrue();
        assertThat(filterOnly.isLookup()).isFalse();
        assertThat(filterOnly.question()).isNull();
        assertThat(filterOnly.filters()).containsExactly(Map.entry("kind", "article"));
        assertThat(filterOnly.filterExpression()).isEqualTo("tags in ['refunds']");
        assertThat(filterOnly.notExpected()).containsExactly("article.billing.payments");
        assertThat(filterOnly.values()).containsOnlyKeys("subsystem");

        QuestionSet.Question lookupEntry = read.get(1);
        assertThat(lookupEntry.isLookup()).isTrue();
        assertThat(lookupEntry.isFilterOnly()).isFalse();
        assertThat(lookupEntry.lookup()).isEqualTo("PAYMENT");
        assertThat(lookupEntry.notExpected()).containsExactly("playbook.billing.payment-not-matched");
        assertThat(lookupEntry.values()).containsOnlyKeys("subsystem");

        QuestionSet.Question filteredQuery = read.get(2);
        assertThat(filteredQuery.isLookup()).isFalse();
        assertThat(filteredQuery.isFilterOnly()).isFalse();
        assertThat(filteredQuery.question()).isEqualTo("Возврат");
        assertThat(filteredQuery.filters()).containsExactly(Map.entry("subsystem", "billing"));

        // Invalid combinations and types
        Files.writeString(file, "{\"lookup\": \"2003\", \"question\": \"why\", \"expected\": [\"a\"]}\n");
        assertThatThrownBy(() -> QuestionSet.read(file)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("lookup cannot be combined");

        Files.writeString(file, "{\"lookup\": \"2003\", \"filters\": {\"kind\": \"article\"}, "
                + "\"filterExpression\": \"kind == 'article'\", \"expected\": [\"a\"]}\n");
        var filteredLookup = QuestionSet.read(file).getFirst();
        assertThat(filteredLookup.isLookup()).isTrue();
        assertThat(filteredLookup.filters()).containsEntry("kind", "article");
        assertThat(filteredLookup.filterExpression()).isEqualTo("kind == 'article'");

        Files.writeString(file, "{\"filters\": \"kind=article\", \"expected\": [\"a\"]}\n");
        assertThatThrownBy(() -> QuestionSet.read(file)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("filters must be an object");

        Files.writeString(file, "{\"filters\": {\"kind\": 123}, \"expected\": [\"a\"]}\n");
        assertThatThrownBy(() -> QuestionSet.read(file)).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("filter 'kind' must be a string");
    }

    @Test
    void evalSupportsFiltersFilterExpressionAndFilterOnlyEntries() throws IOException {
        Path file = dataDir.resolve("filters-eval.jsonl");
        Files.writeString(file, """
                {"id": "fq-1", "question": "платёж", "filters": {"kind": "playbook"}, "expected": ["playbook.billing.payment-not-matched"]}
                {"id": "fe-1", "question": "платёж", "filterExpression": "kind == 'article' && tags in ['refunds']", "expected": ["article.billing.refunds"]}
                {"id": "fo-1", "filters": {"kind": "article"}, "filterExpression": "tags == 'refunds'", "expected": ["article.billing.refunds"]}
                """);

        Run run = eval(DOCS, file.toString(), "--details");
        assertThat(run.code()).as(run.out()).isZero();
        assertThat(run.out())
                .contains("Questions: 3 read, 3 measured, 0 left out")
                .containsPattern("lexical +3/3 +3/3 +3/3 +1\\.00 +1\\.00")
                .containsPattern("vector +2/2 +2/2 +2/2 +1\\.00 +1\\.00")
                .containsPattern("hybrid +2/2 +2/2 +2/2 +1\\.00 +1\\.00")
                .contains("fq-1: lexical 1 vector 1 hybrid 1")
                .contains("fe-1: lexical 1 vector 1 hybrid 1")
                .contains("fo-1: lexical 1");
    }

    @Test
    void evalSupportsLookupPerDocumentAndGroupBy(@TempDir Path dir) throws IOException {
        String root = TestKnowledge.root().toString().replace('\\', '/');
        Path indexesFile = dir.resolve("indexes.json");
        Files.writeString(indexesFile, """
                {"indexes": {
                  "articles@billing": {"sources": [
                    {"path": "%1$s/articles", "map": {"keys": ["tables"]}},
                    {"path": "%1$s/playbooks"}
                  ]},
                  "catalogs@billing": {"sources": [
                    {"path": "%1$s/catalogs/messages", "format": "tsv",
                     "map": {"title": "{column.text}", "text": "{column.text} ({column.method})",
                             "fields": {"text": "{column.text}", "method": "{column.method}"},
                             "keys": ["text", "method"]}}
                  ]}
                }}
                """.formatted(root));
        var props = new RagMcpProperties(dir.toString(), indexesFile.toString());
        for (IndexDefinition def : StepRegistry.builtIn().checked(IndexesLoader.load(indexesFile, n -> null))) {
            IndexBuilder.build(def, StepRegistry.builtIn(), dir, "test");
        }

        Path set = dir.resolve("mixed-lookup.jsonl");
        // PAYMENT matches payments.md (4 sections) then refunds.md (3 sections).
        // With perDocument=1, refunds.md is rank 2; with perDocument=2, refunds.md moves to rank 3.
        Files.writeString(set, """
                {"id": "s-1", "question": "оплата не закрыла счёт", "expected": ["playbook.billing.payment-not-matched"], "kind": "search"}
                {"id": "l-1", "lookup": "PAYMENT", "expected": ["article.billing.refunds"], "kind": "lookup"}
                {"id": "l-2", "lookup": "checkAmount", "expected": ["method:checkAmount"], "kind": "lookup"}
                """);

        var out1 = new ByteArrayOutputStream();
        int code1 = RagEvalCommand.run(new String[]{"articles@billing,catalogs@billing", set.toString(),
                        "--group-by", "kind", "--details"},
                props, models, new PrintStream(out1, true, StandardCharsets.UTF_8));
        String text1 = out1.toString(StandardCharsets.UTF_8);
        assertThat(code1).as(text1).isZero();
        assertThat(text1)
                .contains("Questions: 3 read, 3 measured, 0 left out")
                .containsPattern("lexical +\\d/1 +1/1 +1/1")
                .containsPattern("lookup +1/2 +2/2 +2/2")
                .contains("l-1: lookup 2")
                .contains("l-2: lookup 1")
                .containsPattern("lookup +lookup +1/2")
                .containsPattern("search +lexical +\\d/1");

        var out2 = new ByteArrayOutputStream();
        int code2 = RagEvalCommand.run(new String[]{"articles@billing,catalogs@billing", set.toString(),
                        "--modes", "lookup", "--per-document", "2", "--details"},
                props, models, new PrintStream(out2, true, StandardCharsets.UTF_8));
        String text2 = out2.toString(StandardCharsets.UTF_8);
        assertThat(code2).as(text2).isZero();
        assertThat(text2)
                .contains("Questions: 3 read, 2 measured, 1 left out (0 without references, the others with no reference that names a record, 1 not in the selected modes)")
                .contains("s-1: not measured")
                .contains("l-1: lookup 3")
                .contains("l-2: lookup 1");
    }

    @Test
    void evalSupportsFilteredLookup(@TempDir Path dir) throws IOException {
        Path config = ru.it_spectrum.ai.rag.mcp.search.LookupTestData.writeIndexesFile(dir);
        var props = new RagMcpProperties(dir.toString(), config.toString());
        for (var def : StepRegistry.builtIn().checked(IndexesLoader.load(config, n -> null))) {
            IndexBuilder.build(def, StepRegistry.builtIn(), dir, "test");
        }
        Path set = dir.resolve("filtered-lookup.jsonl");
        Files.writeString(set, """
                {"id":"map", "lookup":"2003", "filters":{"id":"2003"}, "expected":["id:2003"]}
                {"id":"expression", "lookup":"2003", "filterExpression":"id == '2003'", "expected":["id:2003"]}
                {"id":"both", "lookup":"2003", "filters":{"id":"2003"}, "filterExpression":"id != 'other'", "expected":["id:2003"]}
                {"id":"excluded", "lookup":"2003", "filters":{"id":"other"}, "notExpected":["id:2003"]}
                """);
        var out = new ByteArrayOutputStream();
        int code = RagEvalCommand.run(new String[]{"catalogs@billing,notes@billing", set.toString(), "--details"},
                props, models, new PrintStream(out, true, StandardCharsets.UTF_8));
        assertThat(code).as(out.toString(StandardCharsets.UTF_8)).isZero();
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("map: lookup 1", "expression: lookup 1",
                "both: lookup 1", "excluded: lookup ok", "Not-expected violations: 0");

        Files.writeString(set, "{\"id\":\"bad\",\"lookup\":\"2003\",\"filters\":{\"unknown\":\"x\"},\"expected\":[\"id:2003\"]}\n");
        out.reset();
        assertThat(RagEvalCommand.run(new String[]{"catalogs@billing", set.toString()}, props, models,
                new PrintStream(out, true, StandardCharsets.UTF_8))).isEqualTo(2);
        assertThat(out.toString(StandardCharsets.UTF_8)).contains("bad:", "Unknown filter field");
    }

    @Test
    void evalTracksNotExpectedViolationsInSummaryAndDetails() throws IOException {
        Path file = dataDir.resolve("not-expected.jsonl");
        Files.writeString(file, """
                {"id": "ne-clean", "question": "отмена платежа", "filters": {"kind": "article"}, "expected": ["article.billing.payments"], "notExpected": ["playbook.billing.payment-not-matched"]}
                {"id": "ne-hit", "question": "возврат платежа", "expected": ["article.billing.refunds"], "notExpected": ["article.billing.payments"]}
                {"id": "ne-only-ok", "filters": {"kind": "playbook"}, "notExpected": ["article.billing.refunds"]}
                {"id": "ne-only-fail", "filters": {"kind": "article"}, "notExpected": ["article.billing.payments"]}
                """);

        Run run = eval(DOCS, file.toString(), "--modes", "lexical", "--details");
        assertThat(run.code()).as(run.out()).isZero();
        assertThat(run.out())
                .contains("Questions: 4 read, 4 measured, 0 left out (0 without references")
                .contains("Not-expected violations: 2 (lexical 2/4)")
                .containsPattern("mode +@1 +@5 +@10 +MRR +recall@10 +fp@10 +ms/query")
                .containsPattern("lexical +2/2 +2/2 +2/2 +1\\.00 +1\\.00 +2/4")
                .containsPattern("ne-clean: lexical 1\\r?\\n")
                .containsPattern("ne-hit: lexical \\d+; notExpected matched: lexical \\[@\\d+ article\\.billing\\.payments\\]")
                .contains("ne-only-ok: lexical ok")
                .containsPattern("ne-only-fail: lexical fail; notExpected matched: lexical \\[@\\d+ article\\.billing\\.payments\\]")
                .contains("RESULT: OK (4 questions measured in 1 mode, depth 10, 2 notExpected violations)");
    }

    @Test
    void referencesNameRecordsByKeyIdPathOrField() {
        SearchHit hit = new SearchHit("c", "menu.tsv#3", "menu.tsv", "t", "b", "menu.tsv", 2, 0f, null, null,
                Map.of("table", List.of("PAYMENT"), "kind", List.of("menu")));
        References refs = new References(Map.of("data", "table"));

        assertThat(refs.matches("menu.tsv", hit)).isTrue();
        assertThat(refs.matches("menu.tsv#3", hit)).isTrue();
        assertThat(refs.matches("catalogs/menu/menu.tsv", hit)).isTrue();
        assertThat(refs.matches("data: payment", hit)).isTrue();
        assertThat(refs.matches("kind:MENU", hit)).isTrue();
        assertThat(refs.matches("data:REFUND", hit)).isFalse();
        assertThat(refs.matches("table-menu.tsv", hit)).isFalse();
        assertThat(refs.matches("symptom:3", hit)).isFalse();
    }
}
