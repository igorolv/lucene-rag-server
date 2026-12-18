package ru.it_spectrum.ai.rag.mcp.tools;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.mcp.annotation.provider.tool.SyncMcpToolProvider;
import tools.jackson.databind.json.JsonMapper;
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
    void publishedMcpDescriptionsExplainToolChoiceAndDeclaredKeys() {
        var specs = new SyncMcpToolProvider(List.of(searchTools, lookupTools,
                new KnowledgeTools(new IndexStore(dataDir)))).getToolSpecifications();
        var search = specs.stream().filter(s -> s.tool().name().equals("search")).findFirst().orElseThrow().tool();
        var lookup = specs.stream().filter(s -> s.tool().name().equals("lookup")).findFirst().orElseThrow().tool();
        var knowledge = specs.stream().filter(s -> s.tool().name().equals("describeKnowledge"))
                .findFirst().orElseThrow().tool();
        assertThat(search.description()).contains("question, description or words", "metadata alone",
                "use lookup", "getDocument");
        assertThat(lookup.description()).contains("exact code", "key fields", "describeKnowledge as keys",
                "try search", "without being a key");
        assertThat(knowledge.description()).contains("which fields can be used in filters",
                "which key fields lookup searches", "No need to call before every search");
        for (var tool : List.of(search, lookup, knowledge)) {
            assertThat(tool.description()).doesNotContain("lexical", "vector", "hybrid", "index order",
                    "perDocument", "Spring AI");
        }
        var mapper = JsonMapper.builder().build();
        assertThat(mapper.writeValueAsString(search.inputSchema())).contains("Omit", "Usually omit: the server chooses automatically");
        assertThat(mapper.writeValueAsString(lookup.inputSchema())).contains("Whole value of a declared key field");
        assertThat(mapper.writeValueAsString(knowledge.outputSchema()))
                .contains("Key field names, not values", "not arbitrary metadata or passage text");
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
        SearchResult result = lookupTools.lookup("REFUND", null, null, 10, null, null);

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
