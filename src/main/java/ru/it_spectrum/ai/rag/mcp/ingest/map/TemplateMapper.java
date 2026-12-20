package ru.it_spectrum.ai.rag.mcp.ingest.map;

import org.springframework.stereotype.Component;
import ru.it_spectrum.ai.rag.mcp.definition.MapSettings;
import ru.it_spectrum.ai.rag.mcp.definition.SplitSettings;
import ru.it_spectrum.ai.rag.mcp.ingest.ChunkRecord;
import ru.it_spectrum.ai.rag.mcp.ingest.Format;
import ru.it_spectrum.ai.rag.mcp.ingest.JoinSpec;
import ru.it_spectrum.ai.rag.mcp.ingest.JoinTable;
import ru.it_spectrum.ai.rag.mcp.ingest.MapDefaults;
import ru.it_spectrum.ai.rag.mcp.ingest.Mapper;
import ru.it_spectrum.ai.rag.mcp.ingest.ParsedDocument;
import ru.it_spectrum.ai.rag.mcp.ingest.Unit;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lays the units of a document out as records by {@link MapSettings}: the step between "how to
 * cut" and what is indexed. It knows no format: the values come from the document and the unit,
 * the templates a source leaves out come from the format's {@link MapDefaults}.
 *
 * <p>The named groups of {@code map.bodyPattern}, searched in the text of a unit, are values of
 * that unit, and so are the values of the unit of a lookup it names ({@link JoinTable}).
 *
 * <p>Values are computed in a fixed order, each available to the templates after it: document
 * key, title, slug, breadcrumb, text, id, fields. The document key is rendered for each unit,
 * after {@code bodyPattern} and before the lookups, so a template of unit values makes each unit a
 * document of its own and a template of file values gives every unit the same key
 * (docs/decisions.md D91). Whatever the id template gives, ids are made
 * unique inside the document: a repeated id gets {@code -2}, {@code -3}, and the parts of a text
 * split by {@code maxChars} get {@code ~2}, {@code ~3}.
 */
@Component
public final class TemplateMapper implements Mapper {

    @Override
    public void check(MapSettings map, SplitSettings split, Format format, List<JoinSpec> joins) {
        TemplateCheck.check(map, split, format, joins);
    }

    @Override
    public String key(String template, Map<String, List<String>> values) {
        return Template.render(template, values::get).strip();
    }

    @Override
    public List<ChunkRecord> map(ParsedDocument document, List<Unit> units, MapSettings map, MapDefaults defaults,
                                 int maxChars, List<JoinTable> joins) {
        Map<String, List<String>> base = new HashMap<>(document.values());
        String[] segments = document.path().split("/");
        for (int i = 0; i < segments.length; i++) {
            put(base, "path[" + i + "]", segments[i]);
        }
        String fileName = segments[segments.length - 1];
        int dot = fileName.lastIndexOf('.');
        put(base, "path", document.path());
        put(base, "path.name", dot > 0 ? fileName.substring(0, dot) : fileName);
        put(base, "path.dir", document.path().contains("/")
                ? document.path().substring(0, document.path().lastIndexOf('/')) : "");
        Pattern pathPattern = map.compiledPathPattern();
        if (pathPattern != null) {
            Matcher matcher = pathPattern.matcher(document.path());
            if (matcher.find()) {
                for (String group : pathPattern.namedGroups().keySet()) {
                    put(base, "path." + group, matcher.group(group));
                }
            }
        }
        put(base, "document.path", document.path());
        put(base, "document.title", document.title());
        if (document.documentBody() != null) {
            put(base, "document.body", document.documentBody());
        }
        String documentTemplate = or(map.document(), defaults.document());

        String textTemplate = or(map.text(), defaults.text());
        if (textTemplate == null) {
            throw new IllegalArgumentException("map.text is required: the format has no default text");
        }
        Pattern bodyPattern = map.compiledBodyPattern();
        Set<String> storedOnlyFields = storedOnlyFields(map);
        if (map.splitFields() != null) {
            for (String name : map.splitFields().keySet()) {
                if (storedOnlyFields.contains(name)) {
                    throw new IllegalArgumentException("map.splitFields." + name
                            + ": field uses document.body and is stored-only; splitting is not allowed");
                }
            }
        }
        if (map.keys() != null) {
            for (String key : map.keys()) {
                if (storedOnlyFields.contains(key)) {
                    throw new IllegalArgumentException("map.keys: field \"" + key
                            + "\" uses document.body and is stored-only, so it cannot be a lookup key");
                }
            }
        }
        List<ChunkRecord> records = new ArrayList<>();
        Map<String, Integer> usedIds = new HashMap<>();
        Map<String, Integer> ordinals = new HashMap<>();
        for (Unit unit : units) {
            Map<String, List<String>> values = new HashMap<>(base);
            values.putAll(unit.values());
            if (bodyPattern != null) {
                Matcher matcher = bodyPattern.matcher(unit.text());
                if (matcher.find()) {
                    for (String group : bodyPattern.namedGroups().keySet()) {
                        put(values, Unit.BODY_GROUP + group, matcher.group(group));
                    }
                }
            }
            String key = Template.render(documentTemplate, values::get).strip();
            if (key.isEmpty()) {
                throw new IllegalArgumentException("map.document gives an empty key for "
                        + (unit.intro() ? "the text before the first heading"
                        : unit.heading() == null ? "a unit" : "\"" + unit.heading() + "\"")
                        + " in " + document.path() + "; give an alternative, as in {body.id|path.name}");
            }
            put(values, "document.key", key);
            for (JoinTable join : joins) {
                Map<String, List<String>> row = join.row(Template.render(join.on(), values::get));
                if (row != null) {
                    row.forEach((name, value) -> values.put(join.name() + "." + name, value));
                }
            }

            String title = Template.render(or(map.title(), defaults.title()), values::get).strip();
            put(values, "title", title);
            String slug = unit.intro() ? "intro" : slug(title);
            put(values, "slug", slug.isEmpty() ? "section" : slug);

            String breadcrumb = breadcrumb(document, unit, title, map, values);
            put(values, "breadcrumb", breadcrumb);

            String text = Template.render(textTemplate, values::get).strip();
            if (text.isEmpty()) {
                continue;
            }
            String id = Template.render(or(map.id(), defaults.id()), values::get).strip();
            if (id.isEmpty()) {
                throw new IllegalArgumentException("map.id gives an empty id for \"" + title
                        + "\" in " + document.path());
            }
            int seen = usedIds.merge(id, 1, Integer::sum);
            String uniqueId = seen == 1 ? id : id + "-" + seen;

            Map<String, List<String>> fields = fields(document, map, values);
            List<String> parts = TextParts.split(text, maxChars);
            for (int i = 0; i < parts.size(); i++) {
                int ordinal = ordinals.merge(key, 1, Integer::sum) - 1;
                records.add(new ChunkRecord(i == 0 ? uniqueId : uniqueId + "~" + (i + 1), key, title, breadcrumb,
                        parts.get(i), document.path(), ordinal, fields, storedOnlyFields));
            }
        }
        return records;
    }

