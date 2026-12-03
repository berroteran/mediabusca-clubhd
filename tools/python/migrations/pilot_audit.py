"""Independent read-only SQLite comparisons; writes only the requested audit JSON."""
import argparse
import gzip
import hashlib
import json
import re
import sqlite3
from pathlib import Path
import sys
from tools.python.common import evidence_storage


def fingerprint(connection, table):
    columns = [row[1] for row in connection.execute(f'PRAGMA table_info("{table}")')]
    # Sort serialized rows, including NULL and values of every original column.
    records = sorted(json.dumps(row, ensure_ascii=False, separators=(",", ":"), default=str)
                     for row in connection.execute(f'SELECT * FROM "{table}"'))
    digest = hashlib.sha256()
    for row in records:
        digest.update(row.encode("utf-8"))
        digest.update(b"\n")
    return {"rows": len(records), "sha256": digest.hexdigest(), "columns": columns}


def audit(baseline, pilot):
    old = sqlite3.connect(f"file:{baseline.resolve()}?mode=ro", uri=True)
    new = sqlite3.connect(f"file:{pilot.resolve()}?mode=ro", uri=True)
    evidence_storage.register(new)
    try:
        evidence_storage.require_source_audit(new)
    except evidence_storage.SourceAuditUnavailable:
        old.close();new.close()
        raise
    tables = [row[0] for row in old.execute("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' AND name NOT LIKE 'enrichment_%'")]
    unchanged = {}
    for table in tables:
        before, after = fingerprint(old, table), fingerprint(new, table)
        unchanged[table] = {"unchanged": before == after, "baseline": before, "pilot": after}
    tmdb = []
    for movie, received in new.execute("SELECT movie_id,received_credits FROM enrichment_state WHERE provider='TMDB' AND last_success IS NOT NULL"):
        snapshots = new.execute("""SELECT s.payload_gzip FROM enrichment_snapshot s WHERE s.id IN (
            SELECT e.snapshot_id FROM enrichment_credit c INDEXED BY enrichment_credit_movie
            CROSS JOIN enrichment_evidence e
                ON e.fact_kind='CREDIT' AND e.fact_id=c.id
            WHERE c.movie_id=? AND c.provider='TMDB' AND c.active=1)""", (movie,)).fetchall()
        if not snapshots and received == 0:
            snapshots = new.execute("""SELECT s.payload_gzip FROM enrichment_snapshot s
                JOIN external_match em ON s.entity_id=CAST(em.tmdb_id AS TEXT)
                WHERE em.movie_id=? AND s.provider='TMDB'""", (movie,)).fetchall()
        # Pilot uses one immutable source response per movie; all its cast and crew must survive.
        if len(snapshots) != 1:
            tmdb.append({"movieId": movie, "passed": False, "reason": "expected one response"})
            continue
        source = json.loads(gzip.decompress(snapshots[0][0]))
        expected = len(source["cast"]) + len(source["crew"])
        actual = new.execute("SELECT COUNT(*) FROM enrichment_credit WHERE movie_id=? AND provider='TMDB' AND active=1", (movie,)).fetchone()[0]
        tmdb.append({"movieId": movie, "received": expected, "imported": actual, "passed": expected == actual == received})
    result = {
        "originalTables": unchanged,
        "literalAuditAvailable": evidence_storage.retains_literals(new),
        "qualifierSource": "snapshot reconstruction when literals are absent",
        "tmdbSourceComparisons": tmdb,
        "integrity": new.execute("PRAGMA integrity_check").fetchone()[0],
        "foreignKeyErrors": len(new.execute("PRAGMA foreign_key_check").fetchall()),
        "multipleCreditsSamePerson": new.execute("SELECT COUNT(*) FROM (SELECT movie_id,person_id FROM enrichment_credit WHERE active=1 AND person_id IS NOT NULL GROUP BY movie_id,person_id HAVING COUNT(*)>1)").fetchone()[0],
        "technicalCredits": new.execute("SELECT COUNT(*) FROM enrichment_credit WHERE kind='CREW' AND active=1").fetchone()[0],
        "awardAssertionsWithForWorkQualifier": new.execute("SELECT COUNT(DISTINCT a.id) FROM enrichment_award a JOIN enrichment_evidence e ON e.fact_kind='AWARD' AND e.fact_id=a.id WHERE a.provider='WIKIDATA' AND e.source_path LIKE '/claims/%' AND json_array_length(COALESCE(e.literal_json,evidence_source_json(e.snapshot_id,e.source_path)),'$.qualifiers.P1686')>0").fetchone()[0],
        "sharedAwardAssertions": new.execute("SELECT COUNT(*) FROM (SELECT award_id FROM enrichment_award_recipient GROUP BY award_id HAVING COUNT(*)>1)").fetchone()[0],
    }
    supports = {}
    for credit, entity in new.execute("""SELECT e.fact_id,s.entity_id FROM enrichment_evidence e
            JOIN enrichment_snapshot s ON s.id=e.snapshot_id
            WHERE e.fact_kind='CREDIT' AND e.source_path='/' AND s.provider='WIKIDATA'"""):
        supports.setdefault(credit, set()).add(entity)
    missing = []
    missing_role_names = []
    ambiguous_ordinals = []
    checked = 0
    for credit, movie, literal, character, order in new.execute("""SELECT c.id,c.movie_id,COALESCE(e.literal_json,evidence_source_json(e.snapshot_id,e.source_path)),c.character_name,c.billing_order FROM enrichment_credit c
            JOIN enrichment_evidence e ON e.fact_id=c.id AND e.fact_kind='CREDIT'
            WHERE c.provider='WIKIDATA' AND c.active=1 AND e.source_path LIKE '/claims/%'"""):
        statement = json.loads(literal)
        qualifiers = statement.get("qualifiers", {})
        names = {snak.get("datavalue", {}).get("value") for snak in qualifiers.get("P4633", [])
                 if isinstance(snak.get("datavalue", {}).get("value"), str)}
        absent_names = [name for name in names if not re.search(r"(?:^| / )" + re.escape(name) + r"(?: / |$)", character or "")]
        if absent_names:
            missing_role_names.append({"movieId": movie, "creditId": credit, "missingNames": sorted(absent_names)})
        ordinals = {snak.get("datavalue", {}).get("value") for snak in qualifiers.get("P1545", [])
                    if isinstance(snak.get("datavalue", {}).get("value"), str)}
        if len(ordinals) > 1 and order is not None:
            ambiguous_ordinals.append({"movieId": movie, "creditId": credit, "order": order})
        characters = {snak.get("datavalue", {}).get("value", {}).get("id")
                      for snak in statement.get("qualifiers", {}).get("P453", [])
                      if isinstance(snak.get("datavalue", {}).get("value"), dict)}
        characters.discard(None)
        if characters:
            checked += 1
        if not characters.issubset(supports.get(credit, set())):
            missing.append({"movieId": movie, "creditId": credit,
                            "missingCharacterEntities": sorted(characters - supports.get(credit, set()))})
    result["characterCreditsWithSourceChecked"] = checked
    result["missingCharacterEvidence"] = missing
    result["missingDeclaredRoleNames"] = missing_role_names
    result["ambiguouslySelectedBillingOrdinals"] = ambiguous_ordinals
    ambiguous_dates = []
    for award, movie, date, ceremony, literal in new.execute("""SELECT a.id,a.movie_id,a.award_date,a.ceremony,COALESCE(e.literal_json,evidence_source_json(e.snapshot_id,e.source_path))
            FROM enrichment_award a JOIN enrichment_evidence e ON e.fact_kind='AWARD' AND e.fact_id=a.id
            WHERE a.provider='WIKIDATA' AND a.active=1 AND e.source_path LIKE '/claims/%'"""):
        qualifiers = json.loads(literal).get("qualifiers", {})
        dates = {snak.get("datavalue", {}).get("value", {}).get("time")
                 for snak in qualifiers.get("P585", [])
                 if isinstance(snak.get("datavalue", {}).get("value"), dict)} - {None}
        ceremonies = {snak.get("datavalue", {}).get("value", {}).get("id")
                      for snak in qualifiers.get("P805", [])
                      if isinstance(snak.get("datavalue", {}).get("value"), dict)} - {None}
        if (len(dates) > 1 and date is not None) or (len(ceremonies) > 1 and (ceremony is not None or date is not None)):
            ambiguous_dates.append({"awardId": award, "movieId": movie, "date": date, "ceremony": ceremony})
    result["ambiguouslySelectedAwardEditions"] = ambiguous_dates
    result["passed"] = (all(item["unchanged"] for item in unchanged.values())
                        and bool(tmdb) and all(item["passed"] for item in tmdb)
                        and result["integrity"] == "ok" and result["foreignKeyErrors"] == 0
                        and result["multipleCreditsSamePerson"] > 0
                        and result["technicalCredits"] > 0
                        and result["awardAssertionsWithForWorkQualifier"] > 0
                        and result["sharedAwardAssertions"] > 0 and not missing and not ambiguous_dates
                        and not missing_role_names and not ambiguous_ordinals)
    old.close()
    new.close()
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--baseline", type=Path, required=True)
    parser.add_argument("--pilot", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    result = audit(args.baseline, args.pilot)
    args.output.write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps({key: value for key, value in result.items() if key != "originalTables" and key != "tmdbSourceComparisons"}))
    raise SystemExit(0 if result["passed"] else 1)
