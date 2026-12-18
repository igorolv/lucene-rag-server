package ru.it_spectrum.ai.rag.mcp.search;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.it_spectrum.ai.rag.mcp.TestKnowledge;
import ru.it_spectrum.ai.rag.mcp.definition.IndexDefinition;
import ru.it_spectrum.ai.rag.mcp.definition.IndexesLoader;
import ru.it_spectrum.ai.rag.mcp.config.RagMcpProperties;
import ru.it_spectrum.ai.rag.mcp.index.IndexBuilder;
import ru.it_spectrum.ai.rag.mcp.index.IndexStore;
import ru.it_spectrum.ai.rag.mcp.index.Manifest;
import ru.it_spectrum.ai.rag.mcp.ingest.StepRegistry;
import ru.it_spectrum.ai.rag.mcp.tools.LookupTools;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Exact lookups by the key fields of a catalog index built from the synthetic catalogs. */
class LookupTest {

    static final String CATALOGS = LookupTestData.CATALOGS;
    static final String NOTES = LookupTestData.NOTES;

    @TempDir
    static Path dataDir;

    static IndexStore store;
    static SearchService search;

    @BeforeAll
    static void build() throws IOException {
        Path file = LookupTestData.writeIndexesFile(dataDir);
        StepRegistry registry = StepRegistry.builtIn();
        for (IndexDefinition definition : registry.checked(IndexesLoader.load(file, name -> null))) {
            assertThat(definition.configError()).isNull();
            IndexBuilder.build(definition, registry, dataDir, "test");
        }
        store = new IndexStore(dataDir);
        search = new SearchService(store, new RagMcpProperties(dataDir.toString(), null));
    }

    private static List<String> titles(SearchPage page) {
        return page.hits().stream().map(SearchHit::title).toList();
    }

    @Test
    void rowsOfOneCatalogAreNotLimitedPerDocument() throws IOException {
        SearchPage page = search.search(List.of(CATALOGS), "платежа", null, null, 50, null, null, null);

        assertThat(page.hits()).as("several rows of the same file").hasSizeGreaterThan(1);
        assertThat(page.hits().stream().filter(hit -> hit.document().equals(page.hits().getFirst().document())))
                .hasSizeGreaterThan(1);
    }

    @Test
    void theManifestNamesTheKeysThatRecordsHave() {
        Manifest catalogs = store.manifest(CATALOGS).orElseThrow();
        assertThat(catalogs.keys()).as("a key no record has is left out")
                .containsExactly("constants", "id", "method", "text", "view");
        assertThat(store.manifest(NOTES).orElseThrow().keys()).isEmpty();
    }

    @Test
    void aValueIsFoundInWhicheverKeyFieldHasIt() throws IOException {
        assertThat(titles(search.lookup(List.of(CATALOGS), "2003", null, null, null, null, null)))
                .containsExactly("Очередь разбора");
        assertThat(titles(search.lookup(List.of(CATALOGS), "checkAmount", null, null, null, null, null)))
                .containsExactly("Сумма платежа должна быть больше нуля");
        assertThat(titles(search.lookup(List.of(CATALOGS), "unrecognized", null, null, null, null, null)))
                .as("case is ignored").containsExactly("не распознан");
        assertThat(titles(search.lookup(List.of(CATALOGS), "  Сумма платежа должна быть больше нуля ",
                null, null, null, null, null)))
                .as("a whole text, blanks around it ignored").hasSize(1);
    }

    @Test
    void onlyWholeValuesOfKeyFieldsMatch() throws IOException {
        assertThat(search.lookup(List.of(CATALOGS), "Сумма платежа", null, null, null, null, null).total())
                .as("a part of a value").isZero();
        assertThat(search.lookup(List.of(CATALOGS), "error", null, null, null, null, null).total())
                .as("kind is a field but not a key").isZero();
    }

