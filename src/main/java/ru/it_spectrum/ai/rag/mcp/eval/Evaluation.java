package ru.it_spectrum.ai.rag.mcp.eval;

import ru.it_spectrum.ai.rag.mcp.search.SearchHit;
import ru.it_spectrum.ai.rag.mcp.search.SearchPage;
import ru.it_spectrum.ai.rag.mcp.search.SearchService;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Measures how well search and lookup find what a question set expects (and avoid what
 * {@code notExpected} forbids): every entry is run in its applicable modes, and the rank of the
 * first record matching {@code expected} and any false positives matching {@code notExpected}
 * within the depth are recorded (docs/plan.md section 4, stage 4).
 *
 * <ul>
 *   <li>A reference in {@code expected} that names no record of the searched indexes is
 *       <em>unreachable</em>: no search can find it, so it is reported apart and left out of the
 *       expected-rank measures. An entry with no reachable {@code expected} reference and no
 *       {@code notExpected} reference is left out of measurement.</li>
 *   <li>Filter-only entries (no {@code question} or {@code lookup}, with {@code filters} and/or
 *       {@code filterExpression}) run in {@code lexical} mode only; {@code lookup} entries run in
 *       {@code lookup} mode only; text queries run in {@code lexical}, {@code vector} and
 *       {@code hybrid}.</li>
 *   <li>Ranks count records as a client sees them, after the limit of records per document
 *       that search and lookup apply.</li>
 * </ul>
 */
public final class Evaluation {

    /**
     * A hit within the evaluated depth that matched one or more {@code notExpected} references.
     *
     * @param rank  1-based rank of the hit in the page
     * @param hitId record address ({@code <index>/<record id>}) of the hit
     * @param refs  the {@code notExpected} references that matched the hit
     */
    public record Violation(int rank, String hitId, List<String> refs) {
    }

    /**
     * The outcome of one entry.
     *
     * @param question    the entry
     * @param reachable   its {@code expected} references that name a record
     * @param unreachable its {@code expected} references that name none
     * @param ranks       per mode with expected references, the rank of the first match from 1, or 0
     *                    when none is within the depth
     * @param found       per mode with expected references, how many reachable references matched within depth
     * @param violations  per mode when {@code notExpected} is present, the matching hits within depth
     *                    (empty when clean)
     * @param nanos       per mode evaluated, how long the call took
     */
    public record Outcome(
            QuestionSet.Question question,
            List<String> reachable,
            List<String> unreachable,
            Map<EvalMode, Integer> ranks,
            Map<EvalMode, Integer> found,
            Map<EvalMode, List<Violation>> violations,
            Map<EvalMode, Long> nanos) {
    }

    /**
     * The measures of one mode over the evaluated entries.
     *
     * @param mode                the mode
     * @param measured            entries with reachable {@code expected} references evaluated in this mode
     * @param first               entries found at rank 1
     * @param top5                entries found within rank 5
     * @param top                 entries found within the depth
     * @param mrr                 mean reciprocal rank
     * @param recall              mean share of the reachable references found within the depth
     * @param millis              mean milliseconds per call across all entries run in this mode
     * @param notExpectedChecked  entries with {@code notExpected} evaluated in this mode
     * @param notExpectedViolated entries with at least one {@code notExpected} violation within depth
     */
    public record Measures(
            EvalMode mode,
            int measured,
            int first,
            int top5,
            int top,
            double mrr,
            double recall,
            double millis,
            int notExpectedChecked,
            int notExpectedViolated) {

        public Measures(EvalMode mode, int measured, int first, int top5, int top,
                        double mrr, double recall, double millis) {
            this(mode, measured, first, top5, top, mrr, recall, millis, 0, 0);
        }
    }

    /**
     * @param depth    how many records of each call are looked at
     * @param outcomes one per entry, in the order of the set
     * @param modes    the modes requested/measured, in order
     * @param measures one per mode, in order
     */
    public record Report(int depth, List<Outcome> outcomes, List<EvalMode> modes, List<Measures> measures) {

        /** A group's name for the entries that have no value of the key. */
        public static final String NO_VALUE = "(none)";

