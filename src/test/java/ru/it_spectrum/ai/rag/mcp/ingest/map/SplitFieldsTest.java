package ru.it_spectrum.ai.rag.mcp.ingest.map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import ru.it_spectrum.ai.rag.mcp.definition.MapSettings;
import ru.it_spectrum.ai.rag.mcp.definition.SplitSettings;
import ru.it_spectrum.ai.rag.mcp.ingest.ChunkRecord;
import ru.it_spectrum.ai.rag.mcp.ingest.format.MarkdownFormat;
import ru.it_spectrum.ai.rag.mcp.ingest.format.MarkdownReader;
import ru.it_spectrum.ai.rag.mcp.ingest.split.HeadingSplitter;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SplitFieldsTest {
    record Example(List<String> input, String separator, List<String> expected) {}

    static Stream<Example> examples() {
        return Stream.of(
                new Example(List.of("A"), ",", List.of("A")),
                new Example(List.of("A,B"), ",", List.of("A", "B")),
                new Example(List.of(" A, B , C "), ",", List.of("A", "B", "C")),
                new Example(List.of("A,,B,"), ",", List.of("A", "B")),
                new Example(List.of("A,B,A"), ",", List.of("A", "B")),
                new Example(List.of("A,a"), ",", List.of("A", "a")),
                new Example(List.of(" , , "), ",", List.of()),
                new Example(List.of("A,B", "B,C"), ",", List.of("A", "B", "C")),
                new Example(List.of("", "  "), ",", List.of()),
                new Example(List.of(), ",", List.of()),
                new Example(List.of("A.*B.*A"), ".*", List.of("A", "B")),
                new Example(List.of("A|B||"), "|", List.of("A", "B")),
                new Example(List.of("A\\B"), "\\", List.of("A", "B")),
                new Example(List.of("A B A"), " ", List.of("A", "B")));
    }

    @ParameterizedTest
    @MethodSource("examples")
    void splitsEachValueLiterallyAndFlattensInOrder(Example example) {
        var document = MarkdownReader.read("a.md", "# T\n## S\ntext\n");
        // The lists may be immutable and shared with the source values.
        var input = new ru.it_spectrum.ai.rag.mcp.ingest.SectionTree(document.path(), document.title(),
                Map.of("regions", example.input()), document.values(), document.preamble(), document.sections(), document.documentBody());
        MapSettings map = new MapSettings(null, null, null, null, null, null, null, null, null, null,
                Map.of("regions", example.separator()));
        var record = new TemplateMapper().map(input, new HeadingSplitter().split(document, SplitSettings.DEFAULT),
                map, new MarkdownFormat().mapDefaults(), 2500).getFirst();
        if (example.expected().isEmpty()) {
            assertThat(record.fields()).doesNotContainKey("regions");
        } else {
            assertThat(record.fields()).containsEntry("regions", example.expected());
        }
        assertThat(input.fields().get("regions")).isEqualTo(example.input());
    }

    @Test
    void splitsAfterMappingWithoutChangingOtherTemplatesOrUnconfiguredFields() {
        var document = MarkdownReader.read("a.md", "---\nregions: ' EU, US '\ntags: 'office; school'\n---\n# T\n## S\ntext\n");
        MapSettings map = new MapSettings(null, null, null, "{frontmatter.regions}", null,
                "{frontmatter.regions}", Map.of("copy", "{frontmatter.regions}", "tags", "{frontmatter.tags}"),
                List.of("regions"), null, null, Map.of("regions", ",", "tags", ";"));
        ChunkRecord record = new TemplateMapper().map(document,
                new HeadingSplitter().split(document, SplitSettings.DEFAULT), map,
                new MarkdownFormat().mapDefaults(), 2500).getFirst();
        assertThat(record.fields()).containsEntry("regions", List.of("EU", "US"))
                .containsEntry("tags", List.of("office", "school"))
                .containsEntry("copy", List.of("EU, US"));
        assertThat(record.text()).isEqualTo("EU, US");
        assertThat(record.title()).isEqualTo("EU, US");
        assertThat(document.fields().get("regions")).containsExactly("EU, US");
    }

    @Test
    void absentAndEmptyMappedValuesStayAbsentAndDoNotFallBackToInheritance() {
        var document = MarkdownReader.read("a.md", "---\nregions: 'EU,US'\n---\n# T\n## S\ntext\n");
        var map = new MapSettings(null, null, null, null, null, null,
                Map.of("regions", " , , ", "missing", "{frontmatter.absent}"), null, null, null,
                Map.of("regions", ",", "missing", ",", "absent", ","));
        var record = new TemplateMapper().map(document,
                new HeadingSplitter().split(document, SplitSettings.DEFAULT), map,
                new MarkdownFormat().mapDefaults(), 2500).getFirst();
        assertThat(record.fields()).isEmpty();
    }

    @Test
    void noSplittingPreservesExistingListsAndDuplicates() {
        var document = MarkdownReader.read("a.md", "---\nregions: ['A,B', 'A,B']\n---\n# T\n## S\ntext\n");
        var record = new TemplateMapper().map(document,
                new HeadingSplitter().split(document, SplitSettings.DEFAULT), MapSettings.DEFAULT,
                new MarkdownFormat().mapDefaults(), 2500).getFirst();
        assertThat(record.fields().get("regions")).containsExactly("A,B", "A,B");
    }

    @Test
    void cannotSplitStoredOnlyFieldsEvenWhenMapperIsUsedDirectly() {
        var document = MarkdownReader.read("a.md", "# T\n## S\ntext\n");
        var map = new MapSettings(null, null, null, null, null, null, Map.of("whole", "{document.body}"),
                null, null, null, Map.of("whole", ","));
        assertThatThrownBy(() -> new TemplateMapper().map(document,
                new HeadingSplitter().split(document, SplitSettings.DEFAULT), map,
                new MarkdownFormat().mapDefaults(), 2500))
                .hasMessageContaining("map.splitFields.whole").hasMessageContaining("stored-only");
    }
}
