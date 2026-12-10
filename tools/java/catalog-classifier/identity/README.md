> Módulo histórico retirado del flujo activo. Rechaza `Club-HD 2026.sqlite`
> para no restaurar tablas de auditoría. Use el actualizador de la raíz.

# Identity resolution for the local catalog

Java 21 command-line feeder for the existing SQLite catalog. It reads the first
Club-HD post, preserves the published inventory values, validates external IDs,
and retains evidence for every proposed association. It does not provide a web
server or change the catalog UI.

## Build and analyze

Run from `catalog-classifier/`. The operational catalog is always
`../data/catalog.sqlite`. This independent Java process is never invoked by V1/V2.

```powershell
mvn -f identity/pom.xml package
java -jar identity/target/catalog-identity-1.0.0.jar manifest --db ../data/catalog.sqlite --out ../data/identity-run/inventory
java -jar identity/target/catalog-identity-1.0.0.jar analyze --db ../data/catalog.sqlite --scope ../data/identity-run/scope.json --ids <exact-scope-IDs> --out ../data/identity-run/analysis --cache ../data/identity-run/cache --token-file ../private/TMDB-token.txt --imdb-index ../data/identity-run/imdb-index.db
```

Take a consistent SQLite backup before the run. `analyze` opens its input
database read-only. `--ids 677,1227` selects a pilot; `--offline` replays retained
HTTP inputs without network access. Runtime JARs used for real loads are copied
to a run folder and identified by SHA-256.

The optional IMDb SQLite index is a derived lookup artifact, not another
operational catalog. Keep it and experimental copies outside V1/V2; backups
and mutation pilots belong outside the project. Only the canonical catalog
is selected by the browser. After writes, close the writer, prepare/checkpoint
the canonical database if needed, and reopen it in each interface.

`index --basics <title.basics.tsv.gz> --akas <title.akas.tsv.gz> --seeds
<manifest.json> --observations <decisions.jsonl> --index <new-index.db>` streams
the official IMDb datasets into a selective SQLite index. Rebuild at a new path
when new observed aliases are outside its coverage; a missing indexed alias is
an incomplete lookup, never evidence that a movie does not exist. The original
matched rows, line numbers and dataset hashes are retained. An optional
`--supplements <reviewed-post-facts.json>` adds verified poster-title seeds.

IMDb datasets are offered for personal and non-commercial use under their
terms: <https://data.imdb.com/non-commercial-datasets/>. The local source files
and their download manifests are retained; this tool does not publish or
redistribute them. TMDB is queried through its authenticated API, including
`/find` by IMDb ID: <https://developer.themoviedb.org/docs/finding-data>.
Wikidata identifiers and permitted web searches may support a separately
documented review; this executable does not silently scrape search engines.

## Decision policy

- An explicit post ID requires a compatible type, an exact documented alias,
  an agreed release year and no unresolved identity contradictions. Every
  successfully read post is checked individually.
- Without an explicit ID, metadata acceptance requires a complete documented
  title/alias, compatible year/type, a unique supported bibliographic identity
  and complete planned queries. Missing source cast is not automatically a
  rejection; observed contradictions still block. Corroborated spelling has
  additional raw character-performer evidence requirements (v4 policy below).
- Provider person aliases are retrieved from TMDB and retained as evidence.
  They are not guessed from spelling. Unicode is preserved.
- Header year, body year, documented release dates and forum publication date
  remain separate. Multiple agreeing release years do not authorize choosing
  an arbitrary one. The verified year is stored in `identity_decision`, not
  written over `movie.release_year` or the inventory key.
- The original title, sequel numbers and parentheses are retained. Generated
  title segments are search hypotheses. A compound title passes only when all
  components are documented for the same work; a prefix alone cannot pass.
  Labelled Part/Parte ordinals I–X and 1–10 compare on the complete title,
  preserving every other term; this is normalization, not a published alias.
- Search pages/candidates and logical fetches are bounded. Each movie has 24
  alias-query slots and 160 source-fetch slots, with at most three transport
  attempts per fetch. Truncation, HTTP errors, cooldown, empty API results,
  rejected candidates and missing coverage are distinguishable.

The report and JSONL contain the observations, candidates, requests, retained
snapshots, decision rule and rejection reasons. `IDENTIFIED_IMDB_ONLY` is
separate from a verified TMDB association. Neither a local rejection nor an
empty `/find` response proves that a work does not exist.

`--supplements` also accepts independently reviewed visual transcriptions of
source-post images. It checks the image/post link, PNG/JPEG/GIF and HTML hashes, approval
status and exact supplied fields. These are explicitly labeled agent visual
transcriptions, not automatic OCR. Unprinted years and identities inferred
from faces are not accepted. Analysis and application verify their immutable
source-image metadata and the transcription hash.

## Apply and rollback

After independent pilot review, verify an exact offline replay, integrity,
idempotence, source evidence and the original-table audit on a restored copy.
Only then apply the same pipeline to the remaining pending inventory.

