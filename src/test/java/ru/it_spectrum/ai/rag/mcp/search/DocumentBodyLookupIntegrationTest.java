package ru.it_spectrum.ai.rag.mcp.search;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import ru.it_spectrum.ai.rag.mcp.config.RagMcpProperties;
import ru.it_spectrum.ai.rag.mcp.definition.IndexDefinition;
import ru.it_spectrum.ai.rag.mcp.definition.IndexesLoader;
import ru.it_spectrum.ai.rag.mcp.index.IndexBuilder;
import ru.it_spectrum.ai.rag.mcp.index.IndexStore;
import ru.it_spectrum.ai.rag.mcp.ingest.StepRegistry;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The index lookup exposes a joined document body when the joined source is split into table rows. */
class DocumentBodyLookupIntegrationTest {

    @TempDir
    Path dataDir;

    @Test
    void lookupReturnsTheMappedJoinedMarkdownBodyForEveryTsvRow() throws IOException {
        Files.createDirectories(dataDir.resolve("categories"));
        String markdown = """
                ---
                id: product:office
                ---
                # Office products

                Category description.

                ## Products

                | code | name |
                |---|---|
                | P001 | Pencil |
                | P002 | Pen |

                ## Features

                Additional category rules.
                """ + "Long rules. ".repeat(4000);
        Files.writeString(dataDir.resolve("categories/office.md"), markdown);
        Files.writeString(dataDir.resolve("products.tsv"), """
                code\tname
                P001\tPencil
                P002\tPen
                P999\tUnknown
                """);

        Path indexes = dataDir.resolve("indexes.json");
        Files.writeString(indexes, """
                {"indexes": {"products": {"sources": [{
                  "path": "products.tsv", "format": "tsv",
                  "join": {"category": {"path": "categories", "split": {
                    "level": "h2", "headingPattern": "^Products$", "tableRows": true
                  }, "key": "{column.code}", "on": "{column.code}"}},
                  "map": {
                    "title": "{column.name}",
                    "text": "{column.name}",
                    "keys": ["code"],
                    "fields": {
                      "code": "{column.code}",
                      "categoryId": "{category.frontmatter.id}",
                      "productName": "{category.column.name}",
                      "categoryDescription": "{category.document.body}"
                    }
                  }
                }]}}}
                """);

        StepRegistry registry = StepRegistry.builtIn();
        for (IndexDefinition definition : registry.checked(IndexesLoader.load(indexes, name -> null))) {
            assertThat(definition.configError()).isNull();
            IndexBuilder.build(definition, registry, dataDir, "test");
        }
        SearchService search = new SearchService(new IndexStore(dataDir),
                new RagMcpProperties(dataDir.toString(), null));

        SearchPage pencil = search.lookup(List.of("products"), "P001", null, null, 10, null, null);
        SearchPage pen = search.lookup(List.of("products"), "P002", null, null, 10, null, null);
        SearchPage unknown = search.lookup(List.of("products"), "P999", null, null, 10, null, null);

        assertThat(pencil.hits()).hasSize(1);
        assertThat(pen.hits()).hasSize(1);
        assertThat(unknown.hits()).hasSize(1);

        String expectedBody = pencil.hits().getFirst().fields().get("categoryDescription").getFirst();
        assertThat(expectedBody).hasSizeGreaterThan(40_000)
                .contains("# Office products", "Category description.", "## Products", "P001 | Pencil",
                        "P002 | Pen", "## Features", "Additional category rules.")
                .doesNotContain("id: product:office");
        assertThat(pen.hits().getFirst().fields().get("categoryDescription"))
                .containsExactly(expectedBody);
        assertThat(pencil.hits().getFirst().fields())
                .containsEntry("categoryId", List.of("product:office"))
                .containsEntry("productName", List.of("Pencil"));
        assertThat(pen.hits().getFirst().fields())
                .containsEntry("categoryId", List.of("product:office"))
                .containsEntry("productName", List.of("Pen"));
        assertThat(unknown.hits()).hasSize(1);
        assertThat(unknown.hits().getFirst().fields())
                .containsEntry("code", List.of("P999"))
                .doesNotContainKeys("categoryId", "productName", "categoryDescription");
    }
}