        /**
         * The measures of each group of entries that share a value of {@code key}, by value in
         * alphabetical order and {@link #NO_VALUE} last. An entry with several values of the key
         * counts in each of their groups. Modes with no evaluated entries in a group are omitted
         * unless the group has no evaluated entries in any mode.
         */
        public Map<String, List<Measures>> groups(String key) {
            Map<String, List<Outcome>> byValue = new TreeMap<>();
            List<Outcome> without = new ArrayList<>();
            for (Outcome outcome : outcomes) {
                List<String> values = outcome.question().values(key);
                if (values.isEmpty()) {
                    without.add(outcome);
                }
                new LinkedHashSet<>(values).forEach(v -> byValue.computeIfAbsent(v, k -> new ArrayList<>()).add(outcome));
            }
            Map<String, List<Measures>> result = new LinkedHashMap<>();
            byValue.forEach((value, group) -> result.put(value, active(measure(group, modes))));
            if (!without.isEmpty()) {
                result.put(NO_VALUE, active(measure(without, modes)));
            }
            return result;
        }

        private static List<Measures> active(List<Measures> all) {
            List<Measures> filtered = all.stream()
                    .filter(m -> m.measured() > 0 || m.notExpectedChecked() > 0)
                    .toList();
            return filtered.isEmpty() ? all : filtered;
        }

        /** Number of entries evaluated in at least one mode. */
        public long measured() {
            return outcomes.stream().filter(o -> !o.nanos().isEmpty()).count();
        }

        /** Number of entries with neither {@code expected} nor {@code notExpected} references. */
        public long withoutReferences() {
            return outcomes.stream()
                    .filter(o -> o.question().expected().isEmpty() && o.question().notExpected().isEmpty())
                    .count();
        }

        /** Number of entries with evaluable references whose applicable mode was not among {@code modes}. */
        public long skippedByModes() {
            return outcomes.stream()
                    .filter(o -> o.nanos().isEmpty()
                            && (!o.reachable().isEmpty() || !o.question().notExpected().isEmpty()))
                    .count();
        }

        /** Whether any entry in the set defines {@code notExpected}. */
        public boolean hasNotExpected() {
            return outcomes.stream().anyMatch(o -> !o.question().notExpected().isEmpty());
        }
    }

    private final SearchService search;
    private final References references;

    /**
     * @param search     a search whose limits allow {@code depth} records per page and do not cut a
     *                   page by size
     * @param references how references name records
     */
    public Evaluation(SearchService search, References references) {
        this.search = search;
        this.references = references;
    }

    /**
     * @throws IllegalArgumentException for an unknown index, a bad filter or a mode the indexes do not have
     * @throws IOException              when an index cannot be read or a model fails
     */
    public Report run(List<String> collections, List<QuestionSet.Question> questions, List<EvalMode> modes,
                      int depth) throws IOException {
        return run(collections, questions, modes, depth, null);
    }

