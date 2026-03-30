# Eksperimentelt søk - Dokumentasjon

Denne dokumentasjonen beskriver den eksperimentelle søkeimplementasjonen i metaq-backend, inkludert vektingsstrategier og kodelokalisering.

## Oversikt

De eksperimentelle søke-endepunktene (`/search/springboard_v2` og `/search/work_v2`) bruker egendefinerte query-byggere i stedet for Elasticsearch-maler. Dette muliggjør mer sofistikert scoringslogikk som script-baserte boosts.

---

## Endepunkter

| Endepunkt | Beskrivelse |
|-----------|-------------|
| `/search/springboard_v2` | Kombinert søk som returnerer verk, agenter og serier |
| `/search/work_v2` | Kun verksøk med filtre og fasetter |

---

## Vektingsstrategi

### Verksøk (`ExperimentalWorkQuery`)

Bruker en `bool/should`-query med flere matchingsstrategier, pakket inn i `function_score` for datofall:

| # | Strategi | Felt | Boost | Formål |
|---|----------|------|-------|--------|
| 1 | EAN eksakt | `eans` | 5000 | ISBN/strekkode-oppslag (constant_score) |
| 2 | Tittel keyword eksakt | `preferred_titles.keyword` | 5000 | Eksakt tittelmatch (constant_score) |
| 3 | Tittelmatch | `titles` | 3000 | Alle ord matcher (operator=AND) |
| 4 | Forfattermatch | `authors` | 3000 | Alle ord matcher (operator=AND) |
| 5 | Foretrukket tittelmatch | `preferred_titles` | 3000 | Alle ord matcher (operator=AND) |
| 6 | Forfatter phrase prefix | `authors` | 2000 | Autofullfør på forfatter |
| 7 | Tittel phrase prefix | `titles` | 1500 | Autofullfør på tittel |
| 8 | Kombinert match | `combined` | 500 | Alle ord matcher |
| 9 | Kombinert edge | `combined.edge` | 400 | Prefiks/autofullfør |
| 10 | Kombinert fuzzy | `combined` | 200 | Skrivefeiltoleranse (fuzziness=AUTO) |
| 11 | Multi-felt fuzzy | `titles^3, authors^2` | 200 | Skrivefeiltoleranse på tvers av felt |
| 12 | Tittel ngram | `titles.ngram` | 50 | Fuzzy matching (50% terskel) |
| 13 | Forfatter ngram | `authors.ngram` | 40 | Fuzzy matching (50% terskel) |
| 14 | Kombinert ngram | `combined.ngram` | 20 | Bred fuzzy matching (50% terskel) |
| 15 | Oversettere | `translators` | 30 | Oversetternavn-match |
| 16 | Førstebokstav-boost | `authors` prefix | 500 | Booster forfattere som starter med søkets første bokstav |

#### To-nivå function_score

Scoring bruker to nestede `function_score`-nivåer for å sikre at status-vekting alltid påvirker resultatet:

```
Ytre function_score (status-vekting, scoreMode=Max, boostMode=Multiply)
  └─ Indre function_score (datofall, scoreMode=Max, boostMode=Multiply)
       └─ bool query
            ├─ should/must: tekstmatching (constant_score, ngram, fuzzy etc.)
            └─ filter: [brukerfiltre]
```

**Viktig**: Status og datofall MÅ være i separate function_score-nivåer. Hvis de er i samme nivå med `scoreMode=Max`, vil datofall (~1.0) alltid slå INACTIVE (0.4), og status-vektingen blir ignorert.

#### Datofall-funksjon (indre nivå)

Resultater boostes basert på nyhet ved bruk av en lineær decay-funksjon:
- **Origin**: 2026 (inneværende år)
- **Scale**: 20 år
- **Decay**: 0.7
- **Weight**: 1.1x multiplikator

#### Statusbasert vekting (ytre nivå)

Resultater vektes etter produkttilgjengelighet ved bruk av `function_score` med `scoreMode=Max`:

| Status | Vekt | Beskrivelse |
|--------|------|-------------|
| ACTIVE | 1.5x | Tilgjengelig for salg |
| COMING (innen 3 måneder) | 1.3x | Kommende utgivelse innen 3 måneder |
| ONHOLD | 0.7x | Midlertidig utilgjengelig |
| INACTIVE | 0.4x | Ikke lenger tilgjengelig |

Vektene anvendes via nested queries på `manifestations`-feltet, som lar status på produktnivå påvirke rangeringen på verksnivå.

#### Min Score-terskel

- Standard `min_score`: 1500
- Filtrerer ut lavrelevans fuzzy-matcher
- Eksakte matcher bruker `constant_score` med boost 5000 for å garantere inkludering
- Fallback: Hvis < 10 resultater, prøver på nytt uten min_score

#### Facet-telling og manglende felt

Facet-tellinger kan avvike fra totalt antall treff av to grunner:
1. **Multi-value felt**: Noen bøker har flere verdier (f.eks. flere intellectual levels) → telles flere ganger
2. **Manglende verdier**: Noen produkter (kalendere, lys, kort) mangler feltet → telles ikke i facet

