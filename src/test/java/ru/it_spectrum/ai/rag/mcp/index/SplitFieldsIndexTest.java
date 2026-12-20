package ru.it_spectrum.ai.rag.mcp.index;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.it_spectrum.ai.rag.mcp.config.RagMcpProperties;
import ru.it_spectrum.ai.rag.mcp.definition.IndexDefinition;
import ru.it_spectrum.ai.rag.mcp.definition.IndexesLoader;
import ru.it_spectrum.ai.rag.mcp.ingest.StepRegistry;
import ru.it_spectrum.ai.rag.mcp.search.SearchService;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Metadata splitting goes through the normal Lucene multi-valued field and key paths. */
class SplitFieldsIndexTest {
    @TempDir
    Path dir;

    private IndexDefinition load(String source) throws Exception {
        Path config = dir.resolve("indexes.json");
        Files.writeString(config, "{\"indexes\":{\"products\":{\"sources\":[" + source + "]}}}");
        return StepRegistry.builtIn().checked(IndexesLoader.load(config, name -> null)).getFirst();
    }

    @ParameterizedTest
    @ValueSource(strings = {"tsv", "tableRows", "join", "frontmatter", "jsonl", "yaml"})
    void individualValuesAreFilteredLookedUpAndReturned(String format) throws Exception {
        Files.writeString(dir.resolve("products.tsv"), "id\tname\tregions\nP1\tPencil\tEU, US, APAC\n");
        Files.writeString(dir.resolve("products.md"), "# Catalog\n\n## Products\n\n| id | name | regions |\n|---|---|---|\n| P1 | Pencil | EU, US, APAC |\n");
        Files.writeString(dir.resolve("note.md"), "---\nregions: 'EU, US, APAC'\n---\n# Catalog\n## Pencil\nPencil\n");
        Files.writeString(dir.resolve("products.jsonl"), "{\"name\":\"Pencil\",\"regions\":[\"EU, US\",\"US, APAC\"]}\n");
        Files.writeString(dir.resolve("products.yaml"), "name: Pencil\nregions: ['EU, US', 'US, APAC']\n");
        String path;
        String split = "";
        String join = "";
        String value;
        String text;
        switch (format) {
            case "tableRows" -> {
                path = "products.md";
                split = "\"split\":{\"tableRows\":true},";
                value = "{column.regions}";
                text = "{column.name}";
            }
            case "join" -> {
                path = "products.md";
                split = "\"split\":{\"tableRows\":true},";
                join = "\"join\":{\"supplier\":{\"path\":\"products.tsv\",\"key\":\"{column.id}\",\"on\":\"{column.id}\"}},";
                value = "{supplier.column.regions}";
                text = "{column.name}";
            }
            case "frontmatter" -> { path = "note.md"; value = null; text = "{body}"; }
            case "jsonl" -> { path = "products.jsonl"; value = "{record.regions}"; text = "{record.name}"; }
            case "yaml" -> { path = "products.yaml"; value = "{yaml.regions}"; text = "{yaml.name}"; }
            default -> { path = "products.tsv"; value = "{column.regions}"; text = "{column.name}"; }
        }
        String fields = value == null ? "" : "\"fields\":{\"regions\":\"" + value + "\"},";
        IndexDefinition definition = load("{\"path\":\"" + path + "\"," + split + join
                + "\"map\":{\"text\":\"" + text + "\"," + fields
                + "\"keys\":[\"regions\"],\"splitFields\":{\"regions\":\",\"}}}");
        assertThat(definition.configError()).isNull();
        IndexBuilder.build(definition, StepRegistry.builtIn(), dir, "test");
        IndexStore store = new IndexStore(dir);
        SearchService search = new SearchService(store, new RagMcpProperties(dir.toString(), null));
        assertThat(store.manifest("products").orElseThrow().records()).isEqualTo(1);
        assertThat(store.manifest("products").orElseThrow().sources().getFirst().map())
                .isEqualTo(definition.sources().getFirst().map());
        for (String region : List.of("EU", "US", "APAC")) {
            var page = search.search(null, null, null, "regions == '" + region + "'", 50, null, null);
            assertThat(page.total()).isEqualTo(1);
            assertThat(page.hits()).singleElement().satisfies(hit ->
                    assertThat(hit.fields()).containsEntry("regions", List.of("EU", "US", "APAC")));
            var found = search.lookup(null, region.toLowerCase(java.util.Locale.ROOT), null, null, 50, null, null);
            assertThat(found.total()).isEqualTo(1);
            assertThat(found.hits()).singleElement().satisfies(hit ->
                    assertThat(hit.fields()).containsEntry("regions", List.of("EU", "US", "APAC")));
        }
        assertThat(search.search(null, null, Map.of("regions", "us"), null, 50, null, null).total()).isEqualTo(1);
        assertThat(search.search(null, null, null, "regions in ['APAC', 'OTHER']", 50, null, null).total()).isEqualTo(1);
        assertThat(search.search(null, null, null, "regions == 'OTHER'", 50, null, null).total()).isZero();
        assertThat(search.lookup(null, "EU, US, APAC", null, null, 50, null, null).total()).isZero();
    }

    @Test
    void changingOnlyTheSeparatorChangesSettingsAndRebuildingReplacesValues() throws Exception {
        Files.writeString(dir.resolve("products.tsv"), "regions\nEU,US\n");
        String source = "{\"path\":\"products.tsv\",\"map\":{\"text\":\"{column.regions}\","
                + "\"fields\":{\"regions\":\"{column.regions}\"},\"splitFields\":{\"regions\":\"%s\"}}}";
        var first = load(source.formatted(","));
        IndexBuilder.build(first, StepRegistry.builtIn(), dir, "test");
        var second = load(source.formatted(";"));
        assertThat(second.sources().getFirst().map()).isNotEqualTo(first.sources().getFirst().map());
        IndexBuilder.build(second, StepRegistry.builtIn(), dir, "test");
        SearchService search = new SearchService(new IndexStore(dir), new RagMcpProperties(dir.toString(), null));
        assertThat(search.search(null, null, Map.of("regions", "EU"), null, 50, null, null).total()).isZero();
        assertThat(search.search(null, null, Map.of("regions", "EU,US"), null, 50, null, null).total()).isEqualTo(1);
    }
}