    private static String breadcrumb(ParsedDocument document, Unit unit, String title, MapSettings map,
                                     Map<String, List<String>> values) {
        List<String> parts = new ArrayList<>();
        if (map.breadcrumb() != null) {
            for (String template : map.breadcrumb()) {
                String part = Template.render(template, values::get).strip();
                if (!part.isEmpty()) {
                    parts.add(part);
                }
            }
        } else {
            parts.add(document.title());
            for (String ancestor : unit.ancestors()) {
                if (!ancestor.equals(parts.getLast())) {
                    parts.add(ancestor);
                }
            }
            if (!title.isEmpty() && !title.equals(parts.getLast())) {
                parts.add(title);
            }
        }
        return String.join(ChunkRecord.BREADCRUMB_SEPARATOR, parts);
    }

    private static Map<String, List<String>> fields(ParsedDocument document, MapSettings map,
                                                    Map<String, List<String>> values) {
        Map<String, List<String>> fields = new LinkedHashMap<>();
        List<String> inherit = map.inheritFields() == null ? List.of(MapSettings.ALL_FIELDS) : map.inheritFields();
        if (inherit.contains(MapSettings.ALL_FIELDS)) {
            fields.putAll(document.fields());
        } else {
            for (String name : inherit) {
                List<String> inherited = document.fields().get(name);
                if (inherited != null) {
                    fields.put(name, inherited);
                }
            }
        }
        if (map.fields() != null) {
            for (var field : map.fields().entrySet()) {
                List<String> mapped = Template.values(field.getValue(), values::get);
                if (mapped.isEmpty()) {
                    fields.remove(field.getKey());
                } else {
                    fields.put(field.getKey(), mapped);
                }
            }
        }
        if (map.splitFields() != null) {
            for (var field : map.splitFields().entrySet()) {
                List<String> original = fields.get(field.getKey());
                if (original == null) {
                    continue;
                }
                Set<String> result = new java.util.LinkedHashSet<>();
                Pattern separator = Pattern.compile(Pattern.quote(field.getValue()));
                for (String value : original) {
                    for (String part : separator.split(value, -1)) {
                        String stripped = part.strip();
                        if (!stripped.isEmpty()) {
                            result.add(stripped);
                        }
                    }
                }
                if (result.isEmpty()) {
                    fields.remove(field.getKey());
                } else {
                    fields.put(field.getKey(), List.copyOf(result));
                }
            }
        }
        return Map.copyOf(fields);
    }

    static Set<String> storedOnlyFields(MapSettings map) {
        if (map.fields() == null) {
            return Set.of();
        }
        Set<String> fields = new java.util.HashSet<>();
        for (var field : map.fields().entrySet()) {
            for (String name : Template.names(field.getValue())) {
                if (name.equals("document.body") || name.endsWith(".document.body")) {
                    fields.add(field.getKey());
                    break;
                }
            }
        }
        return Set.copyOf(fields);
    }

    private static void put(Map<String, List<String>> values, String name, String value) {
        values.put(name, value == null || value.isEmpty() ? List.of() : List.of(value));
    }

    private static String or(String configured, String fallback) {
        return configured == null ? fallback : configured;
    }

    /** Lower-case letters and digits of the title joined by {@code -}; works for any script. */
    static String slug(String title) {
        StringBuilder out = new StringBuilder();
        boolean gap = false;
        for (int i = 0; i < title.length(); ) {
            int cp = title.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isLetterOrDigit(cp)) {
                if (gap && !out.isEmpty()) {
                    out.append('-');
                }
                out.appendCodePoint(Character.toLowerCase(cp));
                gap = false;
            } else {
                gap = true;
            }
        }
        String slug = out.toString().toLowerCase(Locale.ROOT);
        return slug.length() > 80 ? slug.substring(0, 80) : slug;
    }
}
