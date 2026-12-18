package ru.it_spectrum.ai.rag.mcp.search;

import io.modelcontextprotocol.spec.McpSchema;
import org.springframework.ai.mcp.annotation.provider.tool.SyncMcpToolProvider;
import ru.it_spectrum.ai.rag.mcp.api.SearchResult;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.it_spectrum.ai.rag.mcp.config.RagMcpProperties;
import ru.it_spectrum.ai.rag.mcp.definition.IndexesLoader;
import ru.it_spectrum.ai.rag.mcp.index.IndexBuilder;
import ru.it_spectrum.ai.rag.mcp.index.IndexStore;
import ru.it_spectrum.ai.rag.mcp.ingest.StepRegistry;
import ru.it_spectrum.ai.rag.mcp.tools.LookupTools;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

/** Metadata restrictions must run before lookup counts, collapses or limits records. */
class LookupFiltersTest {
    @TempDir
    static Path dir;
    static SearchService service;

    @BeforeAll
    static void build() throws IOException {
        Path sources = Files.createDirectories(dir.resolve("sources"));
        // Many earlier, unsuitable documents would fill a small unfiltered page.
        for (int i = 0; i < 12; i++) {
            write(sources, "a" + i, "domain: archive\ntags: [old]\n");
        }
        write(sources, "sales", "domain: sales\ntags: [shared, current]\n");
        write(sources, "common", "domain: common\ntags: [shared]\n");
        write(sources, "missing", "");
        Path other = Files.createDirectories(dir.resolve("other"));
        write(other, "other", "tags: [shared]\n"); // domain absent from this entire index
        Path config = dir.resolve("indexes.json");
        Files.writeString(config, """
                {"indexes": {
                  "one": {"sources": [{"path": "%s", "map": {"keys": ["tables"]}}]},
                  "two": {"sources": [{"path": "%s", "map": {"keys": ["tables"]}}]}
                }}
                """.formatted(sources.toString().replace('\\', '/'), other.toString().replace('\\', '/')));
        var registry = StepRegistry.builtIn();
        for (var definition : registry.checked(IndexesLoader.load(config, n -> null))) {
            assertThat(definition.configError()).isNull();
            IndexBuilder.build(definition, registry, dir, "test");
        }
        service = new SearchService(new IndexStore(dir), new RagMcpProperties(dir.toString(), null));
    }

    private static void write(Path path, String id, String metadata) throws IOException {
        Files.writeString(path.resolve(id + ".md"), "---\nid: " + id
                + "\nkind: article\ntables: [CUSTOMER_ID]\n" + metadata
                + "---\n\n# Record\n\nFirst passage.\n\n## Details\n\nSecond passage.\n");
    }

    private static SearchPage lookup(Map<String, String> filters, String expression) throws IOException {
        return service.lookup(null, " customer_id ", filters, expression, 50, null, null);
    }

    @Test
    void absentFiltersPreserveHitsCountsAndOrder() throws IOException {
        assertThat(lookup(null, null).total()).isEqualTo(32);
        assertThat(lookup(Map.of(), "  ")).isEqualTo(lookup(null, null));
        assertThat(lookup(Map.of("unknown", " "), null)).isEqualTo(lookup(null, null));
        assertThat(lookup(null, null).hits()).hasSize(16);
        assertThat(service.lookup(null, "customer", null, null, null, null, null).total()).isZero();
    }

    @Test
    void exactFilterAppliesBeforeLimitAndKeepsNormalization() throws IOException {
        var page = service.lookup(null, " CUSTOMER_id ", Map.of("domain", " SALES "), null, 1, null, null);
        assertThat(page.hits()).extracting(SearchHit::document).containsExactly("sales");
        assertThat(page.total()).isEqualTo(2);
        assertThat(page.nextOffset()).isNull();
        assertThat(lookup(Map.of("domain", "absent"), null).total()).isZero();
        assertThat(lookup(Map.of("domain", "absent"), null).hits()).isEmpty();
    }

    @Test
    void expressionsAndMultivaluedFieldsMatchSearch() throws IOException {
        for (String expression : List.of(
                "domain in ['sales', 'common'] && (tags == 'current' || NOT (domain == 'sales'))",
                "tags in ['current', 'shared']",
                "domain != 'archive'", "domain nin ['archive', 'common']", "domain IS NULL",
                "NOT (domain == 'archive')")) {
            var actual = lookup(null, expression);
            var expected = service.search(null, null, null, expression, 50, null, "lexical", null);
            assertThat(actual.hits()).isEqualTo(expected.hits());
            assertThat(actual.total()).isEqualTo(expected.total());
            assertThat(actual.nextOffset()).isEqualTo(expected.nextOffset());
        }
        assertThat(lookup(Map.of("tags", "shared"), null).hits()).extracting(SearchHit::document)
                .containsExactlyInAnyOrder("sales", "common", "other");
        assertThat(lookup(null, "domain in ['sales', 'common'] && (tags == 'current' || NOT (domain == 'sales'))")
                .hits()).extracting(SearchHit::document).containsExactlyInAnyOrder("sales", "common");
        assertThat(lookup(Map.of("domain", "sales"), "tags == 'old'").total()).isZero();
        assertThat(lookup(Map.of("domain", "sales"), "tags == 'current'").hits()).hasSize(1);
    }

