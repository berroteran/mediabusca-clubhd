"""Read-only, streaming logical audit of the existing catalog tables."""
import argparse
import hashlib
import json
import pathlib
import sqlite3
import struct


def digest_table(db, table):
    name = '"' + table.replace('"', '""') + '"'
    digest = hashlib.sha256()
    count = 0
    try:
        rows = db.execute(f'SELECT * FROM {name} ORDER BY rowid')
    except sqlite3.OperationalError:
        rows = db.execute(f'SELECT * FROM {name} ORDER BY ' + ','.join(str(i + 1) for i in range(len(db.execute(f'PRAGMA table_info({name})').fetchall()))))
    for row in rows:
        digest.update(b'R')
        for value in row:
            if value is None:
                tag, data = b'N', b''
            elif isinstance(value, bytes):
                tag, data = b'B', value
            elif isinstance(value, int):
                tag, data = b'I', str(value).encode('ascii')
            elif isinstance(value, float):
                tag, data = b'F', struct.pack('>d', value)
            else:
                tag, data = b'T', value.encode('utf-8')
            digest.update(tag + struct.pack('>Q', len(data)))
            digest.update(data)
        count += 1
    return {'rows': count, 'sha256': digest.hexdigest()}


def audit(path, only=None):
    uri = 'file:' + str(path.resolve()).replace('\\', '/') + '?mode=ro'
    with sqlite3.connect(uri, uri=True, timeout=10) as db:
        tables = [r[0] for r in db.execute("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%' ORDER BY name")]
        if only is not None:
            tables = [name for name in tables if name in only]
        result = {}
        for name in tables:
            result[name] = digest_table(db, name)
            print(name, result[name]['rows'], flush=True)
        return result


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--db', required=True, type=pathlib.Path)
    parser.add_argument('--baseline', type=pathlib.Path)
    parser.add_argument('--allow', default='')
    parser.add_argument('--out', required=True, type=pathlib.Path)
    args = parser.parse_args()
    previous = json.loads(args.baseline.read_text(encoding='utf-8')) if args.baseline else None
    tables = audit(args.db, set(previous['tables']) if previous else None)
    allowed = set(filter(None, args.allow.split(',')))
    differences = {name: {'before': old, 'after': tables.get(name)} for name, old in previous['tables'].items() if name not in allowed and tables.get(name) != old} if previous else {}
    report = {'database': str(args.db.resolve()), 'tables': tables, 'allowedDifferences': sorted(allowed), 'unexpectedDifferences': differences, 'passed': not differences}
    args.out.write_text(json.dumps(report, indent=2), encoding='utf-8')
    assert not differences, 'Unexpected original-table changes; inspect audit report'


if __name__ == '__main__':
    main()
