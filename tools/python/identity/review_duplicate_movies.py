#!/usr/bin/env python3
"""Review shared movie identifiers using retained primary evidence; never write SQLite.

--fetch-missing permits bounded TMDB detail reads using a Bearer token file.
The token and request headers are never included in logs or saved evidence.
"""
from __future__ import annotations

import argparse
import collections
import concurrent.futures
import datetime as dt
import email.utils
import gzip
import hashlib
import json
import re
import sqlite3
import threading
import time
import unicodedata
import urllib.error
import urllib.request
import uuid
from html.parser import HTMLParser
from pathlib import Path
from urllib.parse import urlsplit

from tools.python.identity.prepare_consolidated_identities import Evidence, compact, file_sha, require, sha

from tools.python.common.paths import LEGACY_CLASSIFIER as PROJECT, ROOT
INDIVIDUAL_TYPES = {"movie", "tvMovie", "short", "tvShort", "video"}
EDITION = r"(?:unrated|uncut|director['’]?s?\s+cut|extended(?:\s+(?:cut|edition))?|final\s+cut|theatrical(?:\s+cut)?|DC)"
EDITION_END = re.compile(r"(?i)^(.*?)(?:\s*[\[(](" + EDITION + r")[\])]|\s+(" + EDITION + r"))\s*$")
PART = re.compile(r"(?i)\b(part|parte)\s+(VIII|VII|III|VI|IV|IX|II|V|I|X)\b")
ROMAN = ["I", "II", "III", "IV", "V", "VI", "VII", "VIII", "IX", "X"]


class MainPost(HTMLParser):
    """Literal first-post text; excludes replies, quotes, code and related blocks."""
    def __init__(self):
        super().__init__()
        self.stack, self.text, self.links = [], [], []
        self.article, self.done = None, False

    def handle_starttag(self, tag, attrs):
        attrs = dict(attrs)
        classes = set(attrs.get("class", "").split())
        parent = self.stack[-1][1:] if self.stack else (False, False)
        body = parent[0] or "message-body" in classes
        skip = parent[1] or tag in {"script", "style", "pre", "code", "blockquote"} or bool(classes & {
            "quote", "bbCodeBlock--quote", "message-signature", "signature", "related", "relatedThreads"})
        if self.article is None and not self.done and tag == "article" and ("message" in classes or attrs.get("data-content", "").startswith("post-")):
            self.article = len(self.stack)
        if self.article is not None and body and not skip:
            if tag in {"br", "p", "div", "li", "tr", "td"}:
                self.text.append("\n")
            if tag == "a" and "href" in attrs:
                self.links.append(attrs["href"])
        if tag not in {"br", "img", "hr", "meta", "link", "input", "source", "wbr", "embed"}:
            self.stack.append((tag, body, skip))

    def handle_endtag(self, tag):
        for index in range(len(self.stack)-1, -1, -1):
            if self.stack[index][0] == tag:
                if self.article is not None and index <= self.article:
                    self.article, self.done = None, True
                self.stack = self.stack[:index]
                break

    def handle_data(self, value):
        if self.article is not None and self.stack and self.stack[-1][1] and not self.stack[-1][2]:
            self.text.append(value)

    def value(self):
        return "\n".join(line.strip() for line in "".join(self.text).splitlines() if line.strip())


def normalized(value):
    value = unicodedata.normalize("NFKC", value or "").lower()
    return " ".join("".join(c if unicodedata.category(c)[0] in "LNM" else " " for c in value).split())


def title_key(value):
    return normalized(PART.sub(lambda m: m[1] + " " + str(ROMAN.index(m[2].upper()) + 1), value or ""))


def title_match(literal, aliases):
    if title_key(literal) in aliases:
        return {"matched": True, "method": "COMPLETE_DOCUMENTED_TITLE", "components": [literal]}
    terminal = re.fullmatch(r"(.+?)\s*[\[(]([^()\[\]]+)[\])]\s*", literal)
    parts = [terminal[1].strip(), terminal[2].strip()] if terminal else re.split(r"\s+(?:\||-|—|–|aka)\s+", literal, flags=re.I)
    if len(parts) > 1 and all(title_key(part) in aliases for part in parts):
        return {"matched": True, "method": "ALL_COMPLETE_DOCUMENTED_ALIASES", "components": parts}
    return {"matched": False, "method": "NO_COMPLETE_DOCUMENTED_TITLE", "components": parts}


