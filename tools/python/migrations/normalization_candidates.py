"""Select bounded movie replays from captured source facts; never writes the database."""
import argparse
import collections
import gzip
import json
import re
import sqlite3
from pathlib import Path
import sys
from tools.python.common import evidence_storage


def values(qualifiers, property_id, key=None):
    found = set()
    for snak in qualifiers.get(property_id, []):
        value = snak.get("datavalue", {}).get("value")
        if key and isinstance(value, dict):
            value = value.get(key)
        if isinstance(value, str):
            found.add(value)
    return found


def candidates(database):
    connection = sqlite3.connect(f"file:{database.resolve()}?mode=ro", uri=True)
    evidence_storage.register(connection)
    try:
        evidence_storage.require_source_audit(connection)
    except evidence_storage.SourceAuditUnavailable:
        connection.close()
        raise
    reasons = collections.defaultdict(set)
    for movie in connection.execute("""SELECT s.movie_id FROM enrichment_state s WHERE s.provider='WIKIDATA'
            AND s.last_success IS NOT NULL AND s.imported_awards<>(SELECT COUNT(*) FROM enrichment_award a
                WHERE a.movie_id=s.movie_id AND a.provider=s.provider AND a.active=1)"""):
        reasons[movie[0]].add("SOURCE_GUID_ROUTES")
    for movie, character, ordinal, literal in connection.execute("""
        SELECT c.movie_id,c.character_name,c.billing_order,COALESCE(e.literal_json,evidence_source_json(e.snapshot_id,e.source_path))
        FROM enrichment_credit c JOIN enrichment_evidence e ON e.fact_kind='CREDIT' AND e.fact_id=c.id
        WHERE c.provider='WIKIDATA' AND c.active=1 AND e.source_path LIKE '/claims/%'
    """):
        qualifiers = json.loads(literal).get("qualifiers", {})
        if any(not re.search(r"(?:^| / )" + re.escape(name) + r"(?: / |$)", character or "")
               for name in values(qualifiers, "P4633")):
            reasons[movie].add("ROLE_NAMES")
        if len(values(qualifiers, "P1545")) > 1 and ordinal is not None:
            reasons[movie].add("BILLING_ORDINALS")
    categories = collections.defaultdict(set)
    ceremonies = collections.defaultdict(set)
    for movie, date, ceremony, category, literal in connection.execute("""
        SELECT a.movie_id,a.award_date,a.ceremony,a.category_id,COALESCE(e.literal_json,evidence_source_json(e.snapshot_id,e.source_path))
        FROM enrichment_award a JOIN enrichment_evidence e ON e.fact_kind='AWARD' AND e.fact_id=a.id
        WHERE a.provider='WIKIDATA' AND a.active=1 AND e.source_path LIKE '/claims/%'
    """):
        qualifiers = json.loads(literal).get("qualifiers", {})
        if len(values(qualifiers, "P585", "time")) > 1 and date is not None:
            reasons[movie].add("AWARD_DATES")
        if len(values(qualifiers, "P805", "id")) > 1 and (date is not None or ceremony is not None):
            reasons[movie].add("AWARD_CEREMONIES")
        if category:
            categories[category].add(movie)
        if ceremony:
            ceremonies[ceremony].add(movie)
    # Metadata variants are conservative candidates: replaying them preserves all
    # current bodies and ignores deprecated dates/bodies, even if a prior value happened to agree.
    identifiers = sorted(set(categories) | set(ceremonies))
    for start in range(0, len(identifiers), 400):
        group = identifiers[start:start + 400]
        placeholders = ",".join("?" for _ in group)
        for entity, compressed in connection.execute(
                f"SELECT entity_id,payload_gzip FROM enrichment_snapshot WHERE provider='WIKIDATA' AND entity_id IN ({placeholders})", group):
            claims = json.loads(gzip.decompress(compressed)).get("claims", {})
            for property_id, affected, reason in [("P1027", categories.get(entity, set()), "AWARD_BODY_METADATA"),
                                                   ("P585", ceremonies.get(entity, set()), "CEREMONY_DATE_METADATA")]:
                rows = claims.get(property_id, [])
                significant = set()
                deprecated = False
                for row in rows:
                    if row.get("rank") == "deprecated":
                        deprecated = True
                        continue
                    value = row.get("mainsnak", {}).get("datavalue", {}).get("value", {})
                    if isinstance(value, dict):
                        meaningful = value.get("id" if property_id == "P1027" else "time")
                        if meaningful:
                            significant.add(meaningful)
                if deprecated or len(significant) > 1:
                    for movie in affected:
                        reasons[movie].add(reason)
    connection.close()
    return reasons


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--db", type=Path, required=True)
    parser.add_argument("--ids-file", type=Path, required=True)
    parser.add_argument("--report", type=Path, required=True)
    args = parser.parse_args()
    found = candidates(args.db)
    args.ids_file.write_text(",".join(str(movie) for movie in sorted(found)), encoding="utf-8")
    counts = collections.Counter(reason for reasons in found.values() for reason in reasons)
    report = {"candidateMovies": len(found), "reasons": dict(counts),
              "movies": [{"movieId": movie, "reasons": sorted(found[movie])} for movie in sorted(found)]}
    args.report.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps({"candidateMovies": len(found), "reasons": dict(counts)}))
