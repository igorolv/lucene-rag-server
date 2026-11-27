package ru.it_spectrum.ai.rag.mcp.eval;

import ru.it_spectrum.ai.rag.mcp.search.SearchMode;

import java.util.Arrays;
import java.util.Locale;
import java.util.stream.Collectors;

/**
 * Modes measured by {@link Evaluation}: the three modes of {@link SearchMode}, plus {@link #LOOKUP}
 * for exact key lookups.
 */
public enum EvalMode {

    LEXICAL(SearchMode.LEXICAL),
    VECTOR(SearchMode.VECTOR),
    HYBRID(SearchMode.HYBRID),
    LOOKUP(null);

    private final SearchMode searchMode;

    EvalMode(SearchMode searchMode) {
        this.searchMode = searchMode;
    }

    /** The name a caller passes in {@code --modes} and sees in reports. */
    public String id() {
        return name().toLowerCase(Locale.ROOT);
    }

    /** The corresponding search mode, or {@code null} for {@link #LOOKUP}. */
    public SearchMode searchMode() {
        return searchMode;
    }

    /** The {@link EvalMode} matching a {@link SearchMode}. */
    public static EvalMode of(SearchMode mode) {
        return switch (mode) {
            case LEXICAL -> LEXICAL;
            case VECTOR -> VECTOR;
            case HYBRID -> HYBRID;
        };
    }

    /**
     * @return the mode, or {@code null} for a blank value
     * @throws IllegalArgumentException for an unknown name
     */
    public static EvalMode parse(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String normalized = value.strip().toLowerCase(Locale.ROOT);
        for (EvalMode mode : values()) {
            if (mode.id().equals(normalized)) {
                return mode;
            }
        }
        throw new IllegalArgumentException("Unknown mode '" + value + "'; use one of "
                + Arrays.stream(values()).map(EvalMode::id).collect(Collectors.joining(", ")));
    }
}