def groups_from_database(database):
    before = database.stat()
    con = sqlite3.connect(database.resolve().as_uri() + "?mode=ro", uri=True)
    con.row_factory = sqlite3.Row
    con.execute("PRAGMA query_only=ON")
    rows = {r["id"]: dict(r) for r in con.execute("SELECT * FROM movie ORDER BY id")}
    shared = collections.defaultdict(list)
    ignored = []
    for row in rows.values():
        if type(row.get("tmdb_id")) is int and row["tmdb_id"] > 0:
            shared[("TMDB", str(row["tmdb_id"]))].append(row["id"])
        if re.fullmatch(r"tt[0-9]{7,}", row.get("imdb_id") or ""):
            shared[("IMDb", row["imdb_id"])].append(row["id"])
        elif row.get("imdb_id") is not None:
            ignored.append({"movieId": row["id"], "value": row["imdb_id"], "reason": "EMPTY_OR_INVALID_IMDB_ID_IS_NOT_IDENTITY"})
    shared = {key: ids for key, ids in shared.items() if len(ids) > 1}
    parent = {movie_id: movie_id for ids in shared.values() for movie_id in ids}

    def find(movie_id):
        while parent[movie_id] != movie_id:
            parent[movie_id] = parent[parent[movie_id]]
            movie_id = parent[movie_id]
        return movie_id

    for ids in shared.values():
        for movie_id in ids[1:]:
            a, b = find(ids[0]), find(movie_id)
            parent[max(a, b)] = min(a, b)
    components = collections.defaultdict(list)
    for movie_id in sorted(parent):
        components[find(movie_id)].append(movie_id)
    requested = set(parent)
    for movie_id in requested:
        row = rows[movie_id]
        row["links"] = [dict(r) for r in con.execute("""SELECT sl.*,sm.parsed_title,sm.release_year AS parsed_release_year,
            sm.edition,sm.version FROM source_link sl LEFT JOIN source_link_metadata sm ON sm.source_link_id=sl.id
            WHERE sl.movie_id=? ORDER BY sl.id""", (movie_id,))]
        row["titleVariants"] = [dict(r) for r in con.execute("SELECT * FROM movie_title_variant WHERE movie_id=? ORDER BY title,title_kind,language_code", (movie_id,))]
        row["identityEvidence"] = []
        for table, raw_column, digest_column in (("catalog_resolution_evidence", "evidence_json", "decision_sha256"), ("identity_decision", "evidence_json", None)):
            for record in con.execute(f"SELECT * FROM {table} WHERE movie_id=?", (movie_id,)):
                record = dict(record)
                raw = record[raw_column]
                decision = json.loads(raw)
                row["identityEvidence"].append({"table": table, "runId": record["run_id"], "status": record["status"],
                    "sha256": record[digest_column] if digest_column else sha(raw.encode("utf-8")),
                    "rawJson": raw, "decision": decision})
    con.close()
    require((before.st_size, before.st_mtime_ns) == (database.stat().st_size, database.stat().st_mtime_ns), "SOURCE_DATABASE_CHANGED_WHILE_READING")
    return [{"groupId": f"shared-{canonical}", "canonicalMovieId": canonical, "members": [rows[i] for i in ids],
             "sharedKeys": [{"provider": key[0], "id": key[1], "movieIds": members} for key, members in shared.items() if set(members) <= set(ids)]}
            for canonical, ids in sorted(components.items())], ignored, before


def selected_dataset(path, needed, is_akas=False):
    manifest_path = Path(str(path) + ".json")
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    require(file_sha(path) == manifest["sha256"], "OFFICIAL_DATASET_HASH_MISMATCH:" + str(path))
    wanted = {value.encode("ascii") for value in needed}
    records = collections.defaultdict(list)
    with gzip.open(path, "rb") as stream:
        columns = stream.readline().decode("utf-8").rstrip("\r\n").split("\t")
        for line_number, raw in enumerate(stream, 2):
            title_id = raw.partition(b"\t")[0]
            if title_id not in wanted:
                continue
            line = raw.rstrip(b"\r\n")
            row = dict(zip(columns, line.decode("utf-8").split("\t")))
            records[title_id.decode("ascii")].append({"row": row, "line": line_number, "rawRow": line.decode("utf-8"), "rowSha256": sha(line)})
    return records, {"path": str(path.resolve()), "manifest": str(manifest_path.resolve()), "manifestSha256": file_sha(manifest_path),
                     "sha256": manifest["sha256"], "url": manifest["url"], "fetchedAt": manifest.get("fetched_at"),
                     "selectedIds": len(records), "selectedRows": sum(len(rows) for rows in records.values()),
                     "kind": "IMDb_TITLE_AKAS" if is_akas else "IMDb_TITLE_BASICS"}


