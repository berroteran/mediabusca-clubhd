"""Compatibility for archived audit schemas; active catalogs need no audit UDF."""
import hashlib
import gzip
import json
from functools import lru_cache
from pathlib import Path

from tools.python.common.paths import JAVA_CLASSIFIER

SCHEMA = JAVA_CLASSIFIER / 'enrichment/src/main/resources/evidence-storage.sql'
LEGACY_SCHEMA = SCHEMA.with_name('evidence-storage-v1.sql')


def register(connection):
    connection.create_function('evidence_digest', 1,
        lambda value: hashlib.sha256(value.encode('utf-8')).digest()[:8] if value is not None else None,
        deterministic=True)
    @lru_cache(maxsize=64)
    def snapshot(snapshot_id):
        require_source_audit(connection)
        row = connection.execute('SELECT sha256,payload_gzip FROM enrichment_snapshot WHERE id=?', (snapshot_id,)).fetchone()
        if row is None:
            raise ValueError('Missing source snapshot')
        raw = gzip.decompress(row[1])
        if hashlib.sha256(raw).hexdigest() != row[0]:
            raise ValueError('Source snapshot hash mismatch')
        return json.loads(raw)
    def source_json(snapshot_id, path):
        node = snapshot(snapshot_id)
        if path not in ('', '/'):
            if not path.startswith('/'):
                raise ValueError('Unsupported source path')
            for token in path[1:].split('/'):
                token = token.replace('~1', '/').replace('~0', '~')
                node = node[int(token)] if isinstance(node, list) else node[token]
        return json.dumps(node, ensure_ascii=False, separators=(',', ':'))
    connection.create_function('evidence_source_json', 2, source_json)


def statements(legacy=False):
    path = LEGACY_SCHEMA if legacy else SCHEMA
    return [part.strip() for part in path.read_text(encoding='utf-8').split('-- statement') if part.strip()]


def retains_literals(connection, schema='main'):
    return connection.execute(f"SELECT 1 FROM {schema}.sqlite_master WHERE type='table' AND name='enrichment_literal'").fetchone() is not None or connection.execute(f"SELECT 1 FROM {schema}.sqlite_master WHERE type='table' AND name='enrichment_evidence'").fetchone() is not None


def normalized(connection):
    return connection.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='enrichment_evidence_record'").fetchone() is not None


def evidence_table(connection):
    require_source_audit(connection)
    return 'enrichment_evidence_record' if normalized(connection) else 'enrichment_evidence'


class SourceAuditUnavailable(RuntimeError):
    pass


def has_source_audit(connection, schema='main'):
    return connection.execute(f"SELECT count(*) FROM {schema}.sqlite_master WHERE name IN ('enrichment_snapshot','enrichment_evidence')").fetchone()[0] == 2


def require_source_audit(connection):
    if not has_source_audit(connection):
        raise SourceAuditUnavailable('CAPTURED_SOURCES_REMOVED: source replay/audit is unavailable for this catalog')
