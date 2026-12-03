"""Readable before/after report for the reviewed film deduplication run."""
import argparse
import html
import json
from pathlib import Path
import sqlite3


def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--run',required=True,type=Path);p.add_argument('--db',required=True,type=Path)
    args=p.parse_args();run=args.run;plan=json.loads((run/'group-review-v2.json').read_text(encoding='utf-8'))
    esc=lambda value:html.escape(str(value))
    rows=[];exceptions=[]
    notes={2312:'Duología: el enlace reúne dos películas y no equivale a la primera entrega.',2406:'Trilogía: el enlace reúne tres películas y no equivale a la primera entrega.',607:'Edición conjunta de Part One y Part Two; no equivale a Part Two por separado.'}
    with sqlite3.connect(args.db.resolve().as_uri()+'?mode=ro',uri=True) as c:
        c.row_factory=sqlite3.Row
        for group in plan['groups']:
            if group['decision']!='MERGE':
                detail=next((text for identity,text in notes.items() if identity in group['memberIds']),'Obras distintas: no se fusionaron.')
                names='<br>'.join(esc(m['canonical_title'])+' ('+esc(m['release_label'])+')' for m in group['members'])
                exceptions.append('<tr><td>'+esc(', '.join(map(str,group['memberIds'])))+'</td><td>'+names+'</td><td>'+esc(detail)+'</td></tr>')
                continue
            canonical=group['canonicalId'];film=c.execute('SELECT * FROM movie WHERE id=?',(canonical,)).fetchone()
            names='<ul>'+''.join('<li>'+esc(m['canonical_title'])+' ('+esc(m['release_label'])+') · ID '+esc(m['id'])+'</li>' for m in group['members'])+'</ul>'
            sources=list(c.execute('SELECT source_url,source_title FROM source_link WHERE movie_id=? ORDER BY id',(canonical,)))
            links='<details><summary>'+str(len(sources))+' enlaces conservados</summary><ul>'+''.join('<li><a href="'+esc(s['source_url'])+'">'+esc(s['source_title'])+'</a></li>' for s in sources)+'</ul></details>'
            identities='<a href="https://www.imdb.com/title/'+esc(film['imdb_id'])+'/">'+esc(film['imdb_id'])+'</a><br><a href="https://www.themoviedb.org/movie/'+esc(film['tmdb_id'])+'">TMDB '+esc(film['tmdb_id'])+'</a>'
            extra='<p>2003 verificado; 1995 se conserva como error publicado en la fuente.</p>' if canonical==5548 else ''
            rows.append((film['canonical_title'].casefold(),'<tr><td><strong>'+esc(film['canonical_title'])+'</strong><br>'+esc(film['release_year'])+' · ID '+esc(canonical)+extra+'</td><td>'+names+'</td><td>'+identities+'</td><td>'+links+'</td></tr>'))
        total=c.execute('SELECT count(*) FROM movie').fetchone()[0];links=c.execute('SELECT count(*) FROM source_link').fetchone()[0]
    body='''<!doctype html><html lang="es"><meta charset="utf-8"><meta name="viewport" content="width=device-width"><title>Unificación de películas</title><style>body{font:16px system-ui,sans-serif;color:#17212c;background:#f5f7fa;margin:0;padding:28px}main{max-width:1400px;margin:auto}h1{margin-top:0}table{width:100%;border-collapse:collapse;background:white;margin:20px 0}th,td{padding:12px;border:1px solid #dce1e8;text-align:left;vertical-align:top}th{background:#e8eef6}ul{padding-left:20px;margin:0}li{margin-bottom:7px}a{color:#124f8b;overflow-wrap:anywhere}summary{cursor:pointer}p{line-height:1.5}.scroll{overflow:auto}.metrics{font-size:18px;background:#fff;padding:16px;border-radius:10px}small{color:#435163}</style><main>'''
    body+='<h1>Unificación de películas</h1><p class="metrics">138 grupos unificados · 147 registros absorbidos · '+str(total)+' registros activos · '+str(links)+' enlaces conservados.</p>'
    body+='<p>Un registro principal por película confirmada. Los nombres anteriores permanecen como variantes; los enlaces conservan sus títulos, calidad, idiomas, versión y edición. Los IDs y claves retirados resuelven al registro principal. La historia original y las versiones de evidencia permanecen archivadas.</p>'
    body+='<p><a href="final-summary.json">Informe y conteos</a> · <a href="group-review-v2.json">Evidencia de identificación</a> · <a href="independent-final-review.json">Revisión independiente</a></p><div class="scroll"><table><thead><tr><th>Registro principal</th><th>Nombres y registros anteriores</th><th>Identificadores</th><th>Enlaces y versiones</th></tr></thead><tbody>'
    body+=''.join(row for _,row in sorted(rows))+'</tbody></table></div><h2>Tres grupos excluidos</h2><p>Estos registros no representan la misma obra individual. Sus asignaciones de identificadores individuales requieren corrección; se conservaron sin fusionarlos en esta operación.</p><table><thead><tr><th>Registros</th><th>Nombres de origen</th><th>Motivo</th></tr></thead><tbody>'+''.join(exceptions)+'</tbody></table><small>Fuentes de identificación: IMDb (datasets oficiales), TMDB y los primeros mensajes públicos de Club-HD. Los nombres y años publicados se conservan con su procedencia.</small></main></html>'
    (run/'resultado-unificacion.html').write_text(body,encoding='utf-8')
    print('READABLE_REPORT_READY',flush=True)


if __name__=='__main__':main()