    @Test
    void filteredPaginationCountsRecordsButPagesCollapsedDocuments() throws IOException {
        var first = service.lookup(null, "customer_id", Map.of("tags", "shared"), null, 1, 0, 1);
        var second = service.lookup(null, "customer_id", Map.of("tags", "shared"), null, 1, first.nextOffset(), 1);
        var third = service.lookup(null, "customer_id", Map.of("tags", "shared"), null, 1, second.nextOffset(), 1);
        assertThat(first.total()).isEqualTo(6);
        assertThat(second.total()).isEqualTo(6);
        assertThat(third.total()).isEqualTo(6);
        assertThat(first.nextOffset()).isEqualTo(1);
        assertThat(second.nextOffset()).isEqualTo(2);
        assertThat(third.nextOffset()).isNull();
        assertThat(List.of(first.hits().getFirst().document(), second.hits().getFirst().document(),
                third.hits().getFirst().document())).doesNotHaveDuplicates();
        var all = service.lookup(null, "customer_id", Map.of("tags", "shared"), null, 50, 0, 2);
        assertThat(all.hits()).hasSize(6);
        assertThat(all.hits()).extracting(SearchHit::ordinal).containsExactly(0, 1, 0, 1, 0, 1);
        assertThat(all.nextOffset()).isNull();
        assertThat(service.lookup(null, "customer_id", Map.of("tags", "shared"), null, 1, 3, 1).hits()).isEmpty();
        assertThat(service.lookup(List.of("one", "two"), "customer_id", Map.of("tags", "shared"),
                null, 50, null, null)).isEqualTo(lookup(Map.of("tags", "shared"), null));
    }

    @Test
    void invalidFiltersHaveExactlyTheSameErrorsAsSearch() {
        for (var filters : List.of(Map.of("unknown", "x"), Map.of("bad name", "x"))) {
            assertSameError(filters, null);
        }
        for (String expression : List.of("domain ==", "unknown == 'x'", "domain > 3", "x".repeat(1001))) {
            assertSameError(null, expression);
        }
        assertSameError(Map.of("unknown", "x"), "domain == 'sales'");
    }

    private static void assertSameError(Map<String, String> filters, String expression) {
        Throwable expected = catchThrowable(() -> service.search(null, null, filters, expression,
                50, null, "lexical", null));
        Throwable actual = catchThrowable(() -> lookup(filters, expression));
        assertThat(expected).isInstanceOf(IllegalArgumentException.class);
        assertThat(actual).isExactlyInstanceOf(expected.getClass()).hasMessage(expected.getMessage());
    }

    @Test
    void mcpSchemaAndCallHandlerAcceptOptionalFilters() {
        var specs = new SyncMcpToolProvider(List.of(new LookupTools(service))).getToolSpecifications();
        assertThat(specs).hasSize(1);
        var spec = specs.getFirst();
        assertThat(spec.tool().name()).isEqualTo("lookup");
        assertThat(spec.tool().inputSchema().get("properties"))
                .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
                .containsKeys("value", "filters", "filterExpression");
        assertThat(spec.tool().inputSchema().get("required")).isEqualTo(List.of("value"));
        var mapper = JsonMapper.builder().build();
        for (var arguments : List.<Map<String, Object>>of(
                Map.of("value", "customer_id"),
                Map.of("value", "customer_id", "filters", Map.of("domain", "sales")),
                Map.of("value", "customer_id", "filterExpression", "domain == 'sales'"),
                Map.of("value", "customer_id", "filters", Map.of("tags", "shared"),
                        "filterExpression", "domain == 'sales'"))) {
            var result = spec.callHandler().apply(null, McpSchema.CallToolRequest.builder("lookup").arguments(arguments).build());
            assertThat(result.isError()).isNotEqualTo(true);
            var page = mapper.convertValue(result.structuredContent(), SearchResult.class);
            assertThat(page.total()).isEqualTo(arguments.size() == 1 ? 32 : 2);
        }
    }

    @Test
    void mcpForwardsBothFiltersAndPagination() {
        var tools = new LookupTools(service);
        var page = tools.lookup("customer_id", Map.of("tags", "shared"), "domain == 'sales'", 1, 0, 2);
        assertThat(page.total()).isEqualTo(2);
        assertThat(page.hits()).hasSize(1);
        assertThat(page.hits().getFirst().fields()).containsEntry("domain", List.of("sales"));
        assertThat(page.nextOffset()).isEqualTo(1);
        var last = tools.lookup("customer_id", Map.of("tags", "shared"), "domain == 'sales'", 1, 1, 2);
        assertThat(last.nextOffset()).isNull();
    }
}