def reuse_datasets(report_path, needed):
    """Reuse the exact retained rows from a previously hashed, full-archive scan."""
    expected = Path(str(report_path) + ".sha256").read_text(encoding="utf-8").split()[0]
    require(file_sha(report_path) == expected, "REUSED_DATASET_REPORT_HASH_MISMATCH")
    report = json.loads(report_path.read_text(encoding="utf-8"))
    for dataset in report["datasets"]:
        require(file_sha(Path(dataset["path"])) == dataset["sha256"], "REUSED_DATASET_ARCHIVE_CHANGED")
        require(file_sha(Path(dataset["manifest"])) == dataset["manifestSha256"], "REUSED_DATASET_MANIFEST_CHANGED")
    basics, akas = collections.defaultdict(list), collections.defaultdict(list)
    for group in report["groups"]:
        for collection, name, key in ((basics, "imdbBasics", "tconst"), (akas, "imdbAliases", "titleId")):
            for row in group[name]:
                require(sha(row["rawRow"].encode("utf-8")) == row["rowSha256"], "REUSED_IMDB_ROW_HASH_MISMATCH")
                movie_id = row["row"][key]
                if movie_id in needed and not any(r["line"] == row["line"] for r in collection[movie_id]):
                    collection[movie_id].append(row)
    require(set(basics) == set(needed), "REUSED_IMDB_ROWS_DO_NOT_COVER_CURRENT_GROUPS")
    manifests = {item["kind"]: item for item in report["datasets"]}
    return basics, akas, manifests["IMDb_TITLE_BASICS"], manifests["IMDb_TITLE_AKAS"], {"reference": str(report_path.resolve()), "sha256": expected}


def cached_details(ids, folders):
    reader, found, failures = Evidence(), collections.defaultdict(list), []
    for folder in folders:
        if not folder.exists():
            continue
        for path in folder.glob("*.json"):
            try:
                meta = json.loads(path.read_text(encoding="utf-8"))
                parsed = urlsplit(meta.get("url") or "")
                match = re.fullmatch(r"/3/movie/(\d+)", parsed.path)
                if parsed.hostname != "api.themoviedb.org" or not match or int(match[1]) not in ids:
                    continue
                # A retained wrapper may point to the original HTTP metadata.
                if meta.get("originalReference") and Path(meta["originalReference"]).exists():
                    path = Path(meta["originalReference"])
                info, metadata, body = reader.read(str(path))
                if metadata.get("status") != 200 or metadata.get("error") is not None:
                    continue
                data = json.loads(body)
                require(data.get("id") == int(match[1]), "RAW_TMDB_ID_MISMATCH")
                if not any(old["sha256"] == info["sha256"] for old in found[data["id"]]):
                    found[data["id"]].append({**info, "data": data})
            except (OSError, ValueError, KeyError, TypeError) as error:
                failures.append({"reference": str(path), "error": str(error)})
    return found, failures


def fetch_missing(ids, token_file, directory):
    directory.mkdir(parents=True, exist_ok=True)
    token = token_file.read_text(encoding="utf-8-sig").strip()
    if token.lower().startswith("bearer "):
        token = token[7:].strip()
    require(bool(token) and "\n" not in token and "\r" not in token, "INVALID_BEARER_TOKEN_FILE")
    lock, next_request, cooldown = threading.Lock(), [0.0], [0.0]

    def reserve():
        # Reserve only when a request can start. A newly received Retry-After
        # also delays waiting workers instead of leaving old reservations live.
        while True:
            with lock:
                now = time.monotonic()
                delay = max(next_request[0], cooldown[0]) - now
                if delay <= 0:
                    next_request[0] = now + 0.36
                    return
            time.sleep(min(delay, 1.0))

    def fetch(movie_id):
        url = f"https://api.themoviedb.org/3/movie/{movie_id}?language=en-US&append_to_response=external_ids,alternative_titles,translations,release_dates,credits"
        attempts = []
        for attempt in range(3):
            reserve()
            status, data, error, retry = 0, b"", None, None
            captured = dt.datetime.now(dt.timezone.utc).isoformat()
            try:
                request = urllib.request.Request(url, headers={"Authorization": "Bearer " + token, "Accept": "application/json", "User-Agent": "ClubHDIdentityDeduplication/1.0"})
                with urllib.request.urlopen(request, timeout=40) as response:
                    status, data = response.status, response.read(16 * 1024 * 1024 + 1)
            except urllib.error.HTTPError as failure:
                status, data, retry = failure.code, failure.read(16 * 1024 * 1024 + 1), failure.headers.get("Retry-After")
                error = "HTTP_" + str(status)
            except (OSError, urllib.error.URLError) as failure:
                error = "NETWORK_" + type(failure).__name__
            if len(data) > 16 * 1024 * 1024:
                data, error = b"", "BODY_TOO_LARGE"
            key = sha(url.encode("utf-8")) + "-" + uuid.uuid4().hex
            body_path, metadata_path = directory / (key + ".body.gz"), directory / (key + ".json")
            with body_path.open("xb") as stream:
                stream.write(gzip.compress(data, mtime=0))
            metadata = {"url": url, "status": status, "fetchedAt": captured, "sha256": sha(data), "bodyFile": body_path.name,
                        "bodyEncoding": "gzip", "error": error, "attempt": attempt + 1}
            with metadata_path.open("x", encoding="utf-8") as stream:
                json.dump(metadata, stream, ensure_ascii=False, indent=2)
            attempts.append({"reference": str(metadata_path.resolve()), **metadata})
            if error is None or status not in {0, 429, 500, 502, 503, 504}:
                break
            delay = attempt + 1
            if retry:
                try:
                    delay = max(0, float(retry))
                except ValueError:
                    try:
                        delay = max(0, (email.utils.parsedate_to_datetime(retry) - dt.datetime.now(dt.timezone.utc)).total_seconds())
                    except (ValueError, TypeError):
                        pass
            with lock:
                cooldown[0] = max(cooldown[0], time.monotonic() + delay)
        return {"tmdbId": movie_id, "attempts": attempts}

    results = []
    with concurrent.futures.ThreadPoolExecutor(max_workers=4) as pool:
        for result in pool.map(fetch, sorted(ids)):
            results.append(result)
            if len(results) % 20 == 0:
                print("TMDB detail attempts completed:", len(results), "of", len(ids), flush=True)
    return results


