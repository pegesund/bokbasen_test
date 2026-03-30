import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

public class TestAgentQuery {

    // Load from environment or hardcode for testing
    private static final String ES_HOST = System.getenv("ES_HOST_DEV");
    private static final String ES_API_KEY = System.getenv("ES_API_KEY");

    public static void main(String[] args) throws Exception {
        String query = "hullebekk";
        String firstLetter = query.substring(0, 1).toLowerCase();

        List<String> queryNgrams = IntStream.range(0, query.length() - 2)
                .mapToObj(i -> query.substring(i, i + 3).toLowerCase())
                .collect(Collectors.toList());

        // The exact script from Java code
        String scriptSource =
            "String queryFirst = params.firstLetter;" +
            "def ngrams = params.ngrams;" +
            "int bestCount = 0;" +
            "String bestWordFirst = '';" +
            "for (def name : doc['names.keyword']) {" +
            "  def words = name.toLowerCase().splitOnToken(' ');" +
            "  for (def word : words) {" +
            "    if (word.length() < 3) continue;" +
            "    int count = 0;" +
            "    for (int i = 0; i <= word.length() - 3; i++) {" +
            "      String wordNgram = word.substring(i, i + 3);" +
            "      for (def ng : ngrams) {" +
            "        if (wordNgram.equals(ng)) { count++; break; }" +
            "      }" +
            "    }" +
            "    if (count > bestCount) { bestCount = count; bestWordFirst = word.substring(0, 1); }" +
            "  }" +
            "}" +
            "if (bestWordFirst.equals(queryFirst)) { return 50; }" +
            "return 1;";

        // Build ngrams JSON array
        String ngramsJson = queryNgrams.stream()
                .map(s -> "\"" + s + "\"")
                .collect(Collectors.joining(",", "[", "]"));

        String jsonBody = """
            {
                "query": {
                    "bool": {
                        "must": [
                            {
                                "function_score": {
                                    "query": {
                                        "bool": {
                                            "should": [
                                                {"match": {"names.ngram": {"query": "%s", "minimum_should_match": "20%%", "boost": 10}}}
                                            ],
                                            "minimum_should_match": "1"
                                        }
                                    },
                                    "functions": [
                                        {
                                            "script_score": {
                                                "script": {
                                                    "source": "%s",
                                                    "lang": "painless",
                                                    "params": {
                                                        "firstLetter": "%s",
                                                        "ngrams": %s
                                                    }
                                                }
                                            }
                                        }
                                    ],
                                    "boost_mode": "multiply"
                                }
                            }
                        ]
                    }
                },
                "size": 10
            }
            """.formatted(query, scriptSource.replace("\"", "\\\""), firstLetter, ngramsJson);

        System.out.println("Query: " + query);
        System.out.println("First letter: " + firstLetter);
        System.out.println("Ngrams: " + queryNgrams);
        System.out.println();

        HttpClient client = HttpClient.newHttpClient();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(ES_HOST + "/metaq-agent-alias/_search"))
                .header("Authorization", "ApiKey " + ES_API_KEY)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
                .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

        System.out.println("Response status: " + response.statusCode());
        System.out.println();

        String body = response.body();
        if (body.contains("\"error\"")) {
            System.out.println("ERROR in response:");
            // Find error message
            int errorIdx = body.indexOf("\"reason\"");
            if (errorIdx > 0) {
                System.out.println(body.substring(errorIdx, Math.min(errorIdx + 500, body.length())));
            } else {
                System.out.println(body.substring(0, Math.min(1000, body.length())));
            }
        } else {
            System.out.println("Success! First part of response:");
            System.out.println(body.substring(0, Math.min(500, body.length())));
        }
    }
}
