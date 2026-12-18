# Search

How the `search`, `lookup` and `getDocument` tools and the `rag-search` command find records, how
the server bounds what one call returns, how `fieldValues`, `relatedRecords` and `explainSearch`
help look around and tune, and how `rag-eval` measures search on a question set.

- [What is searched](#what-is-searched)
- [Choosing search or lookup](#choosing-search-or-lookup)
- [Describing the knowledge](#describing-the-knowledge)
- [Modes](#modes)
- [Queries](#queries)
- [Filters](#filters)
- [Exact lookup](#exact-lookup)
- [Results](#results)
- [Limits](#limits)
- [Browsing](#browsing)
- [Explaining a search](#explaining-a-search)
- [The rag-search command](#the-rag-search-command)
- [Measuring search](#measuring-search)
- [Known limits](#known-limits)

## What is searched

`search`, `lookup` and `explainSearch` take no index: each searches every built index of the
data directory as one (docs/decisions.md D82). A search is narrowed by [filters](#filters) on the
fields of records, such as `kind` or `project`, never by naming an index. Records of all indexes
are ranked together, with shared term statistics, so their BM25 scores are comparable. The
`rag-search` and `rag-eval` commands still take the names of the indexes to search: they are the
operator's tools.

When `RAG_MCP_INDEXES` (`rag-mcp.indexes`) is set to a comma-separated list of index names, the
server exposes only those built indexes across `search`, `lookup`, `getDocument`,
`describeKnowledge`, `listIndexes`, `fieldValues`, `relatedRecords`, `explainSearch`, and `rag://`
resources; unlisted indexes in `RAG_MCP_DATA_DIR` are ignored, and any configured name not built
there logs a `WARN` at startup. Leave it empty to serve every built index.

## Choosing search or lookup

- Use `search` for a question, description, words or a text fragment; it searches passage text
  and ranks by relevance. For example, `query: "how is customer_id assigned?"`.
- Use `lookup` when you have a whole value of a declared key field, such as a code or table
  name: `value: "customer_id"`. `describeKnowledge` lists the **field names** under `keys`,
  not example key values. Lookup is not limited to catalogs; documents can have keys too.
- To select records by metadata alone, use `search` with `filters` and/or `filterExpression`
  and no query, for example `filters: {"domain": "sales"}`. A field need not be a lookup key
  to be filterable.
- Filters narrow either tool; they do not change how its query or value is matched. For example,
  lookup with `value: "customer_id"` and `filters: {"domain": "sales"}` still requires a key
  match, then restricts it to that metadata scope. Lookup returns index order, not relevance order.
- A lookup with no matches does not prove the value is absent from the knowledge: it might occur
  only in passage text or in a non-key field. Retry `search` with the value as `query` (keeping
  the filters if that scope is still intended); use filter-only search for a known non-key field.

## Describing the knowledge

**`describeKnowledge`** (group `knowledge`) tells an assistant what is here and how to narrow a
search; calling it is not required, since every search covers everything. It returns:

- `projects`: each value of the field `project` with the number of records that have it.
- `sections`: one per built index, with `label` (the index name, a label and not an argument of
  any tool), `project`, the `description` the operator wrote, `records`, the `keys` that `lookup`
  matches, and `fields`: each field with `distinct`, how many different values it has, and for a
  field of at most 15 values the `values` themselves with the number of records of each.

It reads only the manifests of the built indexes ([indexes.md](indexes.md#what-a-built-index-is)),
so it opens no index and needs no indexes file. What only an operator acts on, such as indexes
that are not built, configuration errors and model problems, is in `listIndexes` of the `admin`
group ([indexes.md](indexes.md#building)).

## Modes

`search` ranks records in one of three modes, chosen by its `mode` argument (`--mode` of
`rag-search`):

| Mode | Ranks by | Finds |
|---|---|---|
| `lexical` | BM25 over the words of the query | passages with the query's words, in any word form |
| `vector` | similarity of the embedded query to the embedded records | passages close in meaning, also without shared words |
| `hybrid` | both lists fused by reciprocal rank fusion | either; a passage high in both lists ranks first |

- **Default:** `hybrid` when a searched index has vectors and the call has a query; `lexical`
  otherwise. An index has vectors when its `indexes.json` entry names a model
  ([indexes.md](indexes.md#vectors)).
- `vector` searches the indexes that have vectors and leaves the others out; it is an error only
  when no searched index has vectors. In `hybrid`, indexes without vectors take part through the
  BM25 list only.
- `vector` and `hybrid` need a query; a call with filters only lists records as in `lexical`.
- **The model must be at hand.** The query is embedded by the model the index was built
  with, from `<data-dir>/models/<model>/` or the Spring AI bean it names. When the files are
  missing or are not the files the index was built with (their SHA-256 is in the manifest),
  or the bean cannot embed:
  - a call without `mode` is searched `lexical`, and the result says why in `notice`
    (`rag-search` prints it as a `NOTE:` line);
  - a call that asks for `vector` or `hybrid` is an error that says so.

  `listIndexes` shows the model of each index (`model`) and, in `modelProblem`, why it
  cannot be used as far as is known without loading it: a type the server lacks or missing files;
  once loaded, also other files than the index was built with. The first search that needs
  the model loads it, which takes a few seconds; a model whose files are replaced is seen after a
  restart.
- **Fusion:** a record (or document group) at rank *r* of a list scores 1 / (20 + *r*) for that
  list, and the scores of the lists add up (docs/decisions.md D100). Indexes built with the same
  model are one vector list; indexes of different models are separate lists. With the default
  `perDocument: 1`, each list is collapsed to its best section per document (leaving standalone
  catalog, table and row-format records separate) before fusion so BM25 and vector hits on
  different sections of one document combine; the returned section comes from the list with the
  larger contribution (ties go to BM25 for snippet highlighting). With `perDocument > 1`, lists are
  fused per record (`TopDocs.rrf`) and then capped per document.
- **Scores:** in `lexical` the BM25 score; in `vector` the cosine similarity scaled to 0…1; in
  `hybrid` the fusion score, below 0.10. Compare scores within one search only.
- **Candidates:** each list of a `vector` or `hybrid` search contributes its best 100 records or
  distinct documents (more when a page reaches further; with `perDocument: 1` in `hybrid`, BM25
  fetches deep enough for 100 distinct groups and kNN fetches 200 candidates before collapsing),
  so `total` is the number of fused candidates, not of all matches, and paging ends there.

## Queries

The rules below are those of the lexical part: `lexical` mode and the BM25 list of `hybrid`.
`vector` embeds the query as it is; phrases, stop words and word forms do not apply there.

- **Words are optional.** A record matching more of the words, or matching them in its breadcrumb
  (document title and headings), ranks higher. A whole question can be passed as it is.
- **Quotes make a phrase:** `"очередь разбора"` matches these words next to each other, in this
  order.
- **Word forms match** in Russian and English: `платежей` finds `платёж`, `retrying` finds
  `retries`. Every text is indexed with both stemmers, so the language is not declared.
- **Case** does not matter, and `ё` matches `е`.
- Common **stop words** (`и`, `в`, `the`, …) are ignored; a query of stop words alone finds
  nothing.
- **No wildcards, fuzzy matching or boolean operators** in the query; conditions on fields are
  [filters](#filters).
- A query has at most 1,000 characters.

## Filters

Two arguments of `search` and `lookup` select records by their fields; a call may give either,
both or neither.

- `filters` maps a field name to a value every result must have: `{"kind": "article"}`. Several
  entries must all hold.
- `filterExpression` is a condition in the filter syntax of Spring AI, for what a map cannot say:
  `kind == 'playbook' || tags in ['refunds', 'payments']`. With both, the expression must hold
  together with the map.

What applies to both:

- Fields are the document fields of the records ([indexes.md](indexes.md#mapping));
  [`describeKnowledge`](#describing-the-knowledge) returns them with their values. A field name is known when at
  least one searched index has it; an unknown field name is an error that lists the known ones.
- A condition on a field narrows the search to the indexes whose records have that field: a
  record without the field does not equal any value. `!=`, `nin` and `NOT` hold for a record
  without the field, so they keep every record of the other indexes. The field `project` is set by the index
  ([indexes.md](indexes.md#the-indexes-file)): `{"project": "billing"}` keeps the records of one
  project, `project IS NULL` those of indexes without a project.
- A value matches exactly, without regard to case and surrounding blanks. A field with several
  values matches when one of them equals the value.
- In `search`, with filters or an expression the query may be omitted: the call then lists the matching records
  in index order.
- They apply to every mode: the vector list holds only records that pass them.

### Filter expressions

| Write | Holds when |
|---|---|
| `kind == 'article'` | the field has the value |
| `kind != 'article'` | the field does not have the value; a record without the field holds |
| `tags in ['refunds', 'payments']` | the field has one of the values |
| `tags nin ['refunds']` | the field has none of the values; a record without the field holds |
| `tables IS NULL`, `tables IS NOT NULL` | the record has no value of the field, or has one |
| `id >= 'playbook'`, also `>`, `<`, `<=` | a value of the field sorts after or before this text |
| `a && b`, `a AND b` | both hold |
| `a \|\| b`, `a OR b` | either holds |
| `NOT (a)` | `a` does not hold; parentheses group conditions |

- Values are in single or double quotes. A number or `true`/`false` without quotes is compared as
  the text it is written as: `year == 2026` is `year == '2026'`.
- `<`, `<=`, `>` and `>=` compare text, ignoring case, so `'10' < '9'`. They take quoted values
  only and suit values of one width, such as dates written `2026-01-01`; a number without quotes
  is an error.
- An expression has at most 1,000 characters. One that does not parse is an error with an
  example.
- The syntax is Spring AI's `FilterExpressionTextParser`; the server turns the parsed expression
  into a Lucene query.

## Exact lookup

`lookup` finds records by a declared key value without the name of the field it is in: a code, an
identifier, a class or table name, a message text. It is for the case where the caller has the
value, as an error text from a screen or a parameter code, and not the words to describe it.
It searches both catalog rows and documents with declared keys, not arbitrary metadata or passage
text; see [Choosing search or lookup](#choosing-search-or-lookup).

- The value is compared whole with every value of the key fields of the indexes: without
  surrounding blanks and ignoring case, as a filter compares. Words are not matched one by one,
  word forms do not match, and a part of a value finds nothing.
- The key fields are those the operator listed in `map.keys` of the sources
  ([indexes.md](indexes.md#mapping)); `describeKnowledge` shows them as `keys`. An index without
  keys is skipped; when no index has keys, the lookup is an error. `rag-search --lookup` naming
  only indexes without keys is an error that lists the indexes that have keys.
- Optional `filters` (field name to string value) and `filterExpression` use exactly the
  [same syntax, semantics and validation as search](#filters), including multivalued fields,
  missing fields and fields known in only some of the searched indexes. When both are given,
  both must hold. They restrict the exact key matches directly in Lucene, before `total`,
  per-document collapsing, pagination and the response limits; they do not change hit order.
  `value` is still required; lookup takes neither a full-text query nor a semantic search mode.
  Existing indexes need no rebuild.
- Results come in index order, with the passage as the snippet, and are paged and capped like
  the results of `search`. By default at most one section per document is returned (the first
  matching section in document order); `perDocument` raises that limit, while standalone rows of
  catalogs, tables (`split.tableRows`) and row formats are never dropped. `total` still counts
  every matching record, so a page may end, without `nextOffset`, before `total` is reached.
  `getDocument` reads a hit in full.
- With a field name at hand, `search` with `filters` and no query is the same exact match on that
  field alone.

For example, these are arguments to the MCP `lookup` tool (no index name):

```json
{"value": "customer_id", "filters": {"domain": "sales"}, "limit": 10}
```

```json
{"value": "customer_id", "filterExpression": "domain in ['sales', 'common'] && kind == 'table'", "limit": 10}
```

Omitting both filters preserves the unfiltered lookup: `{"value": "customer_id", "limit": 10}`.

## Results

`search` returns a page of hits, best first: `id`, `breadcrumb`, `source` (the file, relative to
its source), `score`, a `snippet` — part of the passage around the matches of the
query's words, with the matches in `**bold**`; a passage found by its vector alone may have no
bold words — and `fields` (the document's fields, name to values). `mode` says how the page was ranked. `total` counts all matching records (fused
candidates in `vector` and `hybrid`); pass `nextOffset` as `offset` with the same arguments for the
next page.

**One section per document.** By default `search` and `lookup` return at most one section of
each document (the best ranked section in `search`, the first matching section in document order in
`lookup`); its other sections drop out, so a page shows more different documents instead of
several sections of one. `perDocument` (`--per-document` of `rag-search`) raises the number, for
example to read more of a document already found. It applies to the sections of a document (a
Markdown source cut by headings, or a PDF cut by outline). A row of a catalog, a table (`split.tableRows`) or a file of
another format stands alone and is never dropped. `total` still counts every matching record, so a
page may end, without `nextOffset`, before `total` is reached.

**The id of a record** is `<index>/<record id>`, for example
`docs@billing/article.billing.refunds#statuses`: the name of the index the record is in, a `/`,
and the id the record has in that index ([indexes.md](indexes.md#mapping)). An index name holds no
`/`, so the id is split at the first one. Every tool that takes a record takes this id as a hit
gives it; an id without the index part, or with an index that is not built, is an error that says
so and shows an example.

`getDocument` takes a hit's `id` and returns the full passage with the document's fields, its key
and the record's position in the document.

**Reading a whole document.** Search finds small records; a model with a large context can read
what is around them (docs/decisions.md D92). `getDocument` takes `scope`:

| `scope` | What `text` holds |
|---|---|
| `record` (default) | The record's passage, as above |
| `document` | Every section of the record's document, in document order, from the first |
| `rest` | The sections from the record to the end of its document |

- Each section comes after a `## ` line with its breadcrumb; the parts of a record cut by
  `split.maxChars` (`~2`, `~3`) share the breadcrumb and get the line once.
- The text is cut to `RAG_MCP_RESPONSE_MAX_CHARS` at a section boundary. `sections` counts the
  sections in the text and `sectionsInDocument` those of the document; `nextId` names the first
  section left out, and `getDocument(nextId, scope: rest)` reads on. A first section longer than the
  cap is cut inside, as `record` cuts it.
- A row of a catalog or a table (`split.tableRows`) stands alone, as in search results: it is read
  alone, whatever the scope.
- `ordinal` is the position of the first section in the text.

**A record as a resource.** The same record is the MCP resource `rag://{index}/{id}`, `rag://`
followed by the id of a hit, as Markdown: the breadcrumb as the heading, a list of the id, the
source and the fields (a nested list), then the passage, cut to the response size cap as `getDocument` is. A client can show it
or attach it to a conversation without a tool call. The values in the URI are percent-encoded
(an id holds `#` and often `/`), for example
`rag://docs%40billing/article.billing.refunds%23statuses`. A client that supports completion
suggests both values: `index` from the built indexes whose name starts with what is
typed, ignoring case, and `id` from the ids of the chosen index that start with it, in id
order, at most 100. The resource and its completion belong to the `search` group.

## Limits

The server bounds every response, whatever a call asks for. Lower the values for a model with a
small context.

| Variable | Default | Meaning |
|---|---|---|
| `RAG_MCP_SEARCH_DEFAULT_LIMIT` | 10 | Hits per page when a call names no `limit` |
| `RAG_MCP_SEARCH_MAX_LIMIT` | 50 | The most hits per page a call can get |
| `RAG_MCP_RESPONSE_MAX_CHARS` | 20000 | Characters of snippet text in one `search` response, and of passage text in one `getDocument` response; at least 500 |

A snippet is at most about 600 characters. When the size cap ends a page early, the result has
`truncated: true` and `nextOffset` continues from the first hit that did not fit.

**For a model with a small context** (measured on the first real corpus, `docs/plan.md` stage 4):
a page of 10 hits carried about 4,300 characters of snippets, a page of 5 about 2,000, and 5 hits
still held the expected record for 14 of 17 questions against 15 for 10. A starting point:

| Variable | Strong model (defaults) | Small context | Large context |
|---|---|---|---|
| `RAG_MCP_SEARCH_DEFAULT_LIMIT` | 10 | 5 | 20 |
| `RAG_MCP_SEARCH_MAX_LIMIT` | 50 | 10 | 100 |
| `RAG_MCP_RESPONSE_MAX_CHARS` | 20000 | 4000 | 100000 |

**For a model with a large context** (hundreds of thousands of tokens): on the first real corpus
the expected source was within 20 hits for 71 of 75 questions and within 50 for 73, against 64
within 5; for a developer's questions to the evidence maps, 11 of 12 within 20 against 8 within 5.
Such a model gains by reading deeper pages and whole documents (`getDocument` with
`scope: document`), not by larger records: `split.maxChars` follows the input limit of the
embedding model ([indexes.md](indexes.md#what-is-embedded)) whatever model reads the results. A
page of 20 hits is about 9,000 characters of snippets; 100,000 characters of a `getDocument` text
hold a large evidence map whole.

## Browsing

The `browse` group helps a client find its way without a query. Listing the records that have
some field values is `search` with `filters` and no query.

**`fieldValues`** takes a `field` and returns the values of that field over every index with the
number of records of each, most frequent first: 50 by default, `limit` up to 200, and
`distinct`, how many values there are in all. `filters` and `filterExpression`, as in
[`search`](#filters), count only the records that pass them, for example the values of `kind`
in one project. `prefix` keeps the values that start with it, ignoring case. A field no index has
is an error that lists the known ones. A value is written as a record has it, and passed in
`filters`, together with the same filters, it finds exactly the records it counts.

**`relatedRecords`** takes the `id` of a record and returns what is around it, inside the index of
the record:

- `sections`: the other sections of its document nearest to it by position, in document order.
  A row of a catalog or a table stands alone and has none.
- `similar`: the records most like it outside its document (outside itself for a row), best
  first, each with the start of its text as the snippet. In an index with vectors they are
  compared by the stored vectors, so no model is loaded (`similarBy: vector`); without vectors, by
  the words the record shares with them (`similarBy: words`).

`limit` (5 by default, up to the server's maximum page size) applies to each list.

## Explaining a search

**`explainSearch`** of the `debug` group shows why a search finds what it finds. It takes the
arguments of `search` (`query`, `filters`, `filterExpression`, `mode`), an
optional `id` of a record to explain, as a hit gives it, and `limit`, and returns:

- `terms` and `englishTerms`: the query's words as the Russian and the English analysis index
  them. A stop word is gone, a word is cut to its stem; a word that is not there cannot match.
- `matching`: how many records the words and filters match.
- `ranked`: the first records of the ranking with, for each, `rank`, `lexicalRank` (its place
  among the records the words match) and `vectorRank` (its place among the records nearest to the
  query vector). The limit of sections per document of `search` is not applied here, so a section
  it would drop is shown too.
- With `id`, `target`: the same for that record, looked for among the first 1,000 of each list,
  and `targetMatchesWords` and `targetPassesFilters`. A record the words do not match has no
  `lexicalRank`; one the filters exclude is in no list.
- `notice`, as in `search`, when a missing model made the search run by words.

A typical use is a question whose expected record `rag-eval` reports as missed: explain the
question with that record's id, and see whether the words do not reach it (look at `terms`), the
filters exclude it, or it ranks low in one list.

## The rag-search command

Searches from the command line with the same search and the same limits, without a chat model.
It starts the application without the MCP server, about a second, so its embedding models are the
server's; a `vector` or `hybrid` search loads the model in the command's process:

```bash
java -jar lucene-rag-server.jar rag-search docs@billing "отмена платежа" --limit 5
```

```bash
java -jar lucene-rag-server.jar rag-search docs@billing,api@billing --filter kind=playbook
```

```bash
java -jar lucene-rag-server.jar rag-search docs@billing --filter-expression "kind == 'article' && tags in ['refunds']"
```

```bash
java -jar lucene-rag-server.jar rag-search docs@billing "деньги вернулись клиенту" --mode vector
```

```bash
java -jar lucene-rag-server.jar rag-search catalogs@billing --lookup PAYMENT_STATUS_ENUM
```

```powershell
java -jar lucene-rag-server.jar rag-search catalogs@billing --lookup customer_id --filter domain=sales --filter-expression "kind == 'table'" --limit 10
```

Unlike the tools, the command names what it searches: the first argument is one or more index
names separated by commas; the remaining words are the
query. Each hit is printed with its breadcrumb, its id (`<index>/<record id>`), source and score,
and its snippet. `--filter name=value` may be repeated; `--filter-expression` takes one
[filter expression](#filter-expressions). `--per-document N` shows up to N sections of a document
([Results](#results)). `--mode lexical|vector|hybrid` chooses the
[mode](#modes); without it the default applies, and the last line names the mode used.
`--lookup value` makes an [exact lookup](#exact-lookup) instead; it accepts `--limit` and
`--per-document`, `--filter` and `--filter-expression`, and takes no query and no mode. Exit codes: 0 searched (also with no matches), 1
unexpected error, 2 wrong usage, an unknown index, filter field or mode, or an expression that
does not parse, 4 an index could not be read, 5 the embedding model of an index is missing or
is not the one it was built with.

## Measuring search

`rag-eval` searches every question of a question set in every mode and reports how high the
records each question expects rank. It searches as the `search` tool does, without the response
limits, and runs without a chat model:

```bash
java -jar lucene-rag-server.jar rag-eval docs@billing,data@billing,queue@billing C:/projects/billing/knowledge/eval/questions.jsonl --ref data=table --ref symptom=number
```

```
Questions: 20 read, 17 measured, 3 left out (0 without references, the others with no reference that names a record)
References that name no record: 9 (spec: 9)

mode          @1      @5     @10    MRR recall@10  ms/query
lexical     9/17   15/17   16/17   0.69      0.75        24
vector      6/17   14/17   17/17   0.55      0.76       120
hybrid      9/17   15/17   17/17   0.69      0.76        23
```

**The question set** is a JSONL file, one entry per line:
- `question`: the text searched. May be omitted or blank when `filters` or `filterExpression` is
  present (filter-only listing, measured in `lexical` mode).
- `filters`: optional JSON object of `field` to string `value`, passed to `search` or `lookup` as `filters`.
- `filterExpression`: optional Spring AI filter expression string, passed to `search` or `lookup` as
  `filterExpression`.
- `lookup`: optional exact value passed to `lookup` (mutually exclusive with `question`,
  but may be combined with `filters` and `filterExpression`), measured in its own `lookup` mode.
- `expected`: a list of references to the records that answer the entry.
- `notExpected`: optional list of references (same syntax as `expected`) to false-positive records
  that must not appear within the depth; when present, the report tracks violations in `fp@N`,
  a `Not-expected violations:` summary line, and `--details`.
- `id`: names the entry in the details.

For a filtered exact lookup, for example:

```jsonl
{"id":"sales-key","lookup":"customer_id","filters":{"domain":"sales"},"filterExpression":"kind == 'table'","expected":["table.sales.customer"],"notExpected":["table.archive.customer"]}
```

Any other key whose value is a string, a number or a list of them is a value of the
question that `--group-by` groups by, such as `"subsystem": "billing"` or
`"type": ["how-to", "status"]`; `id`, `question`, `filters`, `filterExpression`, `lookup`,
`expected` and `notExpected` are reserved, and other keys are ignored.

**A reference names a record** when it is
- the record's document key or id (`article.billing.refunds`);
- the record's source path, also written from a directory above the source
  (`catalogs/menu/menu.tsv` names the records of `menu.tsv`);
- `prefix:value`, and a field of the record has the value, compared as a filter compares. The
  field is the one `--ref prefix=field` maps the prefix to, else the field named as the prefix:
  with `--ref data=table`, `data:PAYMENT` names the records whose field `table` is `PAYMENT`.

**What is measured:**
- A reference that names no record of the indexes cannot be found by any search. It is counted
  by prefix and left out; a question with no reference that names a record is left out too. Add the
  index, the mapping or the field that makes it reachable, or accept it as a gap.
- Ranks count records as a client sees them, after the [one section per document](#results)
  limit; `--per-document N` measures with another limit.
- `@1`, `@5` and `@N`: the questions whose first expected record is at rank 1, within 5, and within
  the depth N. `MRR`: the mean of 1 / rank, 0 when not found within the depth. `recall@N`: the mean
  share of a question's references found within the depth. `ms/query`: the mean time of one
  search; the first vector search includes loading the model.

**Options:** `--limit N` sets the depth (default 10, at most 100). `--modes lexical,hybrid,lookup`
chooses the modes; without it every applicable mode runs (`lexical`, plus `vector` and `hybrid`
when at least one index has vectors and the set has text queries, and `lookup` when the set has
`lookup` entries). `--ref prefix=field` may be repeated. `--per-document N` measures
search and lookup with that limit instead of the default 1. `--group-by key` adds a table after the first
with the measures of each value of that key, by value in alphabetical order; a question with a
list of values counts in each of their groups, and the questions without the key make the group
`(none)`. It may be repeated, a table per key. `--details` adds a line per
question with its rank in each mode (`-` when not found; `ok`/`fail` when only `notExpected` is
checked), any `notExpected` matches (`@<rank> <ref>`), and the references that name no record.

Exit codes: 0 measured, 1 unexpected error, 2 wrong usage, an unknown index or mode, or a
question file that cannot be read, 4 an index could not be read, 5 the embedding model of an
index is missing or is not the one it was built with.

## Known limits

- Lexical search does not find a passage that uses other words than the query; retry with
  synonyms, or use `vector` or `hybrid` on an index with vectors.
- A vector covers at most `maxTokens` of a record (512 tokens for E5); the rest of a longer
  record is found by its words only.
- How well each mode finds the right passage has been measured on one question set only; tuning is
  stage 4 of [plan.md](plan.md) section 4.
- The Snowball stemmer does not join irregular Russian forms (`письмо` and `писем`).
- Snippets are cut at sentence boundaries found in Markdown source, so a snippet may start with a
  heading marker or contain a whole table row.
