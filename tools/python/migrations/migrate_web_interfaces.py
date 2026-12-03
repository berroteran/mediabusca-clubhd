"""Extract existing interfaces, preserving their original snapshots in a backup."""
import argparse
import json
import pathlib

import re
import shutil
from tools.python.common.paths import ROOT


def main():
    parser=argparse.ArgumentParser()
    parser.add_argument('--backup',required=True,type=pathlib.Path)
    args=parser.parse_args()
    root=ROOT
    backup=args.backup.resolve()
    if not backup.is_relative_to((root.parents[1]/'private-backups').resolve()) or not (backup/'project-before').is_dir():
        raise ValueError('Expected an existing backup outside the project')
    classic=(root/'v1/personal/MediaBusca-Personal.html').read_text(encoding='utf-8')
    scripts=re.findall(r'<script[^>]*>(.*?)</script>',classic,re.S)
    if len(scripts)!=2 or not scripts[0].startswith('const categories='):raise ValueError('Unreviewed V1 layout')
    start=len('const categories=')
    _,end=json.JSONDecoder().raw_decode(scripts[0][start:])
    code=scripts[0][start+end:].lstrip(';')+'\n'+scripts[1]
    (root/'v1/app.js').write_text('window.startCatalogV1 = function(categories) {\n'+code+'\n};\n',encoding='utf-8')
    (root/'v1/styles.css').write_text('\n'.join(re.findall(r'<style[^>]*>(.*?)</style>',classic,re.S)),encoding='utf-8')
    template=re.search(r'<body>(.*?)<script>',classic,re.S).group(1).replace('MediaBusca ClubHD · Personal','MediaBusca ClubHD · V1')
    bar='''<section class="database-bar" aria-label="Base de datos"><button type="button" id="open-database">Abrir base de datos</button>
    <button type="button" id="refresh-database">Actualizar lectura</button><a href="../VERSION/index.html">OTHER</a>
    <span id="database-status" role="status" aria-live="polite">Selecciona data/Club HD 2026.sqlite para consultar el catálogo.</span></section>'''
    common='\n'.join('<script src="../shared/'+f+'" defer></script>' for f in ['vendor/sqlite-runtime.js','sqlite-worker.js','database.js','catalog-data.js'])
    html='''<!doctype html><html lang="es"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
    <title>MediaBusca ClubHD · V1</title><link rel="stylesheet" href="styles.css"><link rel="stylesheet" href="../shared/database.css">
    COMMON<script src="app.js" defer></script><script src="../shared/launcher.js" defer></script></head><body data-version="v1">BAR
    <p class="database-help">Abre la misma base en ambas versiones. Después de actualizarla con el proceso independiente, pulsa Actualizar lectura.</p>
    <template id="classic-template">TEMPLATE</template><div id="classic-view"></div></body></html>'''
    (root/'v1/index.html').write_text(html.replace('COMMON',common).replace('BAR',bar.replace('VERSION','v2').replace('OTHER','Abrir V2')).replace('TEMPLATE',template),encoding='utf-8')
    app=(root/'v2/assets/app.js').read_text(encoding='utf-8')
    if not app.startswith('(() => {') or not app.rstrip().endswith('})();'):raise ValueError('Unreviewed V2 layout')
    app=app.replace('(() => {','window.startCatalogV2 = function() {',1)
    app=app.rstrip()[:-5]+"  return () => window.removeEventListener('hashchange', render);\n};\n"
    (root/'v2/assets/app.js').write_text(app,encoding='utf-8')
    modern='''<!doctype html><html lang="es"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
    <title>MediaBusca ClubHD · V2</title><link rel="stylesheet" href="assets/styles.css"><link rel="stylesheet" href="assets/overrides.css"><link rel="stylesheet" href="../shared/database.css">
    COMMON<script src="assets/app.js" defer></script><script src="../shared/launcher.js" defer></script></head><body data-version="v2">BAR
    <header class="site-header"><a class="brand" href="#/catalogo">MediaBusca Club HD</a><p>Catálogo local de películas · V2</p></header>
    <nav id="navigation" aria-label="Secciones"></nav><main id="app" tabindex="-1"></main></body></html>'''
    (root/'v2/index.html').write_text(modern.replace('COMMON',common).replace('BAR',bar.replace('VERSION','v1').replace('OTHER','Abrir V1')),encoding='utf-8')
    archive=backup/'retired-web-snapshots'
    for relative in ['v1/catalog','v1/personal','v1/assets','v1/sample-data','v1/scripts','v1/docs','v1/README.md','v1/MediaBusca-ClubHD.html','v2/data']:
        source=(root/relative).resolve();target=(archive/relative).resolve()
        if not source.is_relative_to(root) or not target.is_relative_to(backup):raise ValueError('Move escaped approved paths')
        if source.exists():target.parent.mkdir(parents=True,exist_ok=True);shutil.move(str(source),str(target))
    source=(root/'v1/private').resolve();target=(root/'private').resolve()
    if source.exists():
        if not source.is_relative_to(root) or not target.is_relative_to(root):raise ValueError('Private path escaped project')
        shutil.move(str(source),str(target))
    (root/'v1/MediaBusca-ClubHD.html').write_text('<!doctype html><meta charset="utf-8"><meta http-equiv="refresh" content="0;url=index.html"><a href="index.html">Abrir V1</a>\n',encoding='utf-8')
    print('Interfaces converted; original snapshots preserved in',archive)

if __name__ == '__main__':
    raise SystemExit('Herramienta histórica retirada. Use Actualizar-Datos.bat y python -m tools.python.catalog.export_embedded_catalog; no se cambiará el esquema.')
