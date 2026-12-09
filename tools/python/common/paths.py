"""Repository paths shared by the catalog tools."""
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
PROJECT_NAME = 'Catalogo Club-HD'
INTERFACE_DATABASE = ROOT / 'data/Club-HD 2026.sqlite'
LEGACY_INTERFACE_DATABASE = ROOT / 'data/Club HD 2026.sqlite'
JAVA_CLASSIFIER = ROOT / 'tools/java/catalog-classifier'
LEGACY_CLASSIFIER = ROOT / 'catalog-classifier'
