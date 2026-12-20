package ru.it_spectrum.ai.rag.mcp.definition;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import ru.it_spectrum.ai.rag.mcp.ingest.StepRegistry;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class SplitFieldsConfigTest {
    @TempDir
    Path dir;

    private IndexDefinition load(String map) throws Exception {
        Path file = dir.resolve("indexes.json");
        Files.writeString(file, "{\"indexes\":{\"docs\":{\"sources\":[{\"path\":\"a.md\",\"map\":" + map + "}]}}}");
        return StepRegistry.builtIn().checked(IndexesLoader.load(file, name -> null)).getFirst();
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "true", "3", "\"comma\"", "{\"regions\":[]}", "{\"regions\":3}",
            "{\"regions\":null}", "{\"regions\":\"\"}", "{\"\":\",\"}", "{\"   \":\",\"}"})
    void malformedSplitFieldsNamesTheSource(String split) throws Exception {
        assertThat(load("{\"splitFields\":" + split + "}").configError())
                .contains("indexes.docs.sources[0]", "map.splitFields");
    }

    @Test
    void validatesKnownFieldsAndLeavesDynamicInheritanceOpen() throws Exception {
        assertThat(load("{\"inheritFields\":[],\"splitFields\":{\"regions\":\",\"}}").configError())
                .contains("sources[0]", "map.splitFields.regions", "neither mapped nor inherited");
        assertThat(load("{\"inheritFields\":[\"tags\"],\"splitFields\":{\"regions\":\",\"}}").usable()).isFalse();
        assertThat(load("{\"inheritFields\":[\"regions\"],\"splitFields\":{\"regions\":\",\"}}").usable()).isTrue();
        assertThat(load("{\"splitFields\":{\"regions\":\",\"}}").usable()).isTrue();
        assertThat(load("{\"inheritFields\":[],\"fields\":{\"regions\":\"{frontmatter.regions}\"},"
                + "\"splitFields\":{\"regions\":\",\"}}").usable()).isTrue();
        assertThat(load("{\"fields\":{\"whole\":\"{document.body}\"},\"splitFields\":{\"whole\":\",\"}}").configError())
                .contains("sources[0]", "map.splitFields.whole", "stored-only");
    }

    @Test
    void joinedDocumentBodyIsAlsoStoredOnly() throws Exception {
        Path file = dir.resolve("indexes.json");
        Files.writeString(file, """
                {"indexes":{"docs":{"sources":[{"path":"a.md",
                  "join":{"supplier":{"path":"b.md","key":"{heading}","on":"{heading}"}},
                  "map":{"fields":{"whole":"{supplier.document.body}"},"splitFields":{"whole":","}}
                }]}}}
                """);
        assertThat(StepRegistry.builtIn().checked(IndexesLoader.load(file, name -> null)).getFirst().configError())
                .contains("sources[0]", "map.splitFields.whole", "stored-only");
    }

    @Test
    void yamlNamedReadersPreserveSeparatorsAndProduceNoUnknownKeyWarnings() throws Exception {
        Path file = dir.resolve("indexes.yaml");
        Files.writeString(file, """
                readers:
                  catalog:
                    map:
                      fields:
                        tags: '{frontmatter.tags}'
                      splitFields:
                        tags: '.*'
                indexes:
                  docs:
                    sources:
                      - path: a.md
                        reader: catalog
                """);
        var loaded = IndexesLoader.read(file, name -> null);
        assertThat(loaded.warnings()).isEmpty();
        assertThat(StepRegistry.builtIn().checked(loaded.indexes()).getFirst().usable()).isTrue();
        assertThat(loaded.indexes().getFirst().sources().getFirst().map().splitFields())
                .isEqualTo(Map.of("tags", ".*"));
    }
}
