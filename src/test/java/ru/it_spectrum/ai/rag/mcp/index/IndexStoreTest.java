package ru.it_spectrum.ai.rag.mcp.index;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import ru.it_spectrum.ai.rag.mcp.TestKnowledge;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static ru.it_spectrum.ai.rag.mcp.TestKnowledge.API;
import static ru.it_spectrum.ai.rag.mcp.TestKnowledge.DOCS;

/** Index discovery and optional whitelist filtering in {@link IndexStore}. */
class IndexStoreTest {

    @TempDir
    static Path dataDir;

    @BeforeAll
    static void build() throws IOException {
        TestKnowledge.build(dataDir);
    }

    @Test
    void emptyWhitelistServesAllBuiltIndexesWithoutWarnings() {
        IndexStore store = new IndexStore(dataDir);

        assertThat(store.built()).extracting(Manifest::name).containsExactly(API, DOCS);
        assertThat(store.manifest(API)).isPresent();
        assertThat(store.manifest(DOCS)).isPresent();
        assertThat(store.allows(API)).isTrue();
        assertThat(store.missingAllowed()).isEmpty();

        List<ILoggingEvent> events = captureLogs(store::logConfiguration);
        assertThat(events).isEmpty();
    }

    @Test
    void whitelistHidesUnlistedIndexesFromBuiltAndManifest() {
        IndexStore store = new IndexStore(dataDir, List.of(DOCS));

        assertThat(store.allows(DOCS)).isTrue();
        assertThat(store.allows(API)).isFalse();
        assertThat(store.built()).extracting(Manifest::name).containsExactly(DOCS);
        assertThat(store.manifest(DOCS)).isPresent();
        assertThat(store.manifest(API)).isEmpty();
        assertThat(store.missingAllowed()).isEmpty();

        List<ILoggingEvent> events = captureLogs(store::logConfiguration);
        assertThat(events).noneMatch(e -> e.getLevel() == Level.WARN);
        assertThat(events).anyMatch(e -> e.getLevel() == Level.INFO
                && e.getFormattedMessage().contains("available=[" + DOCS + "]"));
    }

    @Test
    void missingWhitelistEntriesAreReportedAndLoggedAsWarn() {
        IndexStore store = new IndexStore(dataDir, List.of(DOCS, "missing@billing"));

        assertThat(store.built()).extracting(Manifest::name).containsExactly(DOCS);
        assertThat(store.missingAllowed()).containsExactly("missing@billing");

        List<ILoggingEvent> events = captureLogs(store::logConfiguration);
        assertThat(events).anyMatch(e -> e.getLevel() == Level.WARN
                && e.getFormattedMessage().contains("missing@billing")
                && e.getFormattedMessage().contains("RAG_MCP_INDEXES"));
    }

    private static List<ILoggingEvent> captureLogs(Runnable action) {
        Logger logger = (Logger) LoggerFactory.getLogger(IndexStore.class);
        Level previous = logger.getLevel();
        logger.setLevel(Level.INFO);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            action.run();
            return List.copyOf(appender.list);
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(previous);
            appender.stop();
        }
    }
}