def provider_aliases(basic, akas, details):
    aliases = collections.defaultdict(list)
    for row in basic:
        for field in ("primaryTitle", "originalTitle"):
            aliases[title_key(row["row"][field])].append({"provider": "IMDb", "field": field, "value": row["row"][field], "line": row["line"], "rowSha256": row["rowSha256"]})
    for row in akas:
        value = row["row"]["title"]
        aliases[title_key(value)].append({"provider": "IMDb", "field": "AKA", "value": value, "line": row["line"], "rowSha256": row["rowSha256"]})
    for detail in details:
        data = detail["data"]
        values = [("/title", data.get("title")), ("/original_title", data.get("original_title"))]
        values += [(f"/alternative_titles/titles/{i}/title", entry.get("title")) for i, entry in enumerate(data.get("alternative_titles", {}).get("titles", []))]
        values += [(f"/translations/translations/{i}/data/title", entry.get("data", {}).get("title")) for i, entry in enumerate(data.get("translations", {}).get("translations", []))]
        for path, value in values:
            if value:
                aliases[title_key(value)].append({"provider": "TMDB", "field": path, "value": value, "reference": detail["reference"], "sha256": detail["sha256"]})
    aliases.pop("", None)
    return aliases


def source_identity_support(finding, member, tmdb_id, imdb_id, basic, aliases, reader):
    """Recheck the specific literal observations; these remain review proposals."""
    require(finding["movieId"] == member["id"] and finding["tmdbId"] == tmdb_id and finding["imdbId"] == imdb_id,
            "SOURCE_FINDING_IDENTITY_MISMATCH")
    source_info, source_meta, body = reader.read(finding["sourceReference"])
    require(source_info["sha256"] == finding["sourceSha256"] and source_meta["status"] == 200
            and source_meta["url"] == finding["postUrl"], "SOURCE_FINDING_SNAPSHOT_MISMATCH")
    require(any(link["source_url"] == finding["postUrl"] for link in member["links"]), "SOURCE_FINDING_NOT_MEMBER_POST")
    parsed = MainPost()
    parsed.feed(body.decode("utf-8"))
    text = parsed.value()
    original = re.search(r"(?im)^T[ií]tulo\s+original\s*:\s*(.+)$", text)
    year = re.search(r"(?im)^A[nñ]o\s*:\s*(\d{4})", text)
    require(original and original[1].strip() == finding["originalTitleLiteral"], "SOURCE_ORIGINAL_TITLE_LITERAL_MISMATCH")
    require(year and year[1] == finding["sourceYearLiteral"] == basic[0]["row"]["startYear"], "SOURCE_YEAR_LITERAL_MISMATCH")
    published_ids = sorted(set(re.findall(r"https?://(?:www\.)?imdb\.com/(?:[a-z]{2}/)?title/(tt\d+)", " ".join(parsed.links))))
    require(published_ids == finding["sourceImdbIds"] and published_ids in ([], [imdb_id]), "SOURCE_PUBLISHED_IMDB_CONFLICT")
    info, metadata, raw = reader.read(finding["rawTmdbReference"])
    data = json.loads(raw)
    require(info["sha256"] == finding["rawTmdbSha256"] and metadata["status"] == 200 and data["id"] == tmdb_id,
            "SOURCE_FINDING_RAW_DETAIL_MISMATCH")
    require({v for v in (data.get("imdb_id"), data.get("external_ids", {}).get("imdb_id")) if v} == {imdb_id}, "SOURCE_FINDING_RAW_CROSS_ID_CONFLICT")
    director_field = re.search(r"(?im)^(?:Director|Direcci[oó]n)\s*:\s*(.+)$", text)
    cast_field = re.search(r"(?im)^Reparto\s*:\s*(.+)$", text)
    source_directors = {normalized(v.strip()) for v in director_field[1].split(",")} if director_field else set()
    source_cast = {normalized(v.strip()) for v in cast_field[1].split(",")} if cast_field else set()
    directors, cast_ids = [], set()
    for witness in finding["directorWitnesses"]:
        credit = next((c for c in data.get("credits", {}).get("crew", []) if c.get("id") == witness["personId"]
                       and c.get("credit_id") == witness["creditId"] and c.get("job") == "Director"), None)
        require(credit and credit["name"] == witness["providerName"] and normalized(witness["sourceName"]) in source_directors
                and normalized(credit["name"]) == normalized(witness["sourceName"]), "SOURCE_DIRECTOR_WITNESS_MISMATCH")
        directors.append(witness)
    for witness in finding["actorWitnesses"]:
        credit = next((c for c in data.get("credits", {}).get("cast", []) if c.get("id") == witness["personId"]
                       and c.get("credit_id") == witness["creditId"]), None)
        require(credit and credit["name"] == witness["providerName"] and normalized(credit["name"]) == normalized(witness["sourceName"]), "SOURCE_CAST_WITNESS_MISMATCH")
        if witness["sourceKind"] == "LITERAL_CAST_FIELD":
            require(normalized(witness["sourceName"]) in source_cast, "SOURCE_CAST_NAME_NOT_LITERAL")
        else:
            require(witness["sourceKind"] == "LITERAL_CHARACTER_PERFORMER_TEXT" and witness["sourceLiteral"] in text
                    and witness["sourceLiteral"] == witness["sourceCharacter"] + " (" + witness["sourceName"] + ")", "SOURCE_NARRATIVE_NAME_NOT_LITERAL")
            require(credit.get("character") == witness["providerCharacter"], "RAW_CHARACTER_LITERAL_MISMATCH")
        cast_ids.add(witness["personId"])
    require(directors or len(cast_ids) >= 2, "SOURCE_FINDING_NO_CREATIVE_CORROBORATION")
    original = finding["originalTitleLiteral"]
    documented = finding["documentedTitleLiteral"]
    require(title_match(documented, aliases)["matched"], "SOURCE_FINDING_DOCUMENTED_TITLE_ABSENT")
    rule = finding["titleRule"]
    if rule == "SOURCE_LABELED_ORIGINAL_TITLE":
        require(original == documented and title_match(original, aliases)["matched"], "SOURCE_FINDING_ORIGINAL_TITLE_NOT_COMPLETE")
    else:
        require(published_ids == [imdb_id] and directors, "SOURCE_ANNOTATION_NEEDS_PUBLISHED_ID_AND_DIRECTOR")
        terminal = re.fullmatch(r"(.+?)\s*[\[(]([^()\[\]]+)[\])]\s*", original)
        require(terminal is not None, "SOURCE_ANNOTATION_NOT_TERMINAL")
        if rule == "SOURCE_ORIGINAL_WITH_EXPLICIT_FRANCHISE_ORDINAL":
            require(terminal[1].strip() == documented and re.fullmatch(r"(?:james bond|mr bean) \d+", normalized(terminal[2])), "SOURCE_ANNOTATION_NOT_EXPLICIT_FRANCHISE_ORDINAL")
        elif rule == "PUBLISHED_ID_BOUNDED_LEADING_THE":
            require(terminal[1].startswith("The ") and terminal[1][4:].strip() == documented, "SOURCE_LEADING_THE_NOT_BOUNDED")
            alternate = terminal[2].strip()
            require(title_match(alternate, aliases)["matched"] or alternate.startswith("The ") and title_match(alternate[4:], aliases)["matched"], "SOURCE_ALTERNATE_COMPONENT_NOT_DOCUMENTED")
        else:
            raise ValueError("UNSUPPORTED_SOURCE_FINDING_TITLE_RULE")
    return {"finding": finding, "method": rule, "sourceReference": source_info, "rawReference": info,
            "verifiedDirectorCount": len(directors), "verifiedCastPersonIds": sorted(cast_ids)}


