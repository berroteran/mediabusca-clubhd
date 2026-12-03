"""Compatibility entry point: export the existing database without creating another SQLite."""
import sys
sys.dont_write_bytecode = True
from tools.python.catalog.export_embedded_catalog import main

if __name__ == '__main__':
    main()
