#!/usr/bin/env python3
"""
Test script that mimics the exact query the Java ExperimentalAgentQuery generates.
This helps debug why the script might be failing in the Java code.
"""

import requests
import sys
sys.path.insert(0, '..')
from config import ES_HOST_DEV, get_es_headers

query = "hullebekk"
first_letter = query[0].lower()
query_ngrams = [query[i:i+3].lower() for i in range(len(query)-2)]

# This is the exact script source from the Java code (string concatenation version)
script_source = (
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
    "return 1;"
)

print("Script source (Java concatenated):")
print(script_source[:200] + "...")
print()

# Build the exact query structure Java would create
body = {
    "query": {
        "bool": {
            "must": [
                {
                    "function_score": {
                        "query": {
                            "bool": {
                                "should": [
                                    {"match": {"names.keyword": {"query": query, "operator": "and", "boost": 1000}}},
                                    {"prefix": {"names.keyword": {"value": query, "boost": 300}}},
                                    {"match_phrase_prefix": {"names": {"query": query, "boost": 400}}},
                                    {"match": {"names": {"query": query, "operator": "and", "boost": 500}}},
                                    {"match": {"names.edge": {"query": query, "operator": "and", "boost": 200}}},
                                    {"match": {"names": {"query": query, "fuzziness": "AUTO", "operator": "and", "boost": 100}}},
                                    {"match": {"names.ngram": {"query": query, "minimum_should_match": "20%", "boost": 10}}}
                                ],
                                "minimum_should_match": "1"
                            }
                        },
                        "functions": [
                            {
                                "script_score": {
                                    "script": {
                                        "source": script_source,
                                        "lang": "painless",
                                        "params": {
                                            "firstLetter": first_letter,
                                            "ngrams": query_ngrams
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

print(f"Query: {query}")
print(f"First letter: {first_letter}")
print(f"Ngrams: {query_ngrams}")
print()

r = requests.post(
    f"{ES_HOST_DEV}/metaq-agent-alias/_search",
    headers=get_es_headers(),
    json=body
)

data = r.json()

if "error" in data:
    print("ERROR!")
    print(f"Type: {data['error'].get('type', 'unknown')}")
    print(f"Reason: {data['error'].get('reason', 'unknown')}")
    if 'root_cause' in data['error']:
        print(f"Root cause: {data['error']['root_cause'][0].get('reason', '')[:500]}")
else:
    hits = data.get("hits", {}).get("hits", [])
    print(f"Total hits: {data.get('hits', {}).get('total', {}).get('value', 0)}")
    print()
    print("Top 10 results:")
    for i, hit in enumerate(hits[:10]):
        name = hit["_source"].get("names", ["?"])[0]
        score = hit["_score"]
        print(f"  {i+1:2}. {name:40} score={score:.1f}")
