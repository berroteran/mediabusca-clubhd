"""Prevent maintenance utilities from writing to browser catalog files."""
from pathlib import Path

from tools.python.common.paths import ROOT

INTERFACE_DATABASE = ROOT / 'data/Club HD 2026.sqlite'
EMBEDDED_CATALOG = ROOT / 'shared/catalog-embedded.js'


def require_work_target(path):
    """Resolve the destination and reject aliases of either published file."""
    target = Path(path).resolve()
    for original in (INTERFACE_DATABASE, EMBEDDED_CATALOG):
        protected = original.resolve()
        if target == protected or (target.exists() and protected.exists() and target.samefile(protected)):
            raise ValueError('La proyección web solo se cambia con el publicador. Usa una copia de trabajo.')
    return target
