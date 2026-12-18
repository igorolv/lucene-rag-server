package ru.it_spectrum.ai.rag.mcp.tools;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.mcp.annotation.McpTool;
import org.springframework.ai.mcp.annotation.McpToolParam;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import ru.it_spectrum.ai.rag.mcp.api.SearchHitInfo;
import ru.it_spectrum.ai.rag.mcp.api.SearchResult;
import ru.it_spectrum.ai.rag.mcp.search.SearchPage;
import ru.it_spectrum.ai.rag.mcp.search.SearchService;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Map;

/**
 * The {@code lookup} tool group: exact lookups by declared key values, without naming
 * the field a value is in (docs/decisions.md D23). The fields searched are
 * {@code map.keys} of the sources; records need not belong to catalogs.
 */
@Service
@ConditionalOnProperty(prefix = "rag-mcp.tools", name = "lookup", havingValue = "true", matchIfMissing = true)
public class LookupTools {

    private static final Logger log = LoggerFactory.getLogger(LookupTools.class);

    private final SearchService search;

    public LookupTools(SearchService search) {
        this.search = search;
    }

    @McpTool(
            description = "Find records by an exact code, identifier, name or complete message. Searches only " +
                    "the key fields listed by describeKnowledge as keys. Narrow results with filters or " +
                    "filterExpression. If no records match, try search: the value may occur in text " +
                    "without being a key.",
            generateOutputSchema = true,
            annotations = @McpTool.McpAnnotations(readOnlyHint = true, destructiveHint = false, idempotentHint = true)
    )
    public SearchResult lookup(
            @McpToolParam(description = "Whole value of a declared key field, e.g. a code or complete table name; " +
                    "not a question or field name. describeKnowledge lists key fields as keys", required = true)
            String value,
            @McpToolParam(description = "Exact field values every result must have, e.g. {\"kind\": \"article\"}. " +
                    "describeKnowledge shows the fields and their values", required = false)
            Map<String, String> filters,
            @McpToolParam(description = "Conditions on fields in Spring AI filter syntax: ==, !=, in [...], " +
                    "nin [...], <, <=, >, >= on quoted text, && (or AND), || (or OR), NOT, parentheses. " +
                    "Values compare ignoring case; must hold together with filters", required = false)
            String filterExpression,
            @McpToolParam(description = "Page size; the server applies its own default and maximum", required = false)
            Integer limit,
            @McpToolParam(description = "nextOffset of the previous page", required = false)
            Integer offset,
            @McpToolParam(description = "Most sections of one document in the results, default 1. Raise it to " +
                    "read several sections of a document found; rows of catalogs and tables are not limited",
                    required = false)
            Integer perDocument) {
        log.info("Tool call: lookup valueChars={} filters={} filterExpressionChars={} limit={} offset={} perDocument={}",
                value == null ? 0 : value.length(), filters == null ? List.of() : filters.keySet(),
                filterExpression == null ? 0 : filterExpression.length(), limit, offset, perDocument);
        final SearchPage page;
        try {
            page = search.lookup(null, value, filters, filterExpression, limit, offset, perDocument);
        } catch (IOException e) {
            throw new UncheckedIOException("The index could not be read: " + e.getMessage(), e);
        }
        List<SearchHitInfo> hits = page.hits().stream().map(hit -> new SearchHitInfo(hit.address(),
                hit.breadcrumb(), hit.source(), hit.score(), hit.snippet(), hit.fields())).toList();
        return new SearchResult(page.total(), hits, page.nextOffset(), page.truncated(), null, null);
    }
}