    @Test
    void indexesWithoutKeysAreSkippedOrRefused() throws IOException {
        assertThat(search.lookup(List.of(CATALOGS, NOTES), "2003", null, null, null, null, null).total()).isEqualTo(1);
        assertThat(search.lookup(null, "2003", null, null, null, null, null).total())
                .as("without names: every index").isEqualTo(1);
        assertThatThrownBy(() -> search.lookup(List.of(NOTES), "2003", null, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("has no key fields", "Indexes with keys: " + CATALOGS);
        assertThatThrownBy(() -> search.lookup(List.of(CATALOGS), " ", null, null, null, null, null))
                .hasMessageContaining("value is required");
        assertThatThrownBy(() -> search.lookup(List.of("absent@billing"), "x", null, null, null, null, null))
                .hasMessageContaining("Unknown index");
    }

    @Test
    void aPageHoldsAtMostTheLimit() throws IOException {
        SearchPage page = search.lookup(List.of(CATALOGS), "ValidationException", null, null, 1, null, null);
        assertThat(page.total()).as("call is not a key").isZero();
        SearchPage menu = search.lookup(List.of(CATALOGS), "billing-payments", null, null, 1, null, null);
        assertThat(menu.hits()).extracting(SearchHit::title).containsExactly("Платежи");
        assertThat(menu.nextOffset()).isNull();
    }

    @Test
    void aKeyThatIsNotAFieldNameIsAConfigurationError(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("indexes.json");
        Files.writeString(file, "{\"indexes\": {\"c\": {\"sources\": [{\"path\": \"a\","
                + " \"map\": {\"keys\": [\"bad name\"]}}]}}}");

        assertThat(StepRegistry.builtIn().checked(IndexesLoader.load(file, n -> null)).getFirst().configError())
                .contains("map.keys", "\"bad name\" is not a field name");
    }

    @Test
    void lookupCollapsesMultiSectionDocumentsByDefaultAndHonorsPerDocument(@TempDir Path dir) throws IOException {
        String root = TestKnowledge.root().toString().replace('\\', '/');
        Path file = dir.resolve("indexes.json");
        Files.writeString(file, """
                {"indexes": {
                  "articles@billing": {"sources": [
                    {"path": "%1$s/articles", "map": {"keys": ["tables"]}}
                  ]},
                  "rows@billing": {"sources": [
                    {"path": "%1$s/catalogs/messages", "format": "tsv",
                     "map": {"title": "{column.text}", "text": "{column.text} ({column.method})",
                             "fields": {"kind": "{column.kind}", "method": "{column.method}"},
                             "keys": ["kind", "method"]}}
                  ]}
                }}
                """.formatted(root));
        StepRegistry registry = StepRegistry.builtIn();
        for (IndexDefinition definition : registry.checked(IndexesLoader.load(file, n -> null))) {
            assertThat(definition.configError()).isNull();
            IndexBuilder.build(definition, registry, dir, "test");
        }
        SearchService service = new SearchService(new IndexStore(dir), new RagMcpProperties(dir.toString(), null));

        // 4 sections of payments.md + 3 sections of refunds.md = 7 records matching PAYMENT.
        SearchPage collapsed = service.lookup(List.of("articles@billing"), "payment", null, null, 50, null, null);
        assertThat(collapsed.total()).isEqualTo(7);
        assertThat(collapsed.hits()).hasSize(2);
        assertThat(collapsed.hits()).extracting(SearchHit::document)
                .containsExactly("article.billing.payments", "article.billing.refunds");
        assertThat(collapsed.hits()).extracting(SearchHit::ordinal).containsExactly(0, 0);
        assertThat(collapsed.nextOffset()).isNull();

        SearchPage twoPerDoc = service.lookup(List.of("articles@billing"), "PAYMENT", null, null, 50, null, 2);
        assertThat(twoPerDoc.total()).isEqualTo(7);
        assertThat(twoPerDoc.hits()).hasSize(4);
        assertThat(twoPerDoc.hits().stream().collect(Collectors.groupingBy(SearchHit::document, Collectors.counting()))
                .values()).containsExactlyInAnyOrder(2L, 2L);
        assertThat(twoPerDoc.hits()).extracting(SearchHit::ordinal).containsExactly(0, 1, 0, 1);

        SearchPage all = service.lookup(List.of("articles@billing"), "PAYMENT", null, null, 50, null, 50);
        assertThat(all.hits()).hasSize(7);

        SearchPage page1 = service.lookup(List.of("articles@billing"), "PAYMENT", null, null, 1, null, null);
        SearchPage page2 = service.lookup(List.of("articles@billing"), "PAYMENT", null, null, 1, page1.nextOffset(), null);
        assertThat(page1.total()).isEqualTo(7);
        assertThat(page1.hits()).extracting(SearchHit::document).containsExactly("article.billing.payments");
        assertThat(page1.nextOffset()).isEqualTo(1);
        assertThat(page2.hits()).extracting(SearchHit::document).containsExactly("article.billing.refunds");
        assertThat(page2.nextOffset()).isNull();

        // Standalone catalog rows are not collapsed at the default perDocument = 1.
        SearchPage rows = service.lookup(List.of("rows@billing"), "error", null, null, 50, null, null);
        assertThat(rows.total()).isEqualTo(3);
        assertThat(rows.hits()).hasSize(3);

        // LookupTools forwards perDocument symmetrically to SearchTools and includes fields on hits.
        LookupTools tools = new LookupTools(service);
        var defaultHits = tools.lookup("PAYMENT", null, null, 50, null, null).hits();
        assertThat(defaultHits).hasSize(2);
        assertThat(defaultHits).allSatisfy(hit -> {
            assertThat(hit.fields()).containsEntry("kind", List.of("article"));
            assertThat(hit.fields().get("tables")).contains("PAYMENT");
        });
        assertThat(tools.lookup("PAYMENT", null, null, 50, null, 2).hits()).hasSize(4);

        assertThatThrownBy(() -> service.lookup(List.of("articles@billing"), "PAYMENT", null, null, 50, null, 0))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("perDocument");
    }
}
