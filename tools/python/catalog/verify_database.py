"""Read-only checks of the single existing catalog; writes no report or tables."""
import sys
sys.dont_write_bytecode = True
import hashlib
import json
import sqlite3
from tools.python.common.single_database import DATABASE, FIELDS, validate_schema

def main():
    connection = sqlite3.connect(DATABASE.as_uri()+'?mode=ro', uri=True)
    try:
        validate_schema(connection)
        quick = connection.execute('PRAGMA quick_check').fetchone()[0]
        foreign = connection.execute('PRAGMA foreign_key_check').fetchall()
        counts = {table: connection.execute('SELECT count(*) FROM "'+table+'"').fetchone()[0] for table in FIELDS}
        owned = connection.execute('SELECT count(*) FROM links l WHERE EXISTS(SELECT 1 FROM jellyfin_catalog_match j JOIN jellyfin_movie_quality q ON q.jellyfin_item_id=j.jellyfin_item_id WHERE j.movie_id=l.movie_id AND q.quality=l.quality)').fetchone()[0]
        print(json.dumps(dict(database=str(DATABASE),bytes=DATABASE.stat().st_size,sha256=hashlib.sha256(DATABASE.read_bytes()).hexdigest(),tables=len(counts),rows=counts,ownedLinks=owned,quickCheck=quick,foreignKeyErrors=len(foreign)),indent=2))
        if quick != 'ok' or foreign:
            raise SystemExit('La base requiere revisión.')
    finally:
        connection.close()

if __name__ == '__main__':
    main()
