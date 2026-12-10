/* Both presentations query the same shared, read-only SQLite export. */
(() => {
  const query = (...args) => window.MediaBuscaDatabase.query(...args);
  const collator = new Intl.Collator('es', {sensitivity: 'base', numeric: true});
  const genres = {Action:'Acción',Adventure:'Aventura',Animation:'Animación',Comedy:'Comedia',Crime:'Crimen',Documentary:'Documental',Family:'Familia',Fantasy:'Fantasía',History:'Historia',Horror:'Terror',Music:'Música',Mystery:'Misterio',Romance:'Romance','Science Fiction':'Ciencia ficción','TV Movie':'Película para TV',Thriller:'Suspenso',War:'Bélica'};
  const array = value => { if (!value) return []; return Array.isArray(value) ? value : JSON.parse(value); };
  const compact = value => value === '2160p / 4K' ? '4K' : value === 'SD (≤576p)' ? 'SD' : value?.replace(' (sin resolución)', '');
  const initial = name => /^[A-ZÑ]/.test(name?.[0]?.toLocaleUpperCase('es')) ? name[0].toLocaleUpperCase('es') : '#';
  const title = row => row.canonical_title + ' (' + row.release_label + ')';
  let base, cache = new Map(), generation = 0;
  const current = expected => { if(expected !== generation) throw new Error('La base cambió; consulta cancelada.'); };
  async function bootstrap() {
    if (base) return base;
    const expected = generation;
    const runtimeColumn = (await query("SELECT name FROM pragma_table_info('movie_metadata') WHERE name='runtime_minutes'")).length
      ? 'mm.runtime_minutes' : 'NULL';
    current(expected);
    const [rows, links, categories, assignments, actorRows] = await Promise.all([
      query(`SELECT m.id,m.canonical_title,m.release_label,m.release_year,m.imdb_id,m.tmdb_id,m.match_status,m.original_title,m.tmdb_rating,m.tmdb_rating_date,
        mm.original_language,mm.genres,mm.director_names,mm.writer_names,mm.director_credits,p.poster_url,
        ${runtimeColumn} runtime_minutes,
        (SELECT rating FROM imdb_rating_snapshot r WHERE r.movie_id=m.id ORDER BY snapshot_date DESC LIMIT 1) imdb_rating,
        EXISTS(SELECT 1 FROM jellyfin_catalog_match j WHERE j.movie_id=m.id) jellyfin_available
        FROM movie m LEFT JOIN movie_metadata mm ON mm.movie_id=m.id LEFT JOIN movie_presentation p ON p.movie_id=m.id`),
      query(`SELECT l.id,l.movie_id,l.link AS source_url,l.extracted_title,l.release_year,l.variant,l.quality,l.method,l.dual_audio,l.is_pack,l.is_corto,
        EXISTS(SELECT 1 FROM jellyfin_catalog_match j JOIN jellyfin_movie_quality q ON q.jellyfin_item_id=j.jellyfin_item_id
          WHERE j.movie_id=l.movie_id AND q.quality=l.quality) owned
        FROM links l WHERE l.movie_id IS NOT NULL ORDER BY l.id`),
      query('SELECT id,code,display_name FROM category ORDER BY sort_order,display_name'),
      query('SELECT DISTINCT category_id,movie_id FROM movie_category'),
      query(`SELECT c.tmdb_person_id id,MIN(c.person_name) name,p.profile_image_url FROM movie_cast c
        LEFT JOIN actor_profile p ON p.tmdb_person_id=c.tmdb_person_id GROUP BY c.tmdb_person_id`),
    ]);
    current(expected);
    const movies = Object.fromEntries(rows.map(row => [row.id, {id:row.id,title:title(row),canonicalTitle:row.canonical_title,year:row.release_year,releaseLabel:row.release_label,
      imdbId:row.imdb_id,tmdbId:row.tmdb_id,matchStatus:row.match_status,imdbRating:row.imdb_rating,originalLanguage:row.original_language,
      originalTitle:row.original_title,tmdbRating:row.tmdb_rating,tmdbRatingDate:row.tmdb_rating_date,
      directors:array(row.director_names),writers:array(row.writer_names),
      directorCredits:array(row.director_credits),runtimeMinutes:row.runtime_minutes,
      genres:array(row.genres).map(name=>genres[name]||name),posterUrl:row.poster_url,jellyfinAvailable:Boolean(row.jellyfin_available),isShort:false}]));
    const normalizedLinks = links.map(row => ({id:'l'+row.id,movieId:row.movie_id,url:row.source_url,
      sourceTitle:[row.extracted_title,row.release_year?'('+row.release_year+')':'',row.quality,row.method,row.variant,row.dual_audio?'Dual':''].filter(Boolean).join(' '),quality:compact(row.quality),storedQuality:row.quality,
      variant:row.variant,method:row.method,dualAudio:Boolean(row.dual_audio),isPack:Boolean(row.is_pack),isCorto:Boolean(row.is_corto),jellyfinAvailable:Boolean(row.owned)}));
    for (const link of normalizedLinks) {
      const movie=movies[link.movieId];
      if(!movie) continue;
      if(link.isCorto&&!link.isPack) movie.isShort=true;
    }
    const normalizedCategories = categories.filter(c=>c.code!=='OBRAS_CUMBRE_DE_SUS_DIRECTORES'&&c.code!=='ALL').map(c=>({
      code:c.code,name:c.display_name,movieIds:assignments.filter(a=>a.category_id===c.id).map(a=>a.movie_id)}));
    // A cut belongs to a publication, not to all the other releases of its movie.
    const cuts = new Set(normalizedLinks.filter(link=>/\b(?:director['’]?s?\s+cut|final\s+cut)\b/i.test(link.variant||'')).map(link=>link.movieId));
    const cutCategory=normalizedCategories.find(c=>c.code==='DIRECTORS_CUT');
    if(cutCategory) cutCategory.movieIds=[...cuts];
    const shortMovies=Object.values(movies).filter(movie=>movie.isShort).map(movie=>movie.id);
    const shortCategory=normalizedCategories.find(c=>c.code==='SHORT_FILMS');
    if(shortCategory) shortCategory.movieIds=shortMovies;
    else normalizedCategories.push({code:'SHORT_FILMS',name:'Cortometrajes',movieIds:shortMovies});
    normalizedCategories.sort((a,b)=>collator.compare(a.name,b.name));
    normalizedCategories.unshift({code:'ALL',name:'Todas',movieIds:rows.map(row=>row.id)});
    const actorLookup={},actorInitialCounts={};
    for(const actor of actorRows){const letter=initial(actor.name);actorLookup[actor.id]=letter;actorInitialCounts[letter]=(actorInitialCounts[letter]||0)+1;}
    base={movies,links:normalizedLinks,categories:normalizedCategories,actorLookup,actorInitialCounts};
    cache.set('actor-summary',actorRows);
    return base;
  }
  async function actors() {
    if(cache.has('all-actors')) return cache.get('all-actors');
    const expected=generation;
    await bootstrap();
    const credits=await query('SELECT movie_id,tmdb_person_id,character_name,cast_order FROM movie_cast ORDER BY cast_order,movie_id');
    current(expected);
    const byId=new Map(cache.get('actor-summary').map(row=>[row.id,{id:row.id,name:row.name,profileImageUrl:row.profile_image_url,movies:[]}]));
    for(const row of credits) byId.get(row.tmdb_person_id)?.movies.push({movieId:row.movie_id,character:row.character_name,castOrder:row.cast_order});
    const result=[...byId.values()].sort((a,b)=>collator.compare(a.name,b.name));cache.set('all-actors',result);return result;
  }
  function matchMovie(tmdbId,imdbId) {
    return Object.values(base.movies).filter(m=>m.matchStatus==='MATCHED'&&((tmdbId&&m.tmdbId===tmdbId)||(imdbId&&m.imdbId===imdbId))).sort((a,b)=>a.id-b.id)[0];
  }
  async function collections() {
    await bootstrap();
    const [sagas,members,editorial,selected,pending]=await Promise.all([
      query(`SELECT c.tmdb_collection_id id,MIN(c.collection_name) name,s.poster_url posterUrl
        FROM movie_collection c LEFT JOIN collection_snapshot s ON s.tmdb_collection_id=c.tmdb_collection_id GROUP BY c.tmdb_collection_id`),
      query('SELECT * FROM collection_member ORDER BY release_year,title'),
      query('SELECT * FROM editorial_collection ORDER BY display_name'),
      query('SELECT * FROM editorial_collection_member ORDER BY position'),
      query('SELECT * FROM editorial_pending_member ORDER BY position'),
    ]);
    const result=sagas.map(c=>({...c,sourceLabel:'TMDb',sourceUrl:'https://www.themoviedb.org/collection/'+c.id,
      members:members.filter(m=>m.tmdb_collection_id===c.id).map(m=>({title:m.title,year:m.release_year,movieId:matchMovie(m.tmdb_movie_id)?.id,tmdbId:m.tmdb_movie_id}))}));
    for(const c of editorial) {
      const selectionKind=c.selection_kind||(c.collection_key.startsWith('afi-')?'RANKED':'AWARD');
      const pendingValue=m=>({title:m.title,year:m.release_year,position:m.position,
        identityPending:true,identityReason:m.reason,memberSourceUrl:m.source_url});
      result.push({id:c.collection_key,key:c.collection_key,name:c.display_name,editorial:true,selectionKind,
      sourceLabel:c.source_label,sourceUrl:c.source_url,edition:c.edition,members:[
        ...selected.filter(m=>m.collection_key===c.collection_key).map(m=>({title:m.title,year:m.release_year,
          movieId:matchMovie(m.tmdb_id,m.imdb_id)?.id,tmdbId:m.tmdb_id,position:m.position,
          selectionYear:m.selection_year,selectionLabel:selectionKind==='CATALOG'?undefined:selectionKind==='RANKED'?'#'+m.position:String(m.selection_year),memberSourceUrl:m.source_url})),
        ...pending.filter(m=>m.collection_key===c.collection_key&&m.review_kind!=='FORMAT').map(pendingValue),
      ].sort((a,b)=>a.position-b.position),
      formatReview:pending.filter(m=>m.collection_key===c.collection_key&&m.review_kind==='FORMAT').map(pendingValue)});
    }
    return result.filter(collection => collection.members.length >= 2)
      .sort((a,b)=>collator.compare(a.name,b.name));
  }
  async function directors() {
    await bootstrap();
    const rows=await query(`SELECT mc.movie_id,mc.note,mm.director_names,p.profile_image_url
      FROM movie_category mc JOIN category c ON c.id=mc.category_id
      LEFT JOIN movie_metadata mm ON mm.movie_id=mc.movie_id LEFT JOIN director_profile p ON p.director_name=mc.note
      WHERE c.code='OBRAS_CUMBRE_DE_SUS_DIRECTORES'`);
    const groups=new Map();
    for(const row of rows){const name=row.note||array(row.director_names).join(' / ')||'Dirección sin identificar';
      if(!groups.has(name))groups.set(name,{director:name,profileImageUrl:row.profile_image_url,movieIds:[]});
      if(!groups.get(name).movieIds.includes(row.movie_id))groups.get(name).movieIds.push(row.movie_id);}
    return [...groups.values()].sort((a,b)=>collator.compare(a.director,b.director));
  }
  async function awardRows(bucket = null) {
    const columns = await query('PRAGMA table_info(movie_award)');
    const extras = columns.some(column => column.name === 'award_year')
      ? ', award_year year, ceremony, recipients_json recipients, source_name source, source_url url'
      : '';
    const filter = bucket == null ? '' : ' WHERE movie_id % 32 = ?';
    return query('SELECT movie_id, awarding_body body, award_name name, result' + extras + ' FROM movie_award' + filter,
      bucket == null ? [] : [bucket]);
  }
  async function movieDetails(bucket) {
    await bootstrap();
    const [rows,cast,awards,videos]=await Promise.all([
      query('SELECT * FROM movie_presentation WHERE movie_id % 32 = ?',[bucket]),
      query(`SELECT c.movie_id,c.tmdb_person_id actorId,c.person_name name,c.character_name character,c.cast_order castOrder,p.profile_image_url profileImageUrl
        FROM movie_cast c LEFT JOIN actor_profile p ON p.tmdb_person_id=c.tmdb_person_id WHERE c.movie_id % 32 = ? ORDER BY c.cast_order`,[bucket]),
      awardRows(bucket),
      query(`SELECT movie_id,video_key FROM movie_video WHERE movie_id % 32 = ? AND provider='YouTube'
        ORDER BY official DESC,CASE video_type WHEN 'Trailer' THEN 0 ELSE 1 END,CASE language_code WHEN 'es' THEN 0 ELSE 1 END,published_at DESC`,[bucket]),
    ]);
    const details={};
    for(const m of Object.values(base.movies).filter(m=>m.id%32===bucket)){
      const row=rows.find(r=>r.movie_id===m.id)||{};
      details[m.id]={overview:row.overview,overviewLanguage:row.overview_language,
        trailerYouTubeKey:videos.find(v=>v.movie_id===m.id)?.video_key,
        links:base.links.filter(l=>l.movieId===m.id),cast:cast.filter(c=>c.movie_id===m.id),awards:awards.filter(a=>a.movie_id===m.id)};
    }
    return {movies:details};
  }
  async function chunk(name) {
    if(cache.has(name)) return cache.get(name);
    const expected=generation;
    let result;
    if(name==='bootstrap')result=await bootstrap();
    else if(name==='manifest')result={movieChunkCount:32};
    else if(name==='collections')result=await collections();
    else if(name==='packs')result=await query(`SELECT id,link AS url,extracted_title AS title,quality,method
      FROM links WHERE is_pack=1 ORDER BY id`);
    else if(name==='directors')result=await directors();
    else if(name.startsWith('actors-'))result={actors:(await actors()).filter(a=>initial(a.name)===name.slice(7))};
    else if(/^movies-\d+$/.test(name))result=await movieDetails(Number(name.slice(7)));
    else throw new Error('Consulta desconocida: '+name);
    current(expected);cache.set(name,result);return result;
  }
  async function legacyCategories() {
    const b=await bootstrap();
    const legacyLink=l=>({...b.movies[l.movieId],url:l.url,sourceTitle:l.sourceTitle,
      linkQuality:l.storedQuality,qualities:l.storedQuality?[l.storedQuality]:[],variant:l.variant,method:l.method,dualAudio:l.dualAudio,
      isPack:l.isPack,isCorto:l.isCorto,jellyfinAvailable:l.jellyfinAvailable});
    const links=b.links.map(legacyLink);
    // Presentation fields are queried once, never stored as another catalog snapshot.
    const [presentations,videos,awards]=await Promise.all([
      query('SELECT movie_id,overview,overview_language FROM movie_presentation'),
      query(`SELECT movie_id,video_key FROM movie_video WHERE provider='YouTube'
        ORDER BY official DESC,CASE video_type WHEN 'Trailer' THEN 0 ELSE 1 END,CASE language_code WHEN 'es' THEN 0 ELSE 1 END,published_at DESC`),
      awardRows(),
    ]);
    const presentationById=new Map(presentations.map(p=>[p.movie_id,p]));
    const videoById=new Map();for(const v of videos)if(!videoById.has(v.movie_id))videoById.set(v.movie_id,v.video_key);
    const awardsById=new Map();for(const a of awards){if(!awardsById.has(a.movie_id))awardsById.set(a.movie_id,[]);awardsById.get(a.movie_id).push(a);}
    for(const l of links){const p=presentationById.get(l.id);if(p){l.overview=p.overview;l.overviewLanguage=p.overview_language;}
      l.trailerYouTubeKey=videoById.get(l.id);l.awards=awardsById.get(l.id)||[];}
    const categories=b.categories.map(c=>({...c,movies:links.filter(l=>c.movieIds.includes(l.id))}));
    const cut=categories.find(c=>c.code==='DIRECTORS_CUT');if(cut)cut.movies=cut.movies.filter(l=>/\b(?:director['’]?s?\s+cut|final\s+cut)\b/i.test(l.variant||''));
    const shorts=categories.find(c=>c.code==='SHORT_FILMS');if(shorts)shorts.movies=shorts.movies.filter(l=>l.isCorto&&!l.isPack);
    const actorGroups=(await actors()).map(a=>({...a,movies:a.movies.map(c=>({id:c.movieId,character:c.character,castOrder:c.castOrder}))}));
    categories.push({code:'ACTORS',name:'Actores',movies:[],actorGroups,
      castMovieCount:new Set(actorGroups.flatMap(a=>a.movies.map(m=>m.id))).size,catalogMovieCount:Object.keys(b.movies).length});
    categories.push({code:'OBRAS_CUMBRE_DE_SUS_DIRECTORES',name:'Obras cumbre de sus directores',
      directorGroups:(await chunk('directors')).map(d=>({...d,movies:links.filter(l=>d.movieIds.includes(l.id))}))});
    categories.push({code:'COLLECTIONS',name:'Colecciones',collections:(await chunk('collections')).map(c=>({...c,
      movies:c.members.map(m=>{
        const variants=m.movieId?links.filter(l=>l.id===m.movieId).sort((a,b)=>Number(b.jellyfinAvailable)-Number(a.jellyfinAvailable)||a.url.localeCompare(b.url)):[];
        const available=variants[0];
        return {...available,...m,title:available?available.title:m.title+(m.year?' ('+m.year+')':''),missing:!available,
          ...(c.selectionKind==='CATALOG'&&variants.length?{links:variants}:{})};
      }),formatReview:(c.formatReview||[]).map(m=>({...m,title:m.title+(m.year?' ('+m.year+')':'')}))}))});
    return categories.sort((a,b)=>a.code==='ALL'?-1:b.code==='ALL'?1:collator.compare(a.name,b.name));
  }
  window.MediaBuscaCatalog={bootstrap,chunk,legacyCategories,reset(){++generation;base=null;cache=new Map();}};
})();
