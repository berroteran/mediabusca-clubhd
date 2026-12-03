"""Prepare and export the one existing catalog; never create a database or schema."""
import sys
sys.dont_write_bytecode = True
import sqlite3
from tools.python.common.single_database import DATABASE, validate_schema
from tools.python.catalog.export_embedded_catalog import main as export_catalog

def main():
    if not DATABASE.is_file():
        raise SystemExit(f'Base inexistente: {DATABASE}')
    connection = sqlite3.connect(DATABASE.as_uri()+'?mode=rw', uri=True, timeout=15)
    try:
        validate_schema(connection)
        result = connection.execute('PRAGMA wal_checkpoint(TRUNCATE)').fetchone()
        if result[0] != 0:
            raise SystemExit('Otro proceso mantiene abierta la base; ciérralo y vuelve a intentar.')
        if connection.execute('PRAGMA journal_mode=DELETE').fetchone()[0] != 'delete':
            raise SystemExit('No se pudo cerrar WAL.')
    finally:
        connection.close()
    export_catalog()

if __name__ == '__main__':
    main()
