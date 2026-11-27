package ru.it_spectrum.ai.rag.mcp.eval;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A question set: a JSONL file with one entry per line. A line has {@code question} and/or
 * {@code filters} / {@code filterExpression}, or {@code lookup} (mutually exclusive with
 * {@code question}, {@code filters} and {@code filterExpression}), together with {@code expected}
 * and optional {@code notExpected} reference lists; {@code id} names the entry in a report. Any
 * other key whose value is a string, a number or a list of them is kept as a value of the
 * entry, by which {@code rag-eval --group-by} groups the measures; other values are ignored and
 * blank lines skipped.
 */
public final class QuestionSet {

    /**
     * One evaluation entry.
     *
     * @param id               the {@code id} of the line, or {@code line <n>}
     * @param question         the text searched for; {@code null} for filter-only or lookup entries
     * @param filters          exact field filters passed to search; empty when none
     * @param filterExpression Spring AI filter expression passed to search; {@code null} when none
     * @param lookup           exact value passed to {@code lookup}; {@code null} for search entries
     * @param expected         references to the records that answer it; may be empty
     * @param notExpected      references to false-positive records that must not appear within depth
     * @param values           the other keys of the line with their string values, a list for each key
     */
    public record Question(
            String id,
            String question,
            Map<String, String> filters,
            String filterExpression,
            String lookup,
            List<String> expected,
            List<String> notExpected,
            Map<String, List<String>> values) {

        public Question {
            question = blankToNull(question);
            filters = filters == null || filters.isEmpty()
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(filters));
            filterExpression = blankToNull(filterExpression);
            lookup = blankToNull(lookup);
            expected = expected == null ? List.of() : List.copyOf(expected);
            notExpected = notExpected == null ? List.of() : List.copyOf(notExpected);
            values = values == null ? Map.of() : Map.copyOf(values);
        }

        /** A text question with no filters, lookup, {@code notExpected} or other keys. */
        public Question(String id, String question, List<String> expected) {
            this(id, question, Map.of(), null, null, expected, List.of(), Map.of());
        }

        /** A text question with grouping values and no filters, lookup or {@code notExpected}. */
        public Question(String id, String question, List<String> expected, Map<String, List<String>> values) {
            this(id, question, Map.of(), null, null, expected, List.of(), values);
        }

        /** Whether this entry evaluates {@code lookup} rather than {@code search}. */
        public boolean isLookup() {
            return lookup != null;
        }

        /** Whether this entry lists records by filters alone, with no query text. */
        public boolean isFilterOnly() {
            return lookup == null && question == null && (!filters.isEmpty() || filterExpression != null);
        }

        /** The values of a key, empty when the line has none. */
        public List<String> values(String key) {
            return values.getOrDefault(key, List.of());
        }
    }

    private static final Set<String> OWN_KEYS = Set.of(
            "id", "question", "filters", "filterExpression", "lookup", "expected", "notExpected");

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private QuestionSet() {
    }

    /**
     * @throws IOException              when the file cannot be read
     * @throws IllegalArgumentException naming the line that is not a valid entry
     */
    public static List<Question> read(Path file) throws IOException {
        List<Question> questions = new ArrayList<>();
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i).strip();
            if (line.isEmpty()) {
                continue;
            }
            String where = file.getFileName() + ", line " + (i + 1);
            final Object parsed;
            try {
                parsed = JSON.readValue(line, Object.class);
            } catch (JacksonException e) {
                throw new IllegalArgumentException(where + " is not valid JSON: " + e.getOriginalMessage(), e);
            }
            if (!(parsed instanceof Map<?, ?> object)) {
                throw new IllegalArgumentException(where + " is not a JSON object");
            }
            String question = readOptionalString(object, "question", where);
            Map<String, String> filters = readFilters(object.get("filters"), where);
            String filterExpression = readOptionalString(object, "filterExpression", where);
            String lookup = readOptionalString(object, "lookup", where);

            if (lookup != null && (question != null || !filters.isEmpty() || filterExpression != null)) {
                throw new IllegalArgumentException(
                        where + ": lookup cannot be combined with question, filters or filterExpression");
            }
            if (lookup == null && question == null && filters.isEmpty() && filterExpression == null) {
                throw new IllegalArgumentException(where + " has no question, filters, filterExpression or lookup");
            }

            List<String> expected = readRefs(object.get("expected"));
            List<String> notExpected = readRefs(object.get("notExpected"));

            Map<String, List<String>> values = new LinkedHashMap<>();
            object.forEach((key, value) -> {
                if (!OWN_KEYS.contains(String.valueOf(key))) {
                    List<String> strings = new ArrayList<>();
                    if (value instanceof Collection<?> list) {
                        list.forEach(v -> addScalar(strings, v));
                    } else {
                        addScalar(strings, value);
                    }
                    if (!strings.isEmpty()) {
                        values.put(String.valueOf(key), List.copyOf(strings));
                    }
                }
            });
            Object id = object.get("id");
            questions.add(new Question(id == null || id.toString().isBlank() ? "line " + (i + 1) : id.toString(),
                    question, filters, filterExpression, lookup, expected, notExpected, values));
        }
        return List.copyOf(questions);
    }

    private static String readOptionalString(Map<?, ?> object, String key, String where) {
        Object value = object.get(key);
        if (value == null) {
            return null;
        }
        if (!(value instanceof String text)) {
            throw new IllegalArgumentException(where + ": " + key + " must be a string");
        }
        return blankToNull(text);
    }

    private static Map<String, String> readFilters(Object raw, String where) {
        if (raw == null) {
            return Map.of();
        }
        if (!(raw instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException(where + ": filters must be an object");
        }
        Map<String, String> filters = new LinkedHashMap<>();
        map.forEach((k, v) -> {
            if (!(k instanceof String key) || key.isBlank()) {
                throw new IllegalArgumentException(where + ": filter field name must be a non-blank string");
            }
            if (!(v instanceof String value)) {
                throw new IllegalArgumentException(where + ": filter '" + key + "' must be a string");
            }
            filters.put(key, value);
        });
        return filters;
    }

    private static List<String> readRefs(Object refs) {
        List<String> result = new ArrayList<>();
        if (refs instanceof Collection<?> list) {
            list.forEach(ref -> addScalar(result, ref));
        } else {
            addScalar(result, refs);
        }
        return List.copyOf(result);
    }

    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String stripped = value.strip();
        return stripped.isEmpty() ? null : stripped;
    }

    private static void addScalar(List<String> into, Object value) {
        if ((value instanceof String || value instanceof Number) && !value.toString().isBlank()) {
            into.add(value.toString().strip());
        }
    }
}