Dette er forventet oppførsel og ikke en feil.

---

### Agentsøk (`ExperimentalAgentQuery`)

Bruker en `bool/should`-query pakket inn i `function_score` med en **script-basert førstebokstav-boost**:

| # | Strategi | Felt | Boost | Formål |
|---|----------|------|-------|--------|
| 1 | Keyword match | `names.keyword` | 1000 | Eksakt navnematch |
| 2 | Keyword prefix | `names.keyword` | 300 | Navn starter med søket |
| 3 | Phrase prefix | `names` | 400 | Autofullfør |
| 4 | Navnematch | `names` | 500 | Alle ord matcher |
| 5 | Edge match | `names.edge` | 200 | Prefiks-matching |
| 6 | Fuzzy match | `names` | 100 | Skrivefeiltoleranse (fuzziness=AUTO) |
| 7 | Ngram match | `names.ngram` | 10 | Fuzzy matching (20% terskel) |

#### Script-basert førstebokstav-boost

Et Painless-script gir intelligent førstebokstav-boosting:

1. Genererer trigrammer fra søket (f.eks. "hullebekk" → ["hul", "ull", "lle", "leb", "ebe", "bek", "ekk"])
2. For hvert ord i agentens navn, teller matchende trigrammer
3. Finner ordet med **flest** trigram-matcher
4. Hvis det ordet starter med søkets første bokstav → **50x boost**

**Eksempel**: Søk "hullebekk"
- "Michel Houellebecq": "Houellebecq" har 3 matchende trigrammer og starter med "H" → får boost
- "Rebekka Bakke Hinna": "Rebekka" har 3 matchende trigrammer men starter med "R" → ingen boost (selv om "Hinna" starter med H)

Dette håndterer korrekt fonetisk-lignende skrivefeil der brukeren vet første bokstav men staver resten feil.

---

## Java-kodelokalisering

### Hovedrepo
`metaq-backend/src/main/java/no/bokbasen/metaq/`

### Query-byggere

| Klasse | Sti | Formål |
|--------|-----|--------|
| `ExperimentalWorkQuery` | `elasticsearch/query/work/ExperimentalWorkQuery.java` | Query-bygger for verksøk |
| `ExperimentalAgentQuery` | `elasticsearch/query/agent/ExperimentalAgentQuery.java` | Query-bygger for agentsøk med script-boost |
| `AgentQuery` | `elasticsearch/query/agent/AgentQuery.java` | Original agent-query (ikke-eksperimentell) |
| `WorkQuery` | `elasticsearch/query/work/WorkQuery.java` | Original verk-query (ikke-eksperimentell) |

### Tjenester

| Klasse | Sti | Formål |
|--------|-----|--------|
| `SearchService` | `search/service/SearchService.java` | Hovedsøketjeneste, inneholder `retrieveSpringBoardWithIndexExperimental()` |
| `AgentSearchService` | `search/service/AgentSearchService.java` | Agent-spesifikke søkeoperasjoner |

### Viktige metoder i SearchService

- `retrieveSpringBoardWithIndexExperimental()` - Eksperimentelt springboard-endepunkt
- `retrieveSearchWorkWithIndexExperimental()` - Eksperimentelt verksøk-endepunkt

### Filter- og aggregeringsklasser

| Klasse | Sti |
|--------|-----|
| `FiltersQuery` | `elasticsearch/query/work/filter/FiltersQuery.java` |
| `AgentFilterQuery` | `elasticsearch/query/agent/AgentFilterQuery.java` |
| `ManifestationAggregation` | `elasticsearch/query/work/aggregations/ManifestationAggregation.java` |

---

## Elasticsearch-indekser

| Indeksalias | Formål |
|-------------|--------|
| `metaq-work-alias` | Verk/bok-dokumenter |
| `metaq-agent-alias` | Agent/forfatter-dokumenter |
| `metaq-series-alias` | Serie-dokumenter |

---

## Testing

### Python-testskript (denne mappen)

| Skript | Formål |
|--------|--------|
| `test_search_min_score.py` | 84 testtilfeller for verksøk |
| `test_experimental_filters.py` | Tester for filterfunksjonalitet |
| `test_min_score_filters.py` | Min score med filtre |

### Kjøre tester

```bash
python3 test_search_min_score.py
```

---

## Ytelse

- Script-basert førstebokstav-boost legger til ~10-15ms overhead (5%)
- Min score-terskel reduserer resultatsett betydelig for fuzzy-søk
- Fallback-mekanisme sikrer at resultater returneres selv for uvanlige søk

---

## Konfigurasjon

Miljøvariabler (i `.env`):
- `ES_HOST_DEV` - Elasticsearch dev-kluster URL
- `ES_API_KEY` - API-nøkkel for autentisering

## Forbedringer

- Semantisk/agentisk søk!!

## Forbedringer i arkitektur
- Skille ut indeksering fra hovedprogram
- Skille ut søk i egen service?
- Minimum gjøre det mulig å teste søk uten login på hemmelig path?
