import java.io.*;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.*;

/**
 * Quick debug tool - run a single query and show top N results with scores.
 * Usage: java DebugSearch "query" [size]
 */
public class DebugSearch {

    private static String ES_HOST;
    private static String ES_API_KEY;

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.out.println("Usage: java DebugSearch \"query\" [size]");
            return;
        }
        String query = args[0];
        int size = args.length > 1 ? Integer.parseInt(args[1]) : 15;

        loadConfig();

        System.out.printf("Query: \"%s\" (top %d)%n", query, size);
        System.out.println("=".repeat(90));

        String jsonBody = TestExperimentalWorkQuery.buildQuery(query, size);
        HttpClient client = HttpClient.newHttpClient();
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(ES_HOST + "/metaq-work-alias/_search"))
                .header("Authorization", "ApiKey " + ES_API_KEY)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
                .build();

        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) {
            System.err.println("ES error: " + response.statusCode());
            return;
        }

        // Parse and display
        String json = response.body();
        // Quick parse: find each hit's _score, titles, authors
        int pos = 0;
        int rank = 0;
        while (true) {
            int scoreIdx = json.indexOf("\"_score\"", pos);
            if (scoreIdx < 0) break;

            // Check we're inside a hit (after "_source")
            int colon = json.indexOf(":", scoreIdx);
            int end = json.indexOf(",", colon);
            if (end < 0) end = json.indexOf("}", colon);
            String scoreStr = json.substring(colon + 1, end).trim();

            // Find titles
            int sourceIdx = json.indexOf("\"_source\"", scoreIdx);
            if (sourceIdx < 0) break;

            int titlesIdx = json.indexOf("\"titles\"", sourceIdx);
            int authorsIdx = json.indexOf("\"authors\"", sourceIdx);
            int yearIdx = json.indexOf("\"published_year\"", sourceIdx);

            String titles = "?", authors = "?", year = "?";

            if (titlesIdx > 0 && titlesIdx < sourceIdx + 2000) {
                int arrStart = json.indexOf("[", titlesIdx);
                int arrEnd = json.indexOf("]", arrStart);
                if (arrStart > 0 && arrEnd > 0) {
                    titles = json.substring(arrStart, arrEnd + 1);
                    // Get first title
                    int q1 = titles.indexOf("\"");
                    int q2 = titles.indexOf("\"", q1 + 1);
                    if (q1 >= 0 && q2 > q1) titles = titles.substring(q1 + 1, q2);
                    if (titles.length() > 60) titles = titles.substring(0, 57) + "...";
                }
            }

            if (authorsIdx > 0 && authorsIdx < sourceIdx + 3000) {
                int arrStart = json.indexOf("[", authorsIdx);
                int arrEnd = json.indexOf("]", arrStart);
                if (arrStart > 0 && arrEnd > 0) {
                    authors = json.substring(arrStart, arrEnd + 1);
                    int q1 = authors.indexOf("\"");
                    int q2 = authors.indexOf("\"", q1 + 1);
                    if (q1 >= 0 && q2 > q1) authors = authors.substring(q1 + 1, q2);
                    if (authors.length() > 40) authors = authors.substring(0, 37) + "...";
                }
            }

            if (yearIdx > 0 && yearIdx < sourceIdx + 3000) {
                int yColon = json.indexOf(":", yearIdx);
                int yEnd = json.indexOf(",", yColon);
                if (yEnd < 0) yEnd = json.indexOf("}", yColon);
                if (yColon > 0 && yEnd > 0) year = json.substring(yColon + 1, yEnd).trim();
            }

            rank++;
            System.out.printf("%2d. [%10s] %-60s - %-40s (%s)%n", rank, scoreStr, titles, authors, year);

            pos = sourceIdx + 100;
            if (rank >= size) break;
        }
    }

    private static void loadConfig() throws Exception {
        Properties props = new Properties();
        props.load(new FileInputStream("../.env"));
        ES_HOST = props.getProperty("ES_HOST_PROD", "").replace("\"", "");
        ES_API_KEY = props.getProperty("ES_API_PROD", "").replace("\"", "");
        System.out.println("ES Host: " + ES_HOST.substring(0, Math.min(50, ES_HOST.length())) + "...");
    }
}
