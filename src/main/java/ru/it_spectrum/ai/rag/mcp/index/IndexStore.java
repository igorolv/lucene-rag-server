package ru.it_spectrum.ai.rag.mcp.index;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import ru.it_spectrum.ai.rag.mcp.definition.IndexNames;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * The built indexes under the data directory. An index is served when its directory has a
 * readable manifest of the current schema whose name equals the directory name (and, when a
 * whitelist is configured, the name is in it); nothing else is consulted, so a directory copied
 * from another machine is served as it is.
 *
 * <p>Nothing is cached: the directory is listed and an index is opened per call. Indexes are
 * small and a rebuild may replace an index at any time.
 */
public final class IndexStore {

    private static final Logger log = LoggerFactory.getLogger(IndexStore.class);

    private final Path dataDir;
    private final Set<String> allowed;

    public IndexStore(Path dataDir) {
        this(dataDir, Set.of());
    }

    public IndexStore(Path dataDir, Collection<String> allowed) {
        this.dataDir = dataDir;
        if (allowed == null || allowed.isEmpty()) {
            this.allowed = Set.of();
        } else {
            Set<String> normalized = new LinkedHashSet<>();
            for (String name : allowed) {
                if (name != null) {
                    String trimmed = name.strip();
                    if (!trimmed.isEmpty()) {
                        normalized.add(trimmed);
                    }
                }
            }
            this.allowed = normalized.isEmpty() ? Set.of() : Collections.unmodifiableSet(normalized);
        }
    }

    /** Whether an index of this name may be served; always {@code true} when no whitelist is set. */
    public boolean allows(String name) {
        return allowed.isEmpty() || (name != null && allowed.contains(name));
    }

    /** Built indexes, by name. */
    public List<Manifest> built() {
        if (!Files.isDirectory(dataDir)) {
            return List.of();
        }
        List<Manifest> result = new ArrayList<>();
        try (Stream<Path> children = Files.list(dataDir)) {
            for (Path dir : (Iterable<Path>) children.filter(Files::isDirectory)::iterator) {
                String name = dir.getFileName().toString();
                if (allows(name) && IndexNames.valid(name) && Files.isRegularFile(dir.resolve(Manifest.FILE_NAME))) {
                    manifest(name).ifPresent(result::add);
                }
            }
        } catch (IOException e) {
            log.warn("Cannot list the data directory {}: {}", dataDir, e.getMessage());
        }
        result.sort(Comparator.comparing(Manifest::name));
        return result;
    }

    /** The manifest of one built index, or empty when it is absent, disallowed or cannot be served. */
    public Optional<Manifest> manifest(String name) {
        if (!allows(name) || !IndexNames.valid(name)) {
            return Optional.empty();
        }
        Path dir = dataDir.resolve(name);
        if (!Files.isRegularFile(dir.resolve(Manifest.FILE_NAME))) {
            return Optional.empty();
        }
        try {
            Manifest manifest = Manifest.read(dir);
            if (!name.equals(manifest.name())) {
                log.warn("Index directory {} holds the manifest of '{}'; skipped", dir, manifest.name());
                return Optional.empty();
            }
            if (manifest.schema() != Manifest.SCHEMA) {
                log.warn("Index '{}' has index schema {}, this server reads {}; rebuild it",
                        name, manifest.schema(), Manifest.SCHEMA);
                return Optional.empty();
            }
            return Optional.of(manifest);
        } catch (IOException e) {
            log.warn("Index '{}' is skipped: {}", name, e.getMessage());
            return Optional.empty();
        }
    }

    /** Configured whitelist entries that are not currently built in {@link #dataDir}, in configured order. */
    public List<String> missingAllowed() {
        if (allowed.isEmpty()) {
            return List.of();
        }
        List<String> missing = new ArrayList<>();
        for (String name : allowed) {
            if (manifest(name).isEmpty()) {
                missing.add(name);
            }
        }
        return List.copyOf(missing);
    }

    /** Logs the configured whitelist and warns for any entry missing from {@link #dataDir}. */
    public void logConfiguration() {
        if (allowed.isEmpty()) {
            return;
        }
        List<String> available = built().stream().map(Manifest::name).toList();
        Set<String> availableSet = Set.copyOf(available);
        log.info("Serving allowed indexes from {}: configured={}, available={}", dataDir, allowed, available);
        for (String name : allowed) {
            if (!availableSet.contains(name)) {
                log.warn("Index '{}' listed in rag-mcp.indexes (RAG_MCP_INDEXES) is not built in {}", name, dataDir);
            }
        }
    }

    /** Directory of the Lucene files of an index. */
    public Path indexDir(String name) {
        return dataDir.resolve(name).resolve(Manifest.INDEX_DIR);
    }
}
