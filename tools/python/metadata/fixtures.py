"""SQLite fixtures for the metadata writer tests."""
from contextlib import closing
import sqlite3

from tools.python.catalog.catalog_work import initialize
from tools.python.common.paths import ROOT


def create_work_database(database):
    seed = database.with_name('interface-seed.sqlite')
    with closing(sqlite3.connect(seed)) as connection, connection:
        connection.executescript((ROOT / 'docs/SCHEMA_CURRENT.sql').read_text(encoding='utf-8'))
        connection.execute("ALTER TABLE movie_award ADD COLUMN event_key TEXT NOT NULL DEFAULT ''")
    with closing(sqlite3.connect(database)) as connection, connection:
        # These tests do not enqueue identities; they only need the empty auxiliary tables.
        for table in ('work_item', 'candidate', 'attempt'):
            connection.execute(f'CREATE TABLE {table} (id INTEGER PRIMARY KEY)')
    initialize(database, seed, seed)