```powershell
java -jar <audited-runtime.jar> verify --db <copy-or-live.db> --decisions <decisions.jsonl> --dataset-dir <official-datasets-directory> --out <audit-directory>
java -jar <audited-runtime.jar> apply --db <approved-copy.db> --scope <scope.json> --decisions <decisions.jsonl> --approval <independent-approval.json> --dataset-dir <official-datasets-directory> --run-id <unique-run-id> --out <audit-directory>
java -jar <audited-runtime.jar> rollback --db <approved-copy.db> --scope <scope.json> --run-id <unique-run-id> --out <audit-directory>
```

`apply` requires independent approval pinned to the exact decision-file hash,
rule version and runtime JAR hash. It verifies the evidence bundle and decision
rules before opening the target database. It uses immediate
transactions and fingerprints the complete previous external-match row plus
inventory fields and source links. Changed or no-longer-pending rows are
skipped. Allowed writes are `external_match` and additive `identity_*` tables.
The legacy `confidence=1.0` is a compatibility projection of a verified rule,
not a probability or a score supplied by TMDB. Existing verified associations,
inventory titles/years/keys, categories, formats and audio are not rewritten.

Rollback compares the current mapping with the archived exact post-apply row
before restoring it. It refuses to remove an identity while derived metadata,
credits, awards or successful enrichment states remain active; those require
an explicit reconciliation rather than leaving data under a retired mapping.

## Checked identity verification

On the consolidated schema, `movie.checked` becomes true only after a complete
source/provider replay and an atomic `movie_identity_check` PASS for the exact
current `movie_identity_input.identity_json`. The audit records the run, rule,
date, proved IDs and complete decision evidence. It does not certify the
linguistic role of every stored title. Stored English/international names and
existing IDs are hypotheses for lookup, never published source proof.

`pending(ids)` includes unchecked rows, incomplete status and missing/invalid
IDs. `validationCandidates(ids)` selects complete existing ID pairs for
verification; `missingIdentityCandidates(ids)` selects missing-ID work.
`sourceSeed(id)` can read an already checked row. Modern seeds fingerprint the
checked bit and the 12-field SQLite identity JSON; optional null tail fields
preserve the original v4 legacy seed serialization and hashes.

Modern analysis visits existing IDs directly before missing-ID searches, without
copying them into post IDs or changing the copy-only scope and request budgets.
Application rejects an incompatible occupied ID without replacing the mapping
or derived data. A supported IMDb-only identity can be checked without inventing
a TMDB ID; it remains eligible for missing-TMDB work. A timeout or empty lookup
does not revoke an existing PASS for the unchanged identity. A real source/ID
contradiction records REJECT and unchecks it. Errors never create a first PASS.

The last PASS/REJECT for the exact current identity controls proof validity;
ERROR attempts do not supersede it. Rollback restores compatible fields, leaves
checked false and appends a rollback rejection instead of restoring an old true
flag. Legacy databases retain their table/view mapping behavior. A partial
checked schema fails closed; this module does not create or migrate that schema.

The official CLI runs `verifyBundle` with `--dataset-dir` before application.
It verifies each compressed dataset hash once and binds every claimed raw TSV
row to the exact referenced GZIP line. Internal callers of
`IdentityRepository.apply` must run the same bundle preflight: that repository
API has no dataset-directory parameter and is not an untrusted-JSON boundary.
TMDB/source snapshot replay and current-state checks also run inside the writer.
Never replace a live database with an old pilot copy: use a fresh backup and
row guards so concurrent work is preserved.

Once mappings are verified, the existing `enrichment` module can load credits
and awards for only the newly linked inventory IDs. Its own snapshot/evidence
and integrity checks remain required.


## v4 copy-only correction pilot

The v4 CLI requires `--scope <scope.json>` for analyze/apply/rollback. The scope
pins the copy database, the protected live database, the exact selected movie
IDs and the run ID. Application approval additionally pins the scope hash,
rule version, runtime JAR and decision file. This pilot does not authorize a
live load. Use the exact copy named in the scope, including for `manifest`.

Published post IDs and discovery nominations remain separate. `--hints
<sample-20.json> --discovery <retained-web-report.json> --hint-evidence <dir>`
imports only pinned, still-current nominations for lookup; it never changes
source-post IDs or turns a nominated title into an observed title. Rebuild a
new selective IMDb index with the same arguments and the new observations so
primary/original query names and their homonyms are covered.

The new policy preserves literal titles and source years. It can compare
bounded spelling variations with a published ID, or accept a complete and
unique documented bibliographic identity without source cast. Every accepted
mapping needs a retained successful `/find` proving the same unique TMDB movie
and IMDb ID. IMDb and raw TMDB year/title fields remain separate from the
explicitly attributed merged view. Header/body discrepancies are recorded;
provider consensus can supply a resolved year without editing the inventory.

A terminal-e spelling correction without a published ID additionally requires
an explicit character(performer) pair in the main source narrative and the
same pair/person/credit in the raw TMDB cast. Quotes, comparisons, comments,
recommendations and technical blocks cannot supply that corroboration. This
remains narrative evidence, never fabricated structured cast. All matching
IMDb homonyms are considered even when another ID has no TMDB correspondence.

Approved image transcriptions can retain PNG, JPEG or GIF originals. The
legacy picasion HTTP GIF exception imports already captured local bytes only;
the Java importer makes no HTTP request. Printed edition labels remain facts.
An image placeholder contributes no facts. IMDb-only results are recorded
separately and cannot be applied as a TMDB match.
