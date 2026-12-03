"""Repository paths shared by the catalog tools."""
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
JAVA_CLASSIFIER = ROOT / 'tools/java/catalog-classifier'
LEGACY_CLASSIFIER = ROOT / 'catalog-classifier'
