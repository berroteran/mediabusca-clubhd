"""Prepare checked positives from audited identity evidence, never from MATCHED."""
import argparse
import json
from pathlib import Path
import re
from urllib.parse import urlsplit
from tools.python.collections import consolidate_collection_catalog as db
from tools.python.identity.prepare_consolidated_identities import Evidence,evidence_references


def reviewed(folder):
    final=json.loads((folder/'independent-final-review.json').read_text(encoding='utf-8'))
    db.require(final.get('passed') is True or final.get('status')=='PASSED',('Historical run was not independently approved',str(folder)))
    return {'reference':str((folder/'independent-final-review.json').resolve()),'sha256':db.sha(folder/'independent-final-review.json')}


def main():
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--run',required=True,type=Path)
    a=p.parse_args();run=a.run;data=run.parent
    source=data/'catalog-consolidation-20261128';dedup=data/'catalog-deduplication-20261128'
    source_review=reviewed(source);dedup_review=reviewed(dedup)
    prior=json.loads((source/'plan.json').read_text(encoding='utf-8'))
    groups=json.loads((dedup/'group-review-v2.json').read_text(encoding='utf-8'))
    historical_gate=json.loads((dedup/'independent-copy-gate.json').read_text(encoding='utf-8'))
    historical_postimage=dedup/'pilot.db'
    db.require(db.sha(historical_postimage)==historical_gate['copySha256'],'Changed independently reviewed historical postimage')
    identity_fields=('canonical_title','normalized_title','release_year','release_label','normalized_key','english_title','international_title','original_title','imdb_id','tmdb_id','matched_title','match_status')
    with db.connect(historical_postimage,True) as historical:
        reviewed_identities={r['id']:{key:r[key] for key in identity_fields} for r in historical.execute('SELECT * FROM movie')}
    db.require(db.sha(source/'plan.json')==json.loads((source/'independent-copy-gate.json').read_text(encoding='utf-8'))['planSha256'],'Changed historical identity plan')
    db.require(db.sha(dedup/'group-review-v2.json')==json.loads((dedup/'independent-copy-gate.json').read_text(encoding='utf-8'))['planSha256'],'Changed duplicate identity plan')
    evidence=Evidence();positives={};excluded={607,2312,2406};skipped=[]
    with db.connect(run/'before.db',True) as con:
        movies={r['id']:dict(r) for r in con.execute('SELECT * FROM movie')}
        redirects={r['record_id']:r['movie_id'] for r in con.execute('SELECT record_id,movie_id FROM movie_record_identity')}
        def detail(references,tmdb_id,imdb_id):
            selected=[]
            for ref in dict.fromkeys(references):
                if ref.startswith('imdb-dataset:') or not Path(ref).exists():continue
                meta=json.loads(Path(ref).read_text(encoding='utf-8'))
                url=urlsplit(meta.get('url',''))
                if url.hostname!='api.themoviedb.org' or url.path!=f'/3/movie/{tmdb_id}':continue
                info,metadata,body=evidence.read(ref)
                db.require(metadata['status']==200 and not metadata.get('error'),'Invalid historical movie detail')
                raw=json.loads(body)
                db.require(raw.get('id')==tmdb_id,'Historical movie ID mismatch')
                ids={x for x in (raw.get('imdb_id'),raw.get('external_ids',{}).get('imdb_id')) if x}
                db.require(ids=={imdb_id},('Historical IMDb/TMDB pair missing or contradictory',tmdb_id,imdb_id))
                years={raw.get('release_date','')[:4]}
                for region in raw.get('release_dates',{}).get('results',[]):
                    years.update(x.get('release_date','')[:4] for x in region.get('release_dates',[]))
                selected.append({'reference':ref,'sha256':info['sha256'],'url':info['url'],'capturedAt':info.get('capturedAt'),'documentedReleaseYears':sorted(y for y in years if y.isdigit())})
            db.require(selected,('No retained raw movie detail for positive',tmdb_id))
            return selected
        for decision in prior['decisions']:
            d=json.loads(decision['json']);old=d['movieId'];current=redirects.get(old)
            if current not in movies or current in excluded:continue
            row=movies[current]
            if d['status'] not in ('VERIFIED_BY_ID','VERIFIED_BY_METADATA','VERIFIED_BY_REVIEW','IDENTIFIED_IMDB_ONLY'):continue
            if row['tmdb_id']!=d.get('tmdbId') or (row['imdb_id'] or '').strip()!=(d.get('imdbId') or '').strip():
                skipped.append({'movieId':current,'reason':'CURRENT_IDS_DIFFER_FROM_HISTORICAL_PROOF'});continue
            db.require(db.sha(source/'plan.json')==json.loads((source/'independent-copy-gate.json').read_text(encoding='utf-8'))['planSha256'],'Historical plan changed during preparation')
            db.require(__import__('hashlib').sha256(decision['json'].encode()).hexdigest()==decision['sha256'],'Historical signed decision changed')
            db.require(con.execute('SELECT 1 FROM catalog_resolution_evidence WHERE movie_id=? AND decision_sha256=? AND evidence_json=?',(old,decision['sha256'],decision['json'])).fetchone(),'Signed decision not retained in catalog')
            proof={'kind':'AUDITED_IDENTITY_DECISION','sourceReview':source_review,'sourcePlanReference':str((source/'plan.json').resolve()),'sourcePlanSha256':db.sha(source/'plan.json'),'sourceRecordId':old,'decisionSha256':decision['sha256'],'decisionStatus':d['status'],'decisionRule':d['rule'],'currentCatalogYear':row['release_year'],'historicallyResolvedWorkYear':d.get('resolvedReleaseYear'),'historicalReasons':d.get('reasons',[]),'currentIds':{'imdb':row['imdb_id'],'tmdb':row['tmdb_id']}}
            if row['tmdb_id'] is not None:
                proof['snapshots']=detail(evidence_references(d),row['tmdb_id'],row['imdb_id'])
            else:
                raw=[x for x in d.get('imdbRows',[]) if x['id']==row['imdb_id']]
                unique={(x['id'],x['type'],x['year'],x.get('primaryTitle'),x.get('originalTitle')) for x in raw}
                db.require(d['status']=='IDENTIFIED_IMDB_ONLY' and len(unique)==1 and raw[0]['type'] in ('movie','tvMovie','short','video'),'Unproved IMDb-only work')
                db.require(raw[0]['year']==d['resolvedReleaseYear'],'IMDb-only year disagreement without proof')
                proof['officialImdb']=raw[0]
                proof['officialImdbQueryObservations']=raw
                proof['notCompleteProviders']='IMDb positively verified; TMDB remains missing and queued.'
            if row['release_year']!=d.get('resolvedReleaseYear'):
                proof['yearContext']='Published/catalog year and verified work year differ. Historical body/release-context evidence and explicit disagreement reasons are retained; no numeric equality or invented re-release is claimed.'
            positives[current]={'movieId':current,'imdbId':row['imdb_id'],'tmdbId':row['tmdb_id'],'rule':'BACKFILL_AUDITED_IDENTITY_DECISION','evidence':proof}
        for group in groups['groups']:
            if group['decision']!='MERGE':continue
            current=group['canonicalId'];row=movies[current]
            db.require(current not in excluded and group['tmdbIds']==[row['tmdb_id']] and group['imdbIds']==[row['imdb_id']],'Duplicate proof does not cover current IDs')
            proof={'kind':'AUDITED_SAME_FILM_GROUP','sourceReview':dedup_review,'sourcePlanReference':str((dedup/'group-review-v2.json').resolve()),'sourcePlanSha256':db.sha(dedup/'group-review-v2.json'),'groupId':group['groupId'],'memberIds':group['memberIds'],'currentCatalogYear':row['release_year'],'publishedSourceYears':group['sourceYearLiterals'],'officialImdbBasics':group['imdbBasics'],'memberAssessments':group['memberAssessments'],'snapshots':detail([x['reference'] for x in group['tmdbDetails']],row['tmdb_id'],row['imdb_id']),'notes':group.get('notes',[])}
            if current==5548:
                proof['verifiedYearCorrection']={'reference':str((dedup/'year-exception-5548-v2.json').resolve()),'sha256':db.sha(dedup/'year-exception-5548-v2.json'),'currentYear':2003,'publishedErroneousYearRetained':1995}
            positives[current]={'movieId':current,'imdbId':row['imdb_id'],'tmdbId':row['tmdb_id'],'rule':'BACKFILL_AUDITED_SAME_FILM_GROUP','evidence':proof}
    for movie_id,positive in positives.items():
        current_identity={key:movies[movie_id][key] for key in identity_fields}
        db.require(current_identity==reviewed_identities[movie_id],('Current identity differs from independently reviewed historical postimage',movie_id))
        positive['identityFields']=current_identity
        positive['evidence']['identityBinding']={'reference':str(historical_postimage.resolve()),'sha256':historical_gate['copySha256'],'movieId':movie_id,'fields':current_identity,'rule':'All twelve current identity fields exactly equal the independently reviewed historical postimage; numeric source/resolved year disagreements remain documented.'}
    result={'version':2,'positives':[positives[k] for k in sorted(positives)],'positiveCount':len(positives),'defaultUncheckedCount':len(movies)-len(positives),'excludedKnownConflicts':sorted(excluded),'skipped':skipped,'rule':'No positive inferred from presence of IDs, MATCHED or successful HTTP; positive evidence must cover every present current ID for the same individual work.'}
    path=run/'backfill-plan.json'
    with path.open('x',encoding='utf-8') as f:json.dump(result,f,ensure_ascii=False,indent=2)
    print(json.dumps({k:v for k,v in result.items() if k!='positives'}),flush=True)


if __name__=='__main__':main()