    /**
     * @param perDocument records of one document in the results, as {@code search} and {@code lookup}
     *                    take it; {@code null} for their default
     */
    public Report run(List<String> collections, List<QuestionSet.Question> questions, List<EvalMode> modes,
                      int depth, Integer perDocument) throws IOException {
        if (perDocument != null && perDocument < 1) {
            throw new IllegalArgumentException("perDocument must be at least 1");
        }
        List<SearchHit> all = search.all(collections);
        List<Outcome> outcomes = new ArrayList<>();
        for (QuestionSet.Question question : questions) {
            List<String> reachable = new ArrayList<>();
            List<String> unreachable = new ArrayList<>();
            for (String ref : question.expected()) {
                (all.stream().anyMatch(hit -> references.matches(ref, hit)) ? reachable : unreachable).add(ref);
            }
            Map<EvalMode, Integer> ranks = new LinkedHashMap<>();
            Map<EvalMode, Integer> found = new LinkedHashMap<>();
            Map<EvalMode, List<Violation>> violations = new LinkedHashMap<>();
            Map<EvalMode, Long> nanos = new LinkedHashMap<>();
            boolean hasNotExpected = !question.notExpected().isEmpty();
            if (!reachable.isEmpty() || hasNotExpected) {
                for (EvalMode mode : applicableModes(question, modes)) {
                    long start = System.nanoTime();
                    final SearchPage page;
                    try {
                        page = mode == EvalMode.LOOKUP
                                ? search.lookup(collections, question.lookup(), question.filters(),
                                        question.filterExpression(), depth, 0, perDocument)
                                : search.search(collections, question.question(),
                                        question.filters().isEmpty() ? null : question.filters(),
                                        question.filterExpression(), depth, 0, mode.searchMode().id(), perDocument);
                    } catch (IllegalArgumentException e) {
                        throw new IllegalArgumentException(question.id() + ": " + e.getMessage(), e);
                    }
                    nanos.put(mode, System.nanoTime() - start);
                    List<SearchHit> hits = page.hits();
                    if (!reachable.isEmpty()) {
                        int rank = 0;
                        for (int i = 0; i < hits.size(); i++) {
                            if (references.matchesAny(reachable, hits.get(i))) {
                                rank = i + 1;
                                break;
                            }
                        }
                        ranks.put(mode, rank);
                        found.put(mode, (int) reachable.stream()
                                .filter(ref -> hits.stream().anyMatch(hit -> references.matches(ref, hit))).count());
                    }
                    if (hasNotExpected) {
                        List<Violation> hitViolations = new ArrayList<>();
                        for (int i = 0; i < hits.size(); i++) {
                            SearchHit hit = hits.get(i);
                            List<String> matched = question.notExpected().stream()
                                    .filter(ref -> references.matches(ref, hit))
                                    .toList();
                            if (!matched.isEmpty()) {
                                hitViolations.add(new Violation(i + 1, hit.address(), matched));
                            }
                        }
                        violations.put(mode, List.copyOf(hitViolations));
                    }
                }
            }
            outcomes.add(new Outcome(question, List.copyOf(reachable), List.copyOf(unreachable),
                    ranks, found, violations, nanos));
        }
        return new Report(depth, List.copyOf(outcomes), List.copyOf(modes), measure(outcomes, modes));
    }

    private static List<EvalMode> applicableModes(QuestionSet.Question question, List<EvalMode> modes) {
        if (question.isLookup()) {
            return modes.contains(EvalMode.LOOKUP) ? List.of(EvalMode.LOOKUP) : List.of();
        }
        if (question.isFilterOnly()) {
            return modes.contains(EvalMode.LEXICAL) ? List.of(EvalMode.LEXICAL) : List.of();
        }
        return modes.stream().filter(mode -> mode != EvalMode.LOOKUP).toList();
    }

    /** The measures of each mode over the evaluated entries of {@code outcomes}. */
    static List<Measures> measure(List<Outcome> outcomes, List<EvalMode> modes) {
        List<Measures> measures = new ArrayList<>();
        for (EvalMode mode : modes) {
            int measured = 0;
            int first = 0;
            int top5 = 0;
            int top = 0;
            double rr = 0;
            double recall = 0;
            int notExpectedChecked = 0;
            int notExpectedViolated = 0;
            int timed = 0;
            long nanos = 0;
            for (Outcome outcome : outcomes) {
                if (outcome.ranks().containsKey(mode)) {
                    measured++;
                    int rank = outcome.ranks().get(mode);
                    if (rank > 0) {
                        top++;
                        rr += 1.0 / rank;
                        first += rank == 1 ? 1 : 0;
                        top5 += rank <= 5 ? 1 : 0;
                    }
                    recall += (double) outcome.found().get(mode) / outcome.reachable().size();
                }
                List<Violation> hitViolations = outcome.violations().get(mode);
                if (hitViolations != null) {
                    notExpectedChecked++;
                    if (!hitViolations.isEmpty()) {
                        notExpectedViolated++;
                    }
                }
                Long duration = outcome.nanos().get(mode);
                if (duration != null) {
                    timed++;
                    nanos += duration;
                }
            }
            measures.add(new Measures(mode, measured, first, top5, top,
                    measured == 0 ? 0 : rr / measured,
                    measured == 0 ? 0 : recall / measured,
                    timed == 0 ? 0 : nanos / 1e6 / timed,
                    notExpectedChecked, notExpectedViolated));
        }
        return List.copyOf(measures);
    }
}
