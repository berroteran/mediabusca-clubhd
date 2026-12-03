#!/usr/bin/env python3
"""Build an immutable, offline identity-transfer plan; never mutate a database.

The output is a proposal for the separately reviewed consolidation orchestrator.
Its exact bytes are pinned by plan.json.sha256. Existing outputs are never replaced.
"""

from __future__ import annotations

import argparse
import datetime as dt
import gzip
import hashlib
import json
import re
import sqlite3
from pathlib import Path
from urllib.parse import parse_qs, urlsplit


ACCEPTED = {"VERIFIED_BY_ID", "VERIFIED_BY_METADATA", "VERIFIED_BY_REVIEW"}
MATCH_FIELDS = ("tmdb_id", "imdb_id", "matched_title", "confidence", "status", "updated_at")
INPUT_MATCH = ("oldTmdbId", "oldImdbId", "oldMatchedTitle", "oldConfidence", "oldStatus", "oldUpdatedAt")
from tools.python.common.paths import LEGACY_CLASSIFIER as PROJECT


def sha(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def file_sha(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def compact(value) -> str:
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"))


def require(condition: bool, message: str) -> None:
    if not condition:
        raise ValueError(message)


def snapshot_database(path: Path):
    """Reject unfinished backups and open a consistent SQLite read transaction."""
    path = path.resolve(strict=True)
    with path.open("rb") as stream:
        require(stream.read(16) == b"SQLite format 3\0", f"UNFINISHED_OR_INVALID_BACKUP:{path}")
    for suffix in ("-journal", "-wal"):
        sidecar = Path(str(path) + suffix)
        require(not sidecar.exists() or sidecar.stat().st_size == 0, f"BACKUP_HAS_WRITER_SIDECAR:{sidecar}")
    before = path.stat()
    connection = sqlite3.connect(path.as_uri() + "?mode=ro", uri=True)
    connection.row_factory = sqlite3.Row
    connection.execute("PRAGMA query_only=ON")
    connection.execute("BEGIN")
    return connection, {"path": str(path), "bytes": before.st_size, "mtimeNs": before.st_mtime_ns}


def finish_database(connection, info: dict) -> dict:
    connection.close()
    path = Path(info["path"])
    before = path.stat()
    require((before.st_size, before.st_mtime_ns) == (info["bytes"], info["mtimeNs"]), "BACKUP_CHANGED_DURING_READ")
    info = {**info, "sha256": file_sha(path)}
    after = path.stat()
    require((before.st_size, before.st_mtime_ns) == (after.st_size, after.st_mtime_ns), "BACKUP_CHANGED_DURING_HASH")
    return info


def decisions(path: Path, version: str):
    path = path.resolve(strict=True)
    raw = path.read_bytes()
    result = {}
    for line_number, line in enumerate(raw.splitlines(), 1):
        if not line.strip():
            continue
        decision = json.loads(line)
        movie_id = decision["movieId"]
        require(movie_id not in result, f"DUPLICATE_DECISION:{version}:{movie_id}")
        result[movie_id] = {"decision": decision, "json": line.decode("utf-8"), "sha256": sha(line),
                            "reference": str(path), "line": line_number, "version": version}
    return result, {"path": str(path), "bytes": len(raw), "sha256": sha(raw), "records": len(result)}


def inventory(connection, movie_id: int):
    row = connection.execute("SELECT id,canonical_title,release_year,release_label,normalized_key FROM movie WHERE id=?", (movie_id,)).fetchone()
    if row is None:
        return None
    result = dict(row)
    result["links"] = [dict(link) for link in connection.execute(
        "SELECT id,source_url AS url,source_title AS title FROM source_link WHERE movie_id=? ORDER BY id", (movie_id,))]
    return result


def match(connection, movie_id: int):
    row = connection.execute("SELECT movie_id,tmdb_id,imdb_id,matched_title,confidence,status,updated_at FROM external_match WHERE movie_id=?", (movie_id,)).fetchone()
    return dict(row) if row else None


def check_inventory(actual, expected: dict) -> bool:
    return actual == {"id": expected["id"], "canonical_title": expected["title"], "release_year": expected["year"],
                      "release_label": expected["releaseLabel"], "normalized_key": expected["normalizedKey"],
                      "links": sorted(expected["links"], key=lambda link: link["id"])}


def check_old_match(actual, expected: dict):
    expected_fields = dict(zip(MATCH_FIELDS, (expected.get(key) for key in INPUT_MATCH)))
    actual_fields = {key: actual.get(key) if actual else None for key in MATCH_FIELDS}
    if actual_fields == expected_fields:
        return {"status": "EXACT", "expected": expected_fields, "actual": actual_fields}
    non_time = MATCH_FIELDS[:-1]
    compatible = all(actual_fields[key] == expected_fields[key] for key in non_time)
    return {"status": "TIMESTAMP_ONLY_DIFFERENCE" if compatible else "CONFLICT",
            "expected": expected_fields, "actual": actual_fields,
            "rule": "Only timestamp differences are compatible; IDs, title, status and confidence must remain equal."}


class Evidence:
    def __init__(self):
        self.cache = {}

    def read(self, reference: str):
        if reference.startswith("imdb-dataset:"):
            return {"reference": reference, "kind": "TYPED_IMDB_DATASET_REFERENCE", "verifiedSnapshot": False}, None, None
        path = Path(reference).resolve(strict=True)
        key = str(path)
        if key in self.cache:
            return self.cache[key]
        metadata_bytes = path.read_bytes()
        metadata = json.loads(metadata_bytes)
        body_name = metadata.get("bodyFile", metadata.get("body_file"))
        body_path = (path.parent / body_name).resolve(strict=True) if body_name else path.with_suffix(".body.gz").resolve(strict=True)
        require(body_path.is_relative_to(path.parent), f"SNAPSHOT_BODY_OUTSIDE_DIRECTORY:{path}")
        encoding = metadata.get("bodyEncoding", "gzip")
        require(encoding in {"gzip", "identity"}, f"UNKNOWN_BODY_ENCODING:{path}")
        if encoding == "gzip":
            with gzip.open(body_path, "rb") as stream:
                body = stream.read(32 * 1024 * 1024 + 1)
        else:
            body = body_path.read_bytes()
        require(len(body) <= 32 * 1024 * 1024, f"SNAPSHOT_BODY_TOO_LARGE:{path}")
        require(sha(body) == metadata.get("sha256"), f"SNAPSHOT_BODY_HASH_MISMATCH:{path}")
        if metadata.get("transcriptionFile"):
            require(file_sha(Path(metadata["transcriptionFile"])) == metadata.get("transcriptionSha256"), f"TRANSCRIPTION_HASH_MISMATCH:{path}")
        info = {"reference": key, "kind": "HASH_VERIFIED_SNAPSHOT", "verifiedSnapshot": True,
                "metadataSha256": sha(metadata_bytes), "bodyFile": str(body_path), "bodyEncoding": encoding,
                "sha256": sha(body), "url": metadata.get("url"), "capturedAt": metadata.get("fetchedAt"),
                "httpStatus": metadata.get("status"), "error": metadata.get("error")}
        self.cache[key] = info, metadata, body
        return self.cache[key]


def evidence_references(decision: dict):
    values = list(decision.get("evidence", []))
    for candidate in decision.get("candidates", []):
        if candidate.get("id") == decision.get("tmdbId") and candidate.get("type") == "MOVIE":
            values.extend(candidate.get("evidence", []))
    return list(dict.fromkeys(values))


def title_fields(movie_id: int, decision: dict, verified: list):
    """Use only the selected movie's successful detail response, requested en-US."""
    matching = []
    for info, metadata, body in verified:
        if not metadata:
            continue
        url = urlsplit(metadata.get("url", ""))
        if url.scheme != "https" or url.hostname != "api.themoviedb.org" or url.username or url.password:
            continue
        if url.path != f"/3/movie/{decision['tmdbId']}" or parse_qs(url.query).get("language") != ["en-US"]:
            continue
        if metadata.get("status") != 200 or metadata.get("error") is not None:
            continue
        data = json.loads(body)
        require(type(data.get("id")) is int and data["id"] == decision["tmdbId"], f"DETAIL_ID_MISMATCH:{movie_id}")
        for imdb_id in (data.get("imdb_id"), data.get("external_ids", {}).get("imdb_id")):
            if imdb_id and decision.get("imdbId"):
                require(imdb_id == decision["imdbId"], f"DETAIL_IMDB_ID_MISMATCH:{movie_id}")
        matching.append((info, data))
    if not matching:
        return {}, [], ["MISSING_HASH_VERIFIED_EN_US_MOVIE_DETAIL"], []
    literal_pairs = {(data.get("original_title"), data.get("title")) for _, data in matching}
    require(len(literal_pairs) == 1, f"CONFLICTING_DETAIL_TITLES:{movie_id}")
    info, data = sorted(matching, key=lambda item: (item[0].get("capturedAt") or "", item[0]["reference"]))[-1]
    titles, provenance, errors, missing = {}, [], [], []

    def assign(field, value, path, literal):
        if not isinstance(value, str) or not value.strip():
            errors.append("EMPTY_DETAIL_FIELD:" + field)
            return
        titles[field] = value
        provenance.append({"movieId": movie_id, "field": field, "value": value, "provider": "TMDB",
                           "url": info["url"], "reference": info["reference"], "path": path,
                           "capturedAt": info["capturedAt"], "sha256": info["sha256"], "literal": compact(literal)})

    assign("original_title", data.get("original_title"), "/original_title", data.get("original_title"))
    assign("international_title", data.get("title"), "/title", {"requestedLanguage": "en-US", "title": data.get("title")})
    translations = [(i, entry) for i, entry in enumerate(data.get("translations", {}).get("translations", []))
                    if entry.get("iso_639_1") == "en" and isinstance(entry.get("data", {}).get("title"), str)
                    and entry["data"]["title"].strip()]
    us = [(i, entry) for i, entry in translations if entry.get("iso_3166_1") == "US"]
    if us:
        index, entry = us[0]
        assign("english_title", entry["data"]["title"], f"/translations/translations/{index}/data/title", entry)
    elif data.get("original_language") == "en":
        assign("english_title", data.get("original_title"), "/original_title", {"original_language": "en", "original_title": data.get("original_title")})
    elif translations:
        index, entry = sorted(translations, key=lambda pair: (pair[1].get("iso_3166_1", ""), pair[0]))[0]
        assign("english_title", entry["data"]["title"], f"/translations/translations/{index}/data/title", entry)
    else:
        missing.append({"field": "english_title", "reason": "NO_DOCUMENTED_ENGLISH_TRANSLATION_OR_ENGLISH_ORIGINAL"})
    return titles, provenance, errors, missing


def prepare(args):
    run = args.run_dir.resolve()
    v3, v3_info = decisions(args.v3_decisions, "v3")
    v4, v4_info = decisions(args.v4_decisions, "v4")
    latest = {**v3, **v4}
    accepted_v3 = {key: value for key, value in v3.items() if value["decision"]["status"] in ACCEPTED}
    accepted_v4 = {key: value for key, value in v4.items() if value["decision"]["status"] in ACCEPTED}
    require(not set(accepted_v3) & set(accepted_v4), "ACCEPTED_V3_V4_OVERLAP")
    require(len(accepted_v3) == args.expected_v3, "UNEXPECTED_V3_ACCEPTED_COUNT")
    require(len(accepted_v4) == args.expected_v4, "UNEXPECTED_V4_ACCEPTED_COUNT")
    imdb_only = {key: value for key, value in v4.items() if value["decision"]["status"] == "IDENTIFIED_IMDB_ONLY"}
    require(set(imdb_only) == {1377}, "UNEXPECTED_IMDB_ONLY_SCOPE")
    accepted = {**accepted_v3, **accepted_v4, **imdb_only}
    destination, destination_info = snapshot_database(run / "collections-before.db")
    source, source_info = snapshot_database(run / "identities-source.db")
    evidence = Evidence()
    updates, field_evidence, all_errors = [], [], []
    protected = [dict(row) for row in destination.execute("SELECT movie_id,tmdb_id,imdb_id,matched_title,confidence,status,updated_at FROM external_match WHERE status='MATCHED' ORDER BY movie_id")]
    require(len(protected) == args.expected_protected, "UNEXPECTED_PROTECTED_MATCH_COUNT")
    protected_ids = {row["movie_id"] for row in protected}
    require(not protected_ids & set(accepted), "REFUSING_TO_OVERWRITE_EXISTING_MATCHED_MOVIES")
    for movie_id, item in sorted(accepted.items()):
        d = item["decision"]
        errors, verified = [], []
        before = inventory(destination, movie_id)
        source_inventory = inventory(source, movie_id)
        if not check_inventory(before, d["input"]):
            errors.append("DESTINATION_INVENTORY_OR_LINKS_DIFFER_FROM_DECISION")
        if not check_inventory(source_inventory, d["input"]):
            errors.append("SOURCE_INVENTORY_OR_LINKS_DIFFER_FROM_DECISION")
        before_match, source_match = match(destination, movie_id), match(source, movie_id)
        old_check = check_old_match(before_match, d["input"])
        if old_check["status"] == "CONFLICT":
            errors.append("DESTINATION_OLD_MATCH_CONFLICT")
        if item["version"] == "v3" and (not source_match or source_match["status"] != "MATCHED"
                or source_match["tmdb_id"] != d["tmdbId"] or source_match["imdb_id"] != d["imdbId"]):
            errors.append("V3_IDENTITY_DIFFERS_FROM_MATCHED_SOURCE_BACKUP")
        if d["status"] in ACCEPTED and (not d.get("complete") or not isinstance(d.get("tmdbId"), int) or d["tmdbId"] < 1):
            errors.append("ACCEPTED_DECISION_INCOMPLETE_OR_INVALID_ID")
        if d.get("imdbId") is not None and not re.fullmatch(r"tt[0-9]{7,}", d["imdbId"]):
            errors.append("INVALID_IMDB_ID")
        for reference in evidence_references(d):
            try:
                verified.append(evidence.read(reference))
            except (ValueError, OSError, KeyError, TypeError) as error:
                errors.append("INVALID_EVIDENCE:" + reference + ":" + str(error))
        titles, provenance, missing = {}, [], []
        if d["status"] in ACCEPTED:
            try:
                titles, provenance, title_errors, missing = title_fields(movie_id, d, verified)
                errors.extend(title_errors)
            except (ValueError, KeyError, TypeError) as error:
                errors.append(str(error))
        else:
            if d.get("tmdbId") is not None or d.get("imdbId") != "tt32094375" or d.get("resolvedReleaseYear") != 2024:
                errors.append("IMDB_ONLY_IDENTITY_CONFLICT")
            missing.append({"field": "TMDB_titles", "reason": "EXPECTED_NO_TMDB_IDENTITY_FOR_IMDB_ONLY_WORK"})
        primary = destination.execute("SELECT inventory_title,international_title,original_title,updated_at FROM movie_primary_title WHERE movie_id=?", (movie_id,)).fetchone()
        before_titles = dict(primary) if primary else None
        for field, value in titles.items():
            if before_titles and field in before_titles and before_titles[field] is not None and before_titles[field] != value:
                errors.append("EXISTING_TITLE_CONFLICT:" + field)
        update = {"movieId": movie_id, "tmdbId": d.get("tmdbId"), "imdbId": d.get("imdbId"), "title": d.get("title"),
                  "titles": titles, "kind": "ACCEPTED_TMDB" if d["status"] in ACCEPTED else "IDENTIFIED_IMDB_ONLY",
                  "decisionVersion": item["version"], "decisionSha256": item["sha256"],
                  "decisionReference": {"file": item["reference"], "line": item["line"]},
                  "before": {"inventory": before, "match": before_match, "titles": before_titles},
                  "after": {"inventory": before, "tmdb_id": d.get("tmdbId"), "imdb_id": d.get("imdbId"),
                            "matched_title": d.get("title"), "match_status": "MATCHED" if d["status"] in ACCEPTED else "IDENTIFIED_IMDB_ONLY",
                            "match_confidence": 1.0 if d["status"] in ACCEPTED else None, **titles},
                  "oldMatchValidation": old_check, "sourceBackupMatch": source_match,
                  "evidence": [info for info, _, _ in verified], "missingFields": missing,
                  "validationErrors": errors, "applyEligible": not errors}
        updates.append(update)
        field_evidence.extend(provenance)
        all_errors.extend({"movieId": movie_id, "error": error} for error in errors)
    destination_info = finish_database(destination, destination_info)
    source_info = finish_database(source, source_info)
    prepared = dt.datetime.now(dt.timezone.utc).isoformat()
    for update in updates:
        update["after"]["match_updated_at"] = prepared
    serialized_decisions = [{"movieId": key, "status": value["decision"]["status"], "sha256": value["sha256"],
                             "json": value["json"], "version": value["version"],
                             "reference": value["reference"], "line": value["line"]} for key, value in sorted(latest.items())]
    return {"schemaVersion": 1, "preparedAtUTC": prepared, "readyForApply": not all_errors,
            "scope": "OFFLINE_PLAN_ONLY_NO_DATABASE_WRITES", "updates": updates, "decisions": serialized_decisions,
            "fieldEvidence": field_evidence, "validationErrors": all_errors,
            "inputs": {"destinationBackup": destination_info, "identitySourceBackup": source_info, "v3": v3_info, "v4": v4_info},
            "protectedMatches": {"count": len(protected), "sha256": sha(compact(protected).encode("utf-8")),
                                 "movieIds": sorted(protected_ids), "rule": "No protected movie ID appears in updates."},
            "statistics": {"acceptedV3": len(accepted_v3), "acceptedV4": len(accepted_v4), "imdbOnly": len(imdb_only),
                           "updates": len(updates), "decisions": len(serialized_decisions),
                           "pendingDecisions": sum(row["status"] not in ACCEPTED | {"IDENTIFIED_IMDB_ONLY"} for row in serialized_decisions),
                           "originalTitles": sum("original_title" in row["titles"] for row in updates),
                           "internationalTitles": sum("international_title" in row["titles"] for row in updates),
                           "verifiedEnglishTitles": sum("english_title" in row["titles"] for row in updates),
                           "blockedUpdates": sum(bool(row["validationErrors"]) for row in updates)},
            "titleRules": {"original_title": "Literal /original_title from hash-verified selected TMDB movie detail.",
                           "international_title": "Literal /title from detail requested with language=en-US; may be an original-language fallback.",
                           "english_title": "Explicit en translation title, or original_title only if original_language=en. Never inferred from request locale."},
            "immutability": "Exact output bytes are pinned in the adjacent .sha256 file. Existing plans are never overwritten. Review and apply must verify this hash and all input hashes."}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--run-dir", type=Path, default=PROJECT / "data/catalog-consolidation-20261128")
    parser.add_argument("--v3-decisions", type=Path, default=PROJECT / "data/identity-20261123/final-v3-complete/decisions.jsonl")
    parser.add_argument("--v4-decisions", type=Path, default=PROJECT / "data/identity-20261128-correction/final-online/decisions.jsonl")
    parser.add_argument("--output", type=Path)
    parser.add_argument("--expected-v3", type=int, default=239)
    parser.add_argument("--expected-v4", type=int, default=16)
    parser.add_argument("--expected-protected", type=int, default=6276)
    args = parser.parse_args()
    output = (args.output or args.run_dir / "plan.json").resolve()
    digest_path = output.with_name(output.name + ".sha256")
    require(not output.exists() and not digest_path.exists(), "PLAN_OUTPUT_ALREADY_EXISTS")
    plan = prepare(args)
    payload = (json.dumps(plan, ensure_ascii=False, indent=2) + "\n").encode("utf-8")
    with output.open("xb") as stream:
        stream.write(payload)
    with digest_path.open("x", encoding="utf-8") as stream:
        stream.write(sha(payload) + "  " + output.name + "\n")
    print(compact({"plan": str(output), "sha256": sha(payload), "readyForApply": plan["readyForApply"], "statistics": plan["statistics"]}))
    return 0 if plan["readyForApply"] else 2


if __name__ == "__main__":
    raise SystemExit(main())
