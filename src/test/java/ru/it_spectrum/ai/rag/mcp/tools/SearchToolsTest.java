package ru.it_spectrum.ai.rag.mcp.tools;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.it_spectrum.ai.rag.mcp.TestKnowledge;
import ru.it_spectrum.ai.rag.mcp.api.RelatedResult;
import ru.it_spectrum.ai.rag.mcp.api.SearchHitInfo;
import ru.it_spectrum.ai.rag.mcp.api.SearchResult;
import ru.it_spectrum.ai.rag.mcp.config.RagMcpProperties;
import ru.it_spectrum.ai.rag.mcp.definition.IndexDefinition;
import ru.it_spectrum.ai.rag.mcp.definition.IndexesLoader;
import ru.it_spectrum.ai.rag.mcp.index.IndexBuilder;
import ru.it_spectrum.ai.rag.mcp.index.IndexStore;
import ru.it_spectrum.ai.rag.mcp.ingest.StepRegistry;
import ru.it_spectrum.ai.rag.mcp.search.BrowseService;
import ru.it_spectrum.ai.rag.mcp.search.SearchService;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** {@code search}, {@code lookup} and {@code relatedRecords} return document fields on every hit. */
class SearchToolsTest {

    @TempDir
    static Path dataDir;

    static SearchTools searchTools;
    static LookupTools lookupTools;
    static BrowseTools browseTools;

    @BeforeAll
    static void build() throws IOException {
        String root = TestKnowledge.root().toString().replace('\\', '/');
        Path file = dataDir.resolve("indexes.json");
        Files.writeString(file, """
                {"indexes": {
                  "%1$s": {
                    "project": "billing",
                    "sources": [
                      {"path": "%2$s/articles", "map": {"keys": ["tables"]}},
                      {"path": "%2$s/playbooks"}
                    ]
                  }
                }}
                """.formatted(TestKnowledge.DOCS, root));
        StepRegistry registry = StepRegistry.builtIn();
        for (IndexDefinition definition : registry.checked(IndexesLoader.load(file, name -> null))) {
            assertThat(definition.configError()).isNull();
            IndexBuilder.build(definition, registry, dataDir, "test");
        }
        RagMcpProperties properties = new RagMcpProperties(dataDir.toString(), null);
        SearchService searchService = new SearchService(new IndexStore(dataDir), properties);
        searchTools = new SearchTools(searchService);
        lookupTools = new LookupTools(searchService);
        browseTools = new BrowseTools(new BrowseService(searchService, properties));
    }

    @Test
    void searchReturnsScalarAndListFieldsOnHits() {
        SearchResult result = searchTools.search("Недостаточно средств", Map.of("kind", "article"),
                null, 10, null, null, null);

        SearchHitInfo refunds = result.hits().stream()
                .filter(hit -> hit.id().startsWith(TestKnowledge.DOCS + "/article.billing.refunds"))
                .findFirst().orElseThrow();
        assertThat(refunds.fields())
                .containsEntry("kind", List.of("article"))
                .containsEntry("subsystem", List.of("billing"))
                .containsEntry("project", List.of("billing"))
                .containsEntry("tags", List.of("refunds"))
                .containsEntry("tables", List.of("REFUND", "PAYMENT"));
    }

    @Test
    void lookupReturnsDocumentFieldsOnHits() {
        SearchResult result = lookupTools.lookup("REFUND", 10, null, null);

        assertThat(result.hits()).hasSize(1);
        SearchHitInfo hit = result.hits().getFirst();
        assertThat(hit.fields())
                .containsEntry("kind", List.of("article"))
                .containsEntry("tables", List.of("REFUND", "PAYMENT"))
                .containsEntry("tags", List.of("refunds"));
    }

    @Test
    void relatedRecordsReturnsFieldsOnRecordSectionsAndSimilar() {
        String id = TestKnowledge.DOCS + "/article.billing.refunds#статусы-возврата";
        RelatedResult related = browseTools.relatedRecords(id, 5);

        assertThat(related.record().fields())
                .containsEntry("kind", List.of("article"))
                .containsEntry("tables", List.of("REFUND", "PAYMENT"));
        assertThat(related.sections()).isNotEmpty().allSatisfy(section ->
                assertThat(section.fields())
                        .containsEntry("kind", List.of("article"))
                        .containsEntry("tables", List.of("REFUND", "PAYMENT")));
        assertThat(related.similar()).isNotEmpty().allSatisfy(similar ->
                assertThat(similar.fields()).containsKey("kind"));
    }
}