def classify(group, basics, akas, details, reader, scope_findings, source_findings):
    tmdb_ids = sorted({row["tmdb_id"] for row in group["members"] if row.get("tmdb_id")})
    imdb_ids = sorted({row["imdb_id"] for row in group["members"] if row.get("imdb_id")})
    reasons, notes = [], []
    if len(tmdb_ids) != 1 or len(imdb_ids) != 1:
        reasons.append("CONFLICTING_ID_PAIRS_REQUIRE_REVIEW")
    tmdb_id = tmdb_ids[0] if len(tmdb_ids) == 1 else None
    imdb_id = imdb_ids[0] if len(imdb_ids) == 1 else None
    basic, aka = basics.get(imdb_id, []), akas.get(imdb_id, [])
    raw_details = details.get(tmdb_id, [])
    if len(basic) != 1:
        reasons.append("IMDB_BASICS_ID_ABSENT_OR_NOT_UNIQUE")
    elif basic[0]["row"]["titleType"] not in INDIVIDUAL_TYPES:
        reasons.append("IMDB_TYPE_NOT_CONFIRMED_INDIVIDUAL_FILM:" + basic[0]["row"]["titleType"])
    if not raw_details:
        reasons.append("MISSING_HASH_VERIFIED_TMDB_MOVIE_DETAIL")
    for detail in raw_details:
        claims = {value for value in (detail["data"].get("imdb_id"), detail["data"].get("external_ids", {}).get("imdb_id")) if value}
        if claims != {imdb_id}:
            reasons.append("RAW_TMDB_IMDB_CROSS_ID_CONFLICT_OR_ABSENCE")
    aliases = provider_aliases(basic, aka, raw_details)
    member_assessments = []
    for member in group["members"]:
        title = member["canonical_title"]
        assessment = title_match(title, aliases)
        editions = [{"sourceLinkId": link["id"], "edition": link.get("edition"), "version": link.get("version"),
                     "sourceTitleLiteral": link["source_title"], "kind": "PRESERVED_SOURCE_LINK_METADATA",
                     "preserveAsSourceLinkEdition": True} for link in member["links"] if link.get("edition") or link.get("version")]
        edition = EDITION_END.fullmatch(title)
        if edition:
            label = edition[2] or edition[3]
            source_links = [link["id"] for link in member["links"] if re.search(re.escape(label), link["source_title"], flags=re.I)
                            or title_key(label) in {title_key(link.get("edition") or ""), title_key(link.get("version") or "")}]
            if source_links:
                unversioned = title_match(edition[1].strip(), aliases)
                if not assessment["matched"] and unversioned["matched"]:
                    assessment = unversioned
                    assessment["method"] = "DOCUMENTED_FULL_FILM_TITLE_WITH_SOURCE_LINK_EDITION"
                editions.append({"literal": label, "sourceLinkIds": source_links, "preserveAsSourceLinkEdition": True})
        valid_decisions = []
        for evidence in member["identityEvidence"]:
            decision = evidence["decision"]
            if sha(evidence["rawJson"].encode("utf-8")) != evidence["sha256"]:
                notes.append({"movieId": member["id"], "decisionEvidenceError": "RETAINED_DECISION_HASH_MISMATCH"})
                continue
            if not decision.get("status", "").startswith("VERIFIED_") or decision.get("tmdbId") != tmdb_id or decision.get("imdbId") != imdb_id or not decision.get("complete"):
                continue
            if not title_match(decision.get("title") or "", aliases)["matched"]:
                continue
            try:
                checked = [reader.read(ref)[0] for ref in decision.get("evidence", [])]
                valid_decisions.append({"table": evidence["table"], "runId": evidence["runId"], "sha256": evidence["sha256"], "verifiedSnapshots": checked})
            except (ValueError, OSError, KeyError, TypeError) as error:
                notes.append({"movieId": member["id"], "decisionEvidenceError": str(error)})
        if not assessment["matched"] and valid_decisions:
            assessment = {"matched": True, "method": "RETAINED_VERIFIED_IDENTITY_DECISION", "components": [title]}
        source_support = None
        if not assessment["matched"] and member["id"] in source_findings:
            try:
                source_support = source_identity_support(source_findings[member["id"]], member, tmdb_id, imdb_id, basic, aliases, reader)
                assessment = {"matched": True, "method": "LITERAL_MAIN_POST_IDENTITY_CORROBORATION", "components": [source_findings[member["id"]]["documentedTitleLiteral"]]}
            except (OSError, ValueError, KeyError, TypeError) as error:
                notes.append({"movieId": member["id"], "sourceFindingError": str(error)})
        if not assessment["matched"]:
            reasons.append("MEMBER_FULL_TITLE_NOT_DOCUMENTED:" + str(member["id"]))
        if len(set(re.findall(r"(?:18|19|20)\d{2}", member["release_label"]))) > 1 and member["id"] not in scope_findings:
            reasons.append("MULTI_YEAR_SOURCE_SCOPE_NEEDS_MAIN_POST_CHECK:" + str(member["id"]))
        member_assessments.append({"movieId": member["id"], "titleAssessment": assessment, "editionFacts": editions,
                                   "sourceIdentitySupport": source_support,
                                   "identityEvidence": valid_decisions,
                                   "documentedTitleSupport": {part: aliases.get(title_key(part), []) for part in assessment.get("components", [])}})
    provider_years = set()
    if basic and basic[0]["row"].get("startYear", "\\N") != "\\N":
        provider_years.add(int(basic[0]["row"]["startYear"]))
    for detail in raw_details:
        data = detail["data"]
        dates = [data.get("release_date", "")]
        dates += [entry.get("release_date", "") for country in data.get("release_dates", {}).get("results", []) for entry in country.get("release_dates", [])]
        provider_years.update(int(value[:4]) for value in dates if re.match(r"\d{4}", value))
    distinct_source_years = sorted({row["release_year"] for row in group["members"]})
    if len(distinct_source_years) > 1:
        notes.append({"sourceYears": distinct_source_years, "documentedProviderYears": sorted(provider_years),
                      "rule": "Different source/re-release years alone do not reject the same film; retain every literal year."})
    source_scopes = [scope_findings[row["id"]] for row in group["members"] if row["id"] in scope_findings]
    if source_scopes:
        reasons.append("SOURCE_MEMBER_HAS_MULTI_FILM_SCOPE_NOT_ONE_SHARED_FILM")
    decision = "NOT_SAME_FILM" if source_scopes else "REVIEW" if reasons else "MERGE"
    group["groupAnchorMovieId"] = group.pop("canonicalMovieId")
    references = {detail["reference"] for detail in raw_details}
    references.update(finding["reference"] for finding in source_scopes)
    for member in member_assessments:
        if member["sourceIdentitySupport"]:
            references.add(member["sourceIdentitySupport"]["sourceReference"]["reference"])
            references.add(member["sourceIdentitySupport"]["rawReference"]["reference"])
    references.update(str(PROJECT / "data/identity-20261123/imdb-datasets/title.basics.tsv.gz") + "#line=" + str(row["line"]) + ";rowSha256=" + row["rowSha256"] for row in basic)
    group.update({"tmdbIds": tmdb_ids, "imdbIds": imdb_ids, "decision": decision,
                  "evidenceRefs": sorted(references),
                  "memberIds": [row["id"] for row in group["members"]],
                  "canonicalId": min(row["id"] for row in group["members"]) if decision == "MERGE" else None,
                  "sourceScopeFindings": source_scopes,
                  "identityCorrectionProposals": [{"movieId": finding["movieId"], "currentTmdbId": tmdb_id,
                      "currentImdbId": imdb_id, "action": "CLEAR_UNSUPPORTED_SINGLE_FILM_IDS_PENDING_INDEPENDENT_REVIEW",
                      "reason": finding["reason"], "preserveAllNamesYearsLinksAndSources": True} for finding in source_scopes],
                  "reasons": sorted(set(reasons)), "notes": notes, "memberAssessments": member_assessments,
                  "imdbBasics": basic, "imdbAliases": aka,
                  "tmdbDetails": [{k: v for k, v in detail.items() if k != "data"} | {"identity": {key: detail["data"].get(key) for key in ("id", "title", "original_title", "original_language", "imdb_id", "release_date")},
                                   "external_ids": detail["data"].get("external_ids"), "release_dates": detail["data"].get("release_dates")} for detail in raw_details],
                  "sourceYearLiterals": [{"movieId": row["id"], "release_year": row["release_year"], "release_label": row["release_label"]} for row in group["members"]],
                  "linkCount": sum(len(row["links"]) for row in group["members"]),
                  "canonicalPolicy": "Lowest existing movie ID after confirming same individual film; retain every original name, year, link, edition and evidence reference."})
    for member in group["members"]:
        for evidence in member["identityEvidence"]:
            evidence.pop("decision", None)
    return group


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--database", type=Path, default=PROJECT.parent / "data/Club HD 2026.sqlite")
    parser.add_argument("--run-dir", type=Path, default=PROJECT / "data/catalog-deduplication-20261128")
    parser.add_argument("--fetch-missing", action="store_true")
    parser.add_argument("--token-file", type=Path, default=ROOT / "TMDB-token.txt")
    parser.add_argument("--output", type=Path)
    parser.add_argument("--reuse-dataset-report", type=Path)
    args = parser.parse_args()
    args.run_dir.mkdir(parents=True, exist_ok=True)
    output = args.output or args.run_dir / "group-review.json"
    require(not output.exists(), "GROUP_REVIEW_ALREADY_EXISTS")
    groups, ignored, source_stat = groups_from_database(args.database)
    tmdb_ids = {row["tmdb_id"] for group in groups for row in group["members"] if row.get("tmdb_id")}
    imdb_ids = {row["imdb_id"] for group in groups for row in group["members"] if re.fullmatch(r"tt[0-9]{7,}", row.get("imdb_id") or "")}
    folders = [PROJECT / "data/identity-20261123/cache", PROJECT / "data/identity-20261128-correction/cache",
               PROJECT / "data/catalog-consolidation-20261128/retained-title-sources", args.run_dir / "raw-sources"]
    details, cache_errors = cached_details(tmdb_ids, folders)
    print("Shared-identifier components:", len(groups), "; retained TMDB details:", len(details), flush=True)
    attempts = fetch_missing(tmdb_ids - details.keys(), args.token_file, args.run_dir / "raw-sources") if args.fetch_missing else []
    if attempts:
        new_details, new_errors = cached_details(tmdb_ids, [args.run_dir / "raw-sources"])
        for movie_id, snapshots in new_details.items():
            details[movie_id].extend(snapshots)
        cache_errors.extend(new_errors)
    reused = None
    if args.reuse_dataset_report:
        basics, akas, basics_manifest, akas_manifest, reused = reuse_datasets(args.reuse_dataset_report, imdb_ids)
    else:
        datasets = PROJECT / "data/identity-20261123/imdb-datasets"
        basics, basics_manifest = selected_dataset(datasets / "title.basics.tsv.gz", imdb_ids)
        print("Official IMDb basics IDs:", len(basics), flush=True)
        akas, akas_manifest = selected_dataset(datasets / "title.akas.tsv.gz", imdb_ids, True)
        print("Official IMDb AKA IDs:", len(akas), flush=True)
    reader = Evidence()
    scopes = {}
    source_files = []
    for scope_file in sorted(args.run_dir.glob("source-scope-findings*.json")):
        source_files.append({"reference": str(scope_file.resolve()), "sha256": file_sha(scope_file)})
        for finding in json.loads(scope_file.read_text(encoding="utf-8"))["records"]:
            info, metadata, body = reader.read(finding["reference"])
            require(info["sha256"] == finding["sha256"] and metadata["url"] == finding["postUrl"] and metadata["status"] == 200, "INVALID_SOURCE_SCOPE_SNAPSHOT")
            require(finding["scope"] in {"CONFIRMED_MULTI_FILM_POST", "CONFIRMED_COMBINED_FILM_EDITION"}, "UNSUPPORTED_SOURCE_SCOPE")
            scopes[finding["movieId"]] = finding
    source_findings_file = args.run_dir / "source-identity-findings.json"
    source_findings = {}
    if source_findings_file.exists():
        source_files.append({"reference": str(source_findings_file.resolve()), "sha256": file_sha(source_findings_file)})
        source_findings = {finding["movieId"]: finding for finding in json.loads(source_findings_file.read_text(encoding="utf-8"))["records"]}
    groups = [classify(group, basics, akas, details, reader, scopes, source_findings) for group in groups]
    after = args.database.stat()
    require((source_stat.st_size, source_stat.st_mtime_ns) == (after.st_size, after.st_mtime_ns), "DATABASE_CHANGED_DURING_REVIEW")
    database_hash = file_sha(args.database)
    require((after.st_size, after.st_mtime_ns) == (args.database.stat().st_size, args.database.stat().st_mtime_ns), "DATABASE_CHANGED_DURING_HASH")
    summary = collections.Counter(group["decision"] for group in groups)
    prepared_at = dt.datetime.now(dt.timezone.utc).isoformat()
    report = {"schemaVersion": 1, "createdAtUTC": prepared_at, "preparedAtUTC": prepared_at,
              "reviewStatus": "pending_independent_review", "applied": False, "database": str(args.database.resolve()),
              "databaseSha256": database_hash, "databaseBytes": after.st_size,
              "datasets": [basics_manifest, akas_manifest], "reusedDatasetReport": reused,
              "sourceFindingFiles": source_files, "groups": groups, "ignoredIdentifiers": ignored,
              "evidenceIndex": [{k: v for k, v in record.items() if k != "data"} for records in details.values() for record in records],
              "cacheErrors": cache_errors, "networkAttempts": attempts,
              "summary": {"groups": len(groups), "members": sum(len(group["members"]) for group in groups),
                          "decisions": dict(summary), "tmdbDetailsCovered": len(details), "imdbBasicsCovered": len(basics),
                          "imdbAliasesCovered": len(akas), "candidateRetiredRows": sum(len(group["members"])-1 for group in groups if group["decision"] == "MERGE")},
              "limits": ["MERGE is a proposal pending independent review, never a database mutation.",
                         "No fuzzy global matching; full documented names or retained verified identity evidence are required.",
                         "Source editions remain link attributes of the same film when full identity is corroborated.",
                         "Multiple-year post scope is held for main-post verification, not asserted to be a collection from years alone."]}
    payload = (json.dumps(report, ensure_ascii=False, indent=2) + "\n").encode("utf-8")
    with output.open("xb") as stream:
        stream.write(payload)
    with output.with_name(output.name + ".sha256").open("x", encoding="utf-8") as stream:
        stream.write(sha(payload) + "  " + output.name + "\n")
    print(compact({"report": str(output.resolve()), "sha256": sha(payload), "summary": report["summary"]}), flush=True)


if __name__ == "__main__":
    main()
