import java.io.*;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.*;

/**
 * Integration test for ExperimentalWorkQuery against prod ES.
 *
 * Replicates the EXACT query structure from ExperimentalWorkQuery.java
 * including two-level function_score, status weighting, and date decay.
 *
 * Status weights: COMING(<3mo)=2.5, ACTIVE=1.5, ONHOLD=0.7, INACTIVE=0.4
 * Date decay: origin=2026, scale=10, decay=0.7, weight=1.1
 */
public class TestExperimentalWorkQuery {

    private static String ES_HOST;
    private static String ES_API_KEY;

    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) throws Exception {
        loadConfig();

        // Debug mode: pass a query as argument to dump results
        if (args.length > 0) {
            String query = args[0];
            int size = args.length > 1 ? Integer.parseInt(args[1]) : 15;
            System.out.printf("Debug search: \"%s\" (top %d)%n", query, size);
            System.out.println("=".repeat(90));
            var hits = search(query, size);
            for (int i = 0; i < hits.size(); i++) {
                double score = getScore(hits.get(i));
                String title = getTitle(hits.get(i));
                String author = getAllText(hits.get(i)).replace(title, "").trim();
                System.out.printf("%2d. [%10.0f] %-55s - %s%n", i + 1, score, title.substring(0, Math.min(55, title.length())), author.substring(0, Math.min(40, author.length())));
            }
            return;
        }

        System.out.println("=".repeat(90));
        System.out.println("EXPERIMENTAL WORK QUERY - INTEGRATION TESTS (prod)");
        System.out.println("=".repeat(90));
        System.out.println("Status weights: COMING(<3mo)=2.5, ACTIVE=1.5, ONHOLD=0.7, INACTIVE=0.4");
        System.out.println("Date decay: origin=2026, scale=10, decay=0.7, weight=1.1");
        System.out.println();

        // Ranking tests - verify specific books appear in expected positions
        testRanking();

        // Status weighting tests
        testStatusWeighting();

        // Date decay tests
        testDateDecay();

        // Regression tests from Python test suite
        testRegressions();

        // Summary
        System.out.println();
        System.out.println("=".repeat(90));
        int total = passed + failed;
        System.out.printf("RESULTS: %d/%d passed (%d%%)%n", passed, total, total > 0 ? (passed * 100 / total) : 0);
        System.out.println("=".repeat(90));

        if (failed > 0) {
            System.exit(1);
        }
    }

    // ========== TEST GROUPS ==========

    private static void testRanking() throws Exception {
        section("RANKING TESTS");

        // Erlend Loe: "Olav og bokstavene" (COMING, 2026, 3 authors) should be in top 10
        assertInTopN("Erlend Loe", "Olav og bokstavene", 10,
                "COMING book with 3 authors should rank in top 10");

        // Katrine Engberg: 2026 book should be above 2025 book
        assertRankedAbove("Katrine Engberg", "De uønskedes paradis", "hvite",
                "2026 book should rank above 2025 book (date decay)");

        // Exact title match
        assertInTopN("harry potter", "Harry Potter", 3,
                "Exact title match in top 3");

        // Author search
        assertInTopN("Houellebecq", "Houellebecq", 3,
                "Exact author match in top 3");

        // Fuzzy author
        assertInTopN("hullebekk", "Houellebecq", 5,
                "Fuzzy author match (hullebekk -> Houellebecq) in top 5");

        // Latest book should rank above re-editions (ACTIVE-only > ACTIVE+INACTIVE)
        assertInTopN("Dan Brown", "secret of secrets", 1,
                "Latest Dan Brown book should be #1");

        // ACTIVE book should rank above INACTIVE textbooks with same title
        assertInTopN("Spenn", "Nors", 1,
                "Spenn by Nors (ACTIVE) should be #1 over INACTIVE textbooks");

        // ACTIVE-only should rank above ACTIVE+INACTIVE with same title match
        assertInTopN("Gjenferd", "Hustvedt", 3,
                "Gjenferd by Hustvedt (ACTIVE) in top 3");
    }

    private static void testStatusWeighting() throws Exception {
        section("STATUS WEIGHTING TESTS");

        // ACTIVE should score higher than INACTIVE for similar queries
        var harryHits = search("Harry Potter", 30);
        var activeScores = new ArrayList<Double>();
        var inactiveScores = new ArrayList<Double>();

        for (var hit : harryHits) {
            var statuses = getStatuses(hit);
            double score = getScore(hit);
            if (statuses.equals(Set.of("ACTIVE"))) activeScores.add(score);
            else if (statuses.equals(Set.of("INACTIVE"))) inactiveScores.add(score);
        }

        if (!activeScores.isEmpty() && !inactiveScores.isEmpty()) {
            double bestActive = activeScores.get(0);
            double bestInactive = inactiveScores.get(0);
            double ratio = bestActive / bestInactive;

            assertCondition(bestActive > bestInactive,
                    String.format("ACTIVE (%.0f) > INACTIVE (%.0f), ratio=%.2f",
                            bestActive, bestInactive, ratio),
                    "ACTIVE should score higher than INACTIVE");
        }

        // Mixed status (ACTIVE+INACTIVE) should get ACTIVE boost via scoreMode=Max
        var mixedScores = new ArrayList<Double>();
        for (var hit : harryHits) {
            var statuses = getStatuses(hit);
            if (statuses.contains("ACTIVE") && statuses.contains("INACTIVE")) {
                mixedScores.add(getScore(hit));
            }
        }

        if (!mixedScores.isEmpty() && !inactiveScores.isEmpty()) {
            double avgMixed = mixedScores.stream().mapToDouble(d -> d).average().orElse(0);
            double avgInactive = inactiveScores.stream().mapToDouble(d -> d).average().orElse(0);

            assertCondition(avgMixed > avgInactive,
                    String.format("Mixed avg (%.0f) > Inactive avg (%.0f)", avgMixed, avgInactive),
                    "Mixed (ACTIVE+INACTIVE) should score higher than INACTIVE-only");
        }
    }

    private static void testDateDecay() throws Exception {
        section("DATE DECAY TESTS");

        // Search for an author with books across multiple years
        // Newer books should generally score higher (all else equal)
        var hits = search("Katrine Engberg", 10);

        Double score2026 = null;
        Double score2025 = null;
        String title2026 = null;
        String title2025 = null;

        for (var hit : hits) {
            int year = getYear(hit);
            var statuses = getStatuses(hit);
            // Only compare books with same status (ACTIVE) and 1 author
            if (statuses.contains("ACTIVE") && getAuthors(hit).size() == 1) {
                if (year == 2026 && score2026 == null) {
                    score2026 = getScore(hit);
                    title2026 = getTitle(hit);
                }
                if (year == 2025 && score2025 == null) {
                    score2025 = getScore(hit);
                    title2025 = getTitle(hit);
                }
            }
        }

        if (score2026 != null && score2025 != null) {
            double diff = ((score2026 / score2025) - 1) * 100;
            assertCondition(score2026 > score2025,
                    String.format("%s (2026, %.0f) > %s (2025, %.0f), diff=%.1f%%",
                            title2026, score2026, title2025, score2025, diff),
                    "2026 book should score higher than 2025 book");
        }
    }

    private static void testRegressions() throws Exception {
        section("REGRESSION TESTS");

        // Key searches from Python test suite
        String[][] cases = {
                {"9788202792947", "harry potter", "EAN lookup"},
                {"harry potter", "harry potter", "Exact match"},
                {"harry poter", "harry potter", "Fuzzy typo"},
                {"houellebecq", "houellebecq", "Exact author"},
                {"houllebecq", "houellebecq", "Fuzzy author"},
                {"hullebeck", "houellebecq", "Fuzzy author 2"},
                {"harry pot", "harry potter", "Autocomplete"},
                {"krasznahorkai", "krasznahorkai", "Last name"},
                {"laszlo kra", "krasznahorkai", "Prefix match"},
                {"Bronte", "brontë", "Diacritic ë"},
                {"Marcel Moring", "möring", "Diacritic ö"},
                {"sult hamsun", "hamsun", "Author+title"},
                {"9788230014929", "berlinpakten", "EAN exact"},
                {"J.K. Rowling", "rowling", "Punctuation"},
                {"Blå", "blå", "Short title"},
        };

        for (String[] tc : cases) {
            String query = tc[0];
            String expected = tc[1];
            String label = tc[2];
            int topN = tc.length > 3 ? Integer.parseInt(tc[3]) : 3;

            var hits = search(query, topN);
            boolean found = false;
            int pos = 0;

            for (int i = 0; i < hits.size(); i++) {
                String allText = getAllText(hits.get(i)).toLowerCase();
                if (allText.contains(expected.toLowerCase())) {
                    found = true;
                    pos = i + 1;
                    break;
                }
            }

            assertCondition(found,
                    found ? String.format("Found at #%d", pos) : String.format("NOT FOUND in top %d", topN),
                    String.format("[%s] '%s' -> '%s'", label, query, expected));
        }
    }

    // ========== QUERY BUILDER ==========

    /**
     * Builds the EXACT same query as ExperimentalWorkQuery.java.
     * Two-level function_score: inner (text + date decay), outer (status weighting).
     */
    static String buildQuery(String q, int size) {
        // Exact matches: mild status-only tiebreaker (no date decay).
        // ACTIVE=1.5, INACTIVE=0.8 — enough to differentiate but not crush old exact matches.
        // Partial matches: full date decay + status weighting as before.
        String exactStatusFunctions = """
                                        {"filter": {"nested": {"path": "manifestations", "query": {"bool": {"must": [{"term": {"manifestations.status": "COMING"}}, {"range": {"manifestations.coming_date": {"gte": "now", "lte": "now+3M"}}}]}}}}, "weight": 2.5},
                                        {"filter": {"nested": {"path": "manifestations", "query": {"term": {"manifestations.status": "ACTIVE"}}}}, "weight": 1.5},
                                        {"filter": {"nested": {"path": "manifestations", "query": {"term": {"manifestations.status": "ONHOLD"}}}}, "weight": 0.9},
                                        {"filter": {"nested": {"path": "manifestations", "query": {"term": {"manifestations.status": "INACTIVE"}}}}, "weight": 0.8}
                """;

        String partialStatusFunctions = """
                                        {"filter": {"nested": {"path": "manifestations", "query": {"bool": {"must": [{"term": {"manifestations.status": "COMING"}}, {"range": {"manifestations.coming_date": {"gte": "now", "lte": "now+3M"}}}]}}}}, "weight": 2.5},
                                        {"filter": {"nested": {"path": "manifestations", "query": {"term": {"manifestations.status": "ACTIVE"}}}}, "weight": 1.5},
                                        {"filter": {"nested": {"path": "manifestations", "query": {"term": {"manifestations.status": "ONHOLD"}}}}, "weight": 0.7},
                                        {"filter": {"nested": {"path": "manifestations", "query": {"term": {"manifestations.status": "INACTIVE"}}}}, "weight": 0.4}
                """;

        String decayFunction = """
                                            {"linear": {"publishedYear": {"origin": 2026, "scale": 10, "offset": 0, "decay": 0.7}}, "weight": 1.1}
                """;

        return """
            {
                "size": %d,
                "query": {
                    "bool": {
                        "should": [
                            {
                                "function_score": {
                                    "query": {
                                        "constant_score": {
                                            "filter": {
                                                "bool": {
                                                    "should": [
                                                        {"term": {"eans": "%s"}},
                                                        {"term": {"preferred_titles.keyword": "%s"}},
                                                        {"match": {"titles": {"query": "%s", "operator": "and"}}},
                                                        {"match": {"authors": {"query": "%s", "operator": "and"}}},
                                                        {"match": {"preferred_titles": {"query": "%s", "operator": "and"}}}
                                                    ],
                                                    "minimum_should_match": "1"
                                                }
                                            },
                                            "boost": 50000
                                        }
                                    },
                                    "functions": [
                                        %s
                                    ],
                                    "score_mode": "multiply",
                                    "boost_mode": "multiply"
                                }
                            },
                            {
                                "function_score": {
                                    "query": {
                                        "function_score": {
                                            "query": {
                                                "bool": {
                                                    "should": [
                                                        {"match_phrase_prefix": {"authors": {"query": "%s", "boost": 2000}}},
                                                        {"match_phrase_prefix": {"titles": {"query": "%s", "boost": 1500}}},
                                                        {"match": {"combined": {"query": "%s", "operator": "and", "boost": 500}}},
                                                        {"match": {"combined.edge": {"query": "%s", "operator": "and", "boost": 400}}},
                                                        {"match": {"combined": {"query": "%s", "fuzziness": "AUTO", "prefix_length": 1, "operator": "and", "boost": 200}}},
                                                        {"multi_match": {"query": "%s", "fields": ["titles^3", "authors^2", "translators^0.3"], "fuzziness": "AUTO", "prefix_length": 1, "type": "best_fields", "operator": "and", "boost": 200}},
                                                        {"match": {"authors": {"query": "%s", "fuzziness": "AUTO", "prefix_length": 1, "operator": "and", "boost": 2500}}},
                                                        {"match": {"titles.ngram": {"query": "%s", "minimum_should_match": "50%%", "auto_generate_synonyms_phrase_query": false, "boost": 50}}},
                                                        {"match": {"authors.ngram": {"query": "%s", "minimum_should_match": "50%%", "auto_generate_synonyms_phrase_query": false, "boost": 40}}},
                                                        {"match": {"combined.ngram": {"query": "%s", "minimum_should_match": "50%%", "auto_generate_synonyms_phrase_query": false, "boost": 20}}},
                                                        {"match": {"translators": {"query": "%s", "operator": "and", "boost": 30}}}
                                                    ],
                                                    "minimum_should_match": "1"
                                                }
                                            },
                                            "functions": [
                                                %s
                                            ],
                                            "score_mode": "max",
                                            "boost_mode": "multiply"
                                        }
                                    },
                                    "functions": [
                                        %s
                                    ],
                                    "score_mode": "max",
                                    "boost_mode": "multiply"
                                }
                            }
                        ],
                        "minimum_should_match": "1"
                    }
                },
                "_source": ["preferred_titles", "titles", "authors", "publishedYear", "manifestations.status", "manifestations.coming_date"]
            }
            """.formatted(
                size,
                q, q.toLowerCase(), q, q, q,
                exactStatusFunctions,
                q, q, q, q, q, q, q, q, q, q, q,
                decayFunction, partialStatusFunctions
        );
    }

    // ========== ES CLIENT ==========

    private static List<Map<String, Object>> search(String query, int size) throws Exception {
        String jsonBody = buildQuery(query, size);

        HttpClient client = HttpClient.newHttpClient();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(ES_HOST + "/metaq-work-alias/_search"))
                .header("Authorization", "ApiKey " + ES_API_KEY)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
                .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

        if (response.statusCode() != 200) {
            System.err.println("ES error: " + response.statusCode() + " - " + response.body().substring(0, Math.min(200, response.body().length())));
            return List.of();
        }

        return parseHits(response.body());
    }

    // ========== ASSERTION HELPERS ==========

    private static void assertInTopN(String query, String expected, int n, String description) throws Exception {
        var hits = search(query, n);
        boolean found = false;
        int pos = 0;

        for (int i = 0; i < hits.size(); i++) {
            String allText = getAllText(hits.get(i)).toLowerCase();
            if (allText.contains(expected.toLowerCase())) {
                found = true;
                pos = i + 1;
                break;
            }
        }

        assertCondition(found,
                found ? String.format("'%s' found at #%d in top %d", expected, pos, n)
                      : String.format("'%s' NOT FOUND in top %d", expected, n),
                description);
    }

    private static void assertRankedAbove(String query, String higherTitle, String lowerTitle, String description) throws Exception {
        var hits = search(query, 20);
        int higherPos = -1;
        int lowerPos = -1;

        for (int i = 0; i < hits.size(); i++) {
            String title = getTitle(hits.get(i)).toLowerCase();
            if (higherPos < 0 && title.contains(higherTitle.toLowerCase())) higherPos = i + 1;
            if (lowerPos < 0 && title.contains(lowerTitle.toLowerCase())) lowerPos = i + 1;
        }

        boolean ok = higherPos > 0 && lowerPos > 0 && higherPos < lowerPos;
        assertCondition(ok,
                String.format("'%s' at #%d, '%s' at #%d", higherTitle, higherPos, lowerTitle, lowerPos),
                description);
    }

    private static void assertCondition(boolean condition, String detail, String description) {
        if (condition) {
            passed++;
            System.out.printf("  ✓ PASS: %s%n         %s%n", description, detail);
        } else {
            failed++;
            System.out.printf("  ✗ FAIL: %s%n         %s%n", description, detail);
        }
    }

    private static void section(String title) {
        System.out.println();
        System.out.println("-".repeat(90));
        System.out.println(title);
        System.out.println("-".repeat(90));
    }

    // ========== JSON PARSING (minimal, no dependencies) ==========

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> parseHits(String json) {
        List<Map<String, Object>> results = new ArrayList<>();
        // Find hits array
        int hitsIdx = json.indexOf("\"hits\"", json.indexOf("\"hits\"") + 1);
        if (hitsIdx < 0) return results;

        int arrayStart = json.indexOf("[", hitsIdx);
        if (arrayStart < 0) return results;

        // Parse each hit object - depth 0 means top level inside the array
        int depth = 0;
        int objStart = -1;

        for (int i = arrayStart + 1; i < json.length(); i++) {
            char c = json.charAt(i);
            if (c == '{') {
                if (depth == 0) objStart = i;
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0 && objStart >= 0) {
                    String hitJson = json.substring(objStart, i + 1);
                    results.add(parseHit(hitJson));
                    objStart = -1;
                }
            } else if (c == ']' && depth == 0) {
                break;
            }
        }
        return results;
    }

    private static Map<String, Object> parseHit(String json) {
        Map<String, Object> hit = new HashMap<>();
        hit.put("_raw", json);

        // Extract _score
        int scoreIdx = json.indexOf("\"_score\"");
        if (scoreIdx >= 0) {
            int colon = json.indexOf(":", scoreIdx);
            int end = json.indexOf(",", colon);
            if (end < 0) end = json.indexOf("}", colon);
            String scoreStr = json.substring(colon + 1, end).trim();
            try {
                hit.put("_score", Double.parseDouble(scoreStr));
            } catch (NumberFormatException e) {
                hit.put("_score", 0.0);
            }
        }

        // Extract _source fields
        int sourceIdx = json.indexOf("\"_source\"");
        if (sourceIdx >= 0) {
            int braceStart = json.indexOf("{", sourceIdx);
            // Find matching closing brace
            int depth = 0;
            int sourceEnd = braceStart;
            for (int i = braceStart; i < json.length(); i++) {
                if (json.charAt(i) == '{') depth++;
                else if (json.charAt(i) == '}') {
                    depth--;
                    if (depth == 0) { sourceEnd = i; break; }
                }
            }
            String source = json.substring(braceStart, sourceEnd + 1);
            hit.put("_source", source);
        }

        return hit;
    }

    private static String getTitle(Map<String, Object> hit) {
        String source = (String) hit.getOrDefault("_source", "");
        String title = extractFirstArrayValue(source, "preferred_titles");
        if (title.isEmpty()) title = extractFirstArrayValue(source, "\"titles\"");
        return title;
    }

    private static List<String> getAuthors(Map<String, Object> hit) {
        String source = (String) hit.getOrDefault("_source", "");
        return extractArrayValues(source, "authors");
    }

    private static int getYear(Map<String, Object> hit) {
        String source = (String) hit.getOrDefault("_source", "");
        int idx = source.indexOf("\"publishedYear\"");
        if (idx < 0) return 0;
        int colon = source.indexOf(":", idx);
        int end = source.indexOf(",", colon);
        if (end < 0) end = source.indexOf("}", colon);
        try {
            return Integer.parseInt(source.substring(colon + 1, end).trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static double getScore(Map<String, Object> hit) {
        return (double) hit.getOrDefault("_score", 0.0);
    }

    private static Set<String> getStatuses(Map<String, Object> hit) {
        String source = (String) hit.getOrDefault("_source", "");
        Set<String> statuses = new HashSet<>();
        int idx = 0;
        while ((idx = source.indexOf("\"status\"", idx)) >= 0) {
            int colon = source.indexOf(":", idx);
            int quote1 = source.indexOf("\"", colon + 1);
            int quote2 = source.indexOf("\"", quote1 + 1);
            if (quote1 >= 0 && quote2 > quote1) {
                statuses.add(source.substring(quote1 + 1, quote2));
            }
            idx = quote2 + 1;
        }
        return statuses;
    }

    private static String getAllText(Map<String, Object> hit) {
        String source = (String) hit.getOrDefault("_source", "");
        StringBuilder sb = new StringBuilder();
        for (String field : List.of("preferred_titles", "\"titles\"", "authors")) {
            for (String val : extractArrayValues(source, field)) {
                sb.append(val).append(" ");
            }
        }
        return sb.toString();
    }

    private static String extractFirstArrayValue(String json, String field) {
        var values = extractArrayValues(json, field);
        return values.isEmpty() ? "" : values.get(0);
    }

    private static List<String> extractArrayValues(String json, String field) {
        List<String> values = new ArrayList<>();
        int idx = json.indexOf(field);
        if (idx < 0) return values;
        int arrStart = json.indexOf("[", idx);
        if (arrStart < 0 || arrStart > idx + field.length() + 5) return values;
        int arrEnd = json.indexOf("]", arrStart);
        if (arrEnd < 0) return values;
        String arr = json.substring(arrStart + 1, arrEnd);
        for (String part : arr.split(",")) {
            String trimmed = part.trim();
            if (trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
                values.add(trimmed.substring(1, trimmed.length() - 1));
            }
        }
        return values;
    }

    // ========== CONFIG ==========

    private static void loadConfig() throws Exception {
        // Load from .env file in parent directory
        File envFile = new File("../.env");
        if (!envFile.exists()) envFile = new File(".env");

        Properties props = new Properties();
        if (envFile.exists()) {
            try (BufferedReader reader = new BufferedReader(new FileReader(envFile))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    line = line.trim();
                    if (line.isEmpty() || line.startsWith("#")) continue;
                    int eq = line.indexOf('=');
                    if (eq > 0) {
                        String key = line.substring(0, eq).trim();
                        String value = line.substring(eq + 1).trim().replace("\"", "");
                        props.setProperty(key, value);
                    }
                }
            }
        }

        ES_HOST = props.getProperty("ES_HOST_PROD",
                System.getenv("ES_HOST_PROD") != null ? System.getenv("ES_HOST_PROD") : "");
        ES_API_KEY = props.getProperty("ES_API_PROD",
                System.getenv("ES_API_PROD") != null ? System.getenv("ES_API_PROD") : "");

        if (ES_HOST.isEmpty() || ES_API_KEY.isEmpty()) {
            System.err.println("ERROR: ES_HOST_PROD and ES_API_PROD must be set in .env or environment");
            System.exit(1);
        }

        System.out.println("ES Host: " + ES_HOST.substring(0, Math.min(50, ES_HOST.length())) + "...");
        System.out.println();
    }
}
