package com.clubhd.catalog.service;

import com.clubhd.catalog.domain.CatalogMovie;
import com.clubhd.catalog.infrastructure.SqliteCatalogRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.type.TypeReference;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.text.Collator;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.HashMap;
import java.util.Comparator;
import java.util.Set;
import java.util.stream.Collectors;

public final class HtmlExporter {
    private final ObjectMapper objectMapper = new ObjectMapper();
    private Map<Long, List<SqliteCatalogRepository.AwardExport>> awardsByMovie = Map.of();
    public void export(Path output, SqliteCatalogRepository repository) throws IOException, SQLException {
        export(output, repository, null);
    }
    public void export(Path output, SqliteCatalogRepository repository, Path baseline) throws IOException, SQLException {
        export(output, repository, baseline, null);
    }
    public void export(Path output, SqliteCatalogRepository repository, Path baseline, Integer reconcileCollection)
            throws IOException, SQLException {
        if (reconcileCollection != null) {
            if (baseline == null || reconcileCollection <= 0)
                throw new IllegalArgumentException("--reconcile-collection requiere --baseline y un ID TMDb positivo");
            reconcileCollection(output, repository, baseline, reconcileCollection);
            return;
        }
        List<Map<String, Object>> previous = baseline == null ? null : readBaseline(baseline);
        Map<String, Boolean> availability = new HashMap<>();
        if (previous != null) {
            Map<String, Object> all = previous.stream().filter(value -> "ALL".equals(value.get("code"))).findFirst().orElseThrow();
            @SuppressWarnings("unchecked") var originals = (List<Map<String, Object>>) all.get("movies");
            for (var movie : originals) availability.put((String) movie.get("url"), Boolean.TRUE.equals(movie.get("jellyfinAvailable")));
        }
        awardsByMovie = repository.awardsByMovie();
        List<Map<String, Object>> categories = new ArrayList<>();
        List<CatalogMovie> allMovies = repository.movies();
        categories.add(category("ALL", "Todas", allMovies));
        List<Map<String, Object>> filters = new ArrayList<>();
        filters.add(actorCategory(repository.actorGroups(), allMovies.stream().map(CatalogMovie::id).distinct().count()));
        Map<String, Object> collectionsCategory = collectionCategory("COLLECTIONS", "Colecciones", repository.collectionsWithMovies());
        List<Map<String, Object>> editorial = editorialCollectionValues(repository, allMovies, availability);
        collectionValues(collectionsCategory).addAll(editorial);
        filters.add(collectionsCategory);
        for (SqliteCatalogRepository.CategoryExport category : repository.categoriesWithMovies()) {
            filters.add(category.code().equals("OBRAS_CUMBRE_DE_SUS_DIRECTORES")
                    ? directorCategory(category.code(), category.displayName(), repository.directorGroupsForCategory(category.code()), repository)
                    : category.code().equals("DIRECTORS_CUT")
                    ? category(category.code(), category.displayName(), repository.directorCutMovies())
                    : category(category.code(), category.displayName(), category.movies()));
        }
        Collator spanishCollator = Collator.getInstance(Locale.forLanguageTag("es"));
        spanishCollator.setStrength(Collator.PRIMARY);
        filters.sort((left, right) -> spanishCollator.compare(left.get("name"), right.get("name")));
        categories.addAll(filters);
        if (previous != null) categories = preserveBaseline(categories, previous, editorial);
        String json = objectMapper.writeValueAsString(categories).replace("</", "<\\/");
        String html = """
                <!doctype html><html lang="es"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
                <!-- Autor: Omar Berroterán Silva | GitHub: https://github.com/berroteran -->
                <meta name="author" content="Omar Berroterán Silva"><link rel="author" href="https://github.com/berroteran">
                <title>Clasificación de películas</title><style>
                :root{color-scheme:dark;--bg:#101114;--surface:#1a1c20;--surface-raised:#20232a;--text:#f0f1f3;--muted:#b8bdc6;--accent:#f4b942;--border:#343840}*{box-sizing:border-box}body{margin:0;background:var(--bg);color:var(--text);font:16px/1.45 system-ui,sans-serif}.container{width:min(140rem,calc(100%% - 4rem));margin:auto}header{padding:1.25rem 0 .85rem}h1{margin:0;font-size:1.35rem}nav{position:sticky;top:0;background:var(--bg);border-block:1px solid var(--border)}[role=tablist]{display:flex;flex-wrap:wrap;align-items:center;gap:.4rem;padding:.55rem 0}.filter-bar{display:flex;align-items:center;gap:.5rem;color:var(--muted);font-size:.9rem;white-space:nowrap}.language-select,[role=tab],.collection-button,.back-button,.sort-button{border:1px solid var(--border);border-radius:.35rem;padding:.32rem .58rem;color:var(--text);background:var(--surface);cursor:pointer;font:inherit}.language-select{min-width:14rem;cursor:pointer}[role=tab][aria-selected=true],.sort-button[aria-pressed=true]{color:#181300;background:var(--accent);border-color:var(--accent);font-weight:650}:focus-visible{outline:3px solid #75caff;outline-offset:2px}main{padding:1.1rem 0 2rem}h2{margin:0 0 .7rem;font-size:1.05rem}h3{margin:0;font-size:1rem;color:var(--text)}.sort-options{display:flex;align-items:center;flex-wrap:wrap;gap:.4rem;margin:-.15rem 0 .8rem}.sort-label{color:var(--muted);font-size:.9rem}.movie-list{columns:3 17rem;column-gap:2rem;margin:0;padding-left:1.25rem}.movie-list li{break-inside:avoid;margin:0 0 .28rem}.movie-list a,.director-movie a{color:var(--text);text-decoration-color:#727884;text-underline-offset:.15em}.movie-list a:hover,.director-movie a:hover{color:var(--accent)}.director-grid{display:grid;grid-template-columns:repeat(auto-fill,minmax(16rem,1fr));gap:.9rem}.director-card{min-height:14rem;padding:1rem;border:1px solid var(--border);border-radius:.65rem;background:var(--surface)}.director-card-header{display:flex;align-items:center;gap:.75rem;margin-bottom:.85rem}.director-photo,.director-placeholder{width:4rem;height:4rem;flex:0 0 4rem;border-radius:50%%;border:1px solid var(--border);object-fit:cover;background:var(--surface-raised)}.director-placeholder{display:grid;place-items:center;color:var(--accent);font-weight:700}.director-card-meta{margin:.12rem 0 0;color:var(--muted);font-size:.85rem}.director-movies{display:grid;gap:.5rem}.director-movie{display:flex;align-items:baseline;justify-content:space-between;gap:.7rem}.imdb-rating{flex:0 0 auto;color:var(--accent);font-size:.82rem;font-variant-numeric:tabular-nums;white-space:nowrap}.imdb-rating::before{content:'IMDb ';color:var(--muted)}.collection-list{display:grid;grid-template-columns:repeat(auto-fill,minmax(17rem,1fr));gap:.65rem;list-style:none;margin:0;padding:0}.collection-list li{margin:0}.collection-button{display:block;min-height:4.25rem;padding:.7rem .8rem;text-align:left;width:100%%}.collection-button:hover{border-color:var(--accent);color:var(--accent)}.back-button{margin:0 0 .8rem}@media(max-width:44rem){.container{width:min(100%% - 1.25rem,140rem)}.movie-list{columns:1}.collection-list,.director-grid{grid-template-columns:1fr}.filter-bar{align-items:flex-start;flex-direction:column}.language-select{width:100%%}}</style></head>
                <body><header class="container"><h1>Clasificación de películas</h1></header><nav><div class="container"><div id="tabs" role="tablist" aria-label="Categorías"><label class="filter-bar" for="language-filter">Idioma del enlace<select id="language-filter" class="language-select"></select></label><label class="filter-bar" for="quality-filter">Calidad / resolución<select id="quality-filter" class="language-select"></select></label><label class="filter-bar" for="genre-filter">Género<select id="genre-filter" class="language-select"></select></label><label class="filter-bar" for="imdb-rating-filter">Rating IMDb<select id="imdb-rating-filter" class="language-select"></select></label><label class="filter-bar" for="jellyfin-filter">Jellyfin<select id="jellyfin-filter" class="language-select"></select></label></div></div></nav><main class="container"><section id="panel" role="tabpanel"></section></main>
                <script>const categories=%s;const tabs=document.getElementById('tabs'),panel=document.getElementById('panel'),countFormatter=new Intl.NumberFormat('en-US'),titleCollator=new Intl.Collator('es',{sensitivity:'base',numeric:true,ignorePunctuation:true});function movieList(movies){const list=document.createElement('ul');list.className='movie-list';for(const movie of movies){const li=document.createElement('li'),a=document.createElement('a');a.href=movie.url;a.target='_blank';a.rel='noopener noreferrer';a.textContent=movie.title;a.title=movie.sourceTitle;li.append(a);list.append(li)}return list}function renderMovies(name,movies,back,controls){const h=document.createElement('h2');h.textContent=name+' ('+countFormatter.format(movies.length)+' películas)';const nodes=[h];if(controls)nodes.push(controls);if(back){const b=document.createElement('button');b.type='button';b.className='back-button';b.textContent='← Colecciones';b.addEventListener('click',back);nodes.push(b)}nodes.push(movieList(movies));panel.replaceChildren(...nodes)}function releaseYear(movie){const match=movie.title.match(/\\((\\d{4})(?:-\\d{4})?\\)$/);return match?Number(match[1]):0}function renderAll(category,order){const movies=[...category.movies].sort((left,right)=>order==='year'?releaseYear(right)-releaseYear(left)||titleCollator.compare(left.title,right.title):titleCollator.compare(left.title,right.title));const controls=document.createElement('div');controls.className='sort-options';controls.setAttribute('aria-label','Orden de Todas');const label=document.createElement('span');label.className='sort-label';label.textContent='Ordenar por:';controls.append(label);for(const [key,text] of [['alphabetical','Alfabético'],['year','Año']]){const button=document.createElement('button');button.type='button';button.className='sort-button';button.textContent=text;button.setAttribute('aria-pressed',String(key===order));button.addEventListener('click',()=>renderAll(category,key));controls.append(button)}renderMovies(category.name,movies,null,controls)}function initials(name){return name.split(/\\s+/).map(word=>word[0]).join('').slice(0,2).toUpperCase()}function renderDirectorGroups(category){const h=document.createElement('h2');const total=category.directorGroups.reduce((sum,group)=>sum+group.movies.length,0);h.textContent=category.name+' ('+countFormatter.format(total)+' películas)';const groups=document.createElement('div');groups.className='director-grid';for(const group of category.directorGroups){const card=document.createElement('article'),header=document.createElement('div'),identity=document.createElement('div'),heading=document.createElement('h3'),meta=document.createElement('p'),movies=document.createElement('div');card.className='director-card';header.className='director-card-header';identity.className='director-card-identity';heading.textContent=group.director;meta.className='director-card-meta';meta.textContent=countFormatter.format(group.movies.length)+' película'+(group.movies.length===1?'':'s');if(group.profileImageUrl){const image=document.createElement('img');image.className='director-photo';image.src=group.profileImageUrl;image.alt='Retrato de '+group.director;image.loading='lazy';image.addEventListener('error',()=>{const fallback=document.createElement('div');fallback.className='director-placeholder';fallback.textContent=initials(group.director);image.replaceWith(fallback)});header.append(image)}else{const fallback=document.createElement('div');fallback.className='director-placeholder';fallback.textContent=initials(group.director);fallback.setAttribute('aria-label','Sin retrato disponible');header.append(fallback)}identity.append(heading,meta);header.append(identity);movies.className='director-movies';for(const movie of group.movies){const row=document.createElement('div'),link=document.createElement('a');row.className='director-movie';link.href=movie.url;link.target='_blank';link.rel='noopener noreferrer';link.textContent=movie.title;link.title=movie.sourceTitle;row.append(link);if(typeof movie.imdbRating==='number'){const rating=document.createElement('span');rating.className='imdb-rating';rating.textContent=movie.imdbRating.toFixed(1);rating.title='Puntuación IMDb';row.append(rating)}movies.append(row)}card.append(header,movies);groups.append(card)}panel.replaceChildren(h,groups)}function collectionButton(collection,back){const li=document.createElement('li'),b=document.createElement('button');b.type='button';b.className='collection-button';b.textContent=collection.name+' ('+countFormatter.format(collection.movies.length)+' películas)';b.addEventListener('click',()=>renderMovies(collection.name,collection.movies,back));li.append(b);return li}function renderSingleCollections(category,singleCollections){const h=document.createElement('h2');h.textContent='Colecciones de 1 película ('+countFormatter.format(singleCollections.length)+')';const b=document.createElement('button');b.type='button';b.className='back-button';b.textContent='← Colecciones';b.addEventListener('click',()=>renderCollections(category));const list=document.createElement('ul');list.className='collection-list';for(const collection of singleCollections)list.append(collectionButton(collection,()=>renderSingleCollections(category,singleCollections)));panel.replaceChildren(h,b,list)}function renderCollections(category){const multiple=category.collections.filter(c=>c.movies.length>1),single=category.collections.filter(c=>c.movies.length===1);const h=document.createElement('h2');h.textContent=category.name+' ('+countFormatter.format(category.collections.length)+' colecciones)';const list=document.createElement('ul');list.className='collection-list';for(const collection of multiple)list.append(collectionButton(collection,()=>renderCollections(category)));if(single.length){const li=document.createElement('li'),b=document.createElement('button');b.type='button';b.className='collection-button';b.textContent='Colecciones de 1 película ('+countFormatter.format(single.length)+')';b.addEventListener('click',()=>renderSingleCollections(category,single));li.append(b);list.append(li)}panel.replaceChildren(h,list)}function render(i){const c=categories[i];tabs.querySelectorAll('[role=tab]').forEach(b=>b.setAttribute('aria-selected',String(Number(b.dataset.i)===i)));if(c.code==='ALL')renderAll(c,'alphabetical');else if(c.collections)renderCollections(c);else if(c.directorGroups)renderDirectorGroups(c);else renderMovies(c.name,c.movies)}categories.forEach((c,i)=>{const b=document.createElement('button');b.type='button';b.role='tab';b.dataset.i=i;b.textContent=c.name;b.addEventListener('click',()=>render(i));tabs.append(b)});render(0);</script></body></html>
                """.formatted(json);
        String languageFilterScript = """
                <style>
                :root{--all-bg:#35280d;--all-border:#8b691d;--all-text:#ffe8ae;--all-active:#f1b943;--category-bg:#172330;--category-border:#3d5a73;--category-text:#dbeafa;--category-active:#2e6f9f;--sort-bg:#132826;--sort-border:#35625d;--sort-text:#d6f1ed;--sort-active:#27756d}[role=tab][data-code="ALL"]{background:var(--all-bg);border-color:var(--all-border);color:var(--all-text)}[role=tab][data-code="ALL"][aria-selected=true]{background:var(--all-active);border-color:#ffd46d;color:#241807}[role=tab]:not([data-code="ALL"]){background:var(--category-bg);border-color:var(--category-border);color:var(--category-text)}[role=tab]:not([data-code="ALL"])[aria-selected=true]{background:var(--category-active);border-color:#64a6d7;color:#fff}.sort-control-group{display:flex;align-items:center;gap:.4rem;flex-wrap:nowrap;overflow-x:auto;margin:-.15rem 0 .8rem;padding-bottom:.2rem}.sort-inline{display:flex;align-items:center;gap:.4rem;flex:0 0 auto;flex-wrap:nowrap;white-space:nowrap}.sort-control-group .sort-button{padding:.28rem .45rem}.sort-button{background:var(--sort-bg);border-color:var(--sort-border);color:var(--sort-text)}.sort-button[aria-pressed=true]{background:var(--sort-active);border-color:#56a79c;color:#fff}.sort-button.sort-direction-button{background:#202246;border-color:#565b9e;color:#e5e7ff}.sort-button.sort-direction-button[aria-pressed=true]{background:#5b60be;border-color:#9298ff;color:#fff}
                .collection-button{display:flex;align-items:center;gap:.8rem;min-height:11.3rem}.collection-poster,.collection-poster-placeholder{width:106px;height:167px;flex:0 0 106px;border-radius:.3rem;object-fit:cover;background:var(--surface-raised);border:1px solid var(--border)}.collection-poster-placeholder{display:grid;place-items:center;color:var(--muted);font-size:.8rem;text-align:center;padding:.4rem}.collection-button-details{display:grid;gap:.25rem;text-align:left}.collection-year{color:var(--muted);font-size:.85rem}.collection-format-review{margin-top:1rem;padding:.65rem;border:1px solid var(--border);border-radius:.35rem;color:var(--muted);font-size:.84rem}.collection-format-review summary{cursor:pointer}.collection-format-review a{color:var(--text)}.collection-pending-note{color:var(--muted);font-size:.84rem;margin:.2rem 0 .8rem}.collection-section-title{margin:1rem 0 .7rem;font-size:.95rem}.collection-title{font-size:.92rem;font-weight:650;line-height:1.4}.collection-source{display:inline-block;align-self:flex-start;border:1px solid var(--border);border-radius:.25rem;padding:.12rem .38rem;color:var(--muted);font-size:.72rem;font-weight:400;line-height:1.4}.collection-source a{color:inherit;text-underline-offset:.15em}.collection-detail-source{display:block;width:max-content;max-width:100%;margin:0 0 .8rem}.catalog-variants{display:grid;gap:.2rem;margin:.2rem 0 .5rem}.catalog-variant{font-size:.8rem}.catalog-source-link{display:inline-block;margin-left:.45rem;font-size:.72rem}.selection-label{display:inline-block;min-width:2.8rem;margin-right:.35rem;color:var(--muted);font-size:.78rem;font-variant-numeric:tabular-nums}.missing-movie{color:#8d929c}.missing-tag{margin-left:.45rem;padding:.08rem .32rem;border:1px solid #555b66;border-radius:.25rem;color:#aeb4bd;font-size:.72em;text-transform:uppercase;white-space:nowrap}.quality-badge,.jellyfin-badge{display:inline-block;margin-left:.38rem;padding:.02rem .28rem;border:1px solid #4a5160;border-radius:.22rem;color:#b9d7ff;font-size:.64rem;font-weight:700;line-height:1.35;vertical-align:middle;white-space:nowrap}.jellyfin-badge{border-color:#2e8d65;color:#83e6b7;background:#123425}.cast-coverage{margin:-.3rem 0 .85rem;color:var(--muted);font-size:.88rem}.actor-list{columns:3 17rem;column-gap:2rem;list-style:none;margin:0;padding:0}.actor-list li{break-inside:avoid;margin:0 0 .38rem}.actor-button{width:100%%;display:flex;justify-content:space-between;gap:.55rem;text-align:left}.actor-count,.actor-character{color:var(--muted);font-size:.9rem;white-space:nowrap}.actor-movie-list{display:grid;grid-template-columns:minmax(0,1fr);gap:1rem;list-style:none;margin:0;padding:0}.actor-movie{display:grid;grid-template-columns:128px minmax(0,1fr) minmax(0,1fr);gap:1.1rem;width:100%%;padding:1rem;border:1px solid var(--border);border-radius:.6rem;background:var(--surface)}.actor-movie-poster,.actor-movie-poster-placeholder{width:128px;height:201px;border-radius:.3rem;object-fit:cover;border:1px solid var(--border);background:var(--surface-raised)}.actor-movie-poster-placeholder{display:grid;place-items:center;color:var(--muted);font-size:.78rem;text-align:center;padding:.4rem}.actor-movie-content,.actor-cast-panel{min-width:0}.actor-movie-title{font-size:1.18rem;font-weight:750}.actor-overview{margin:.55rem 0;color:var(--muted);font-size:1rem;line-height:1.55}.actor-overview-language{color:var(--muted);font-size:.84rem}.actor-links,.actor-cast{display:flex;flex-wrap:wrap;gap:.45rem;margin-top:.7rem}.actor-link,.actor-cast-button,.actor-cast-more{border:1px solid #4a5160;border-radius:.3rem;padding:.28rem .5rem;color:#c8dcff;background:transparent;font:inherit;font-size:.9rem;text-decoration:none;cursor:pointer}.club-hd-link{background:#3a2a08;border-color:#b58220;color:#ffe3a3;font-weight:700}.club-hd-link:hover{background:#57400b;border-color:#f4b942;color:#fff3cd}.actor-link:hover,.actor-cast-button:hover,.actor-cast-more:hover{border-color:var(--accent);color:var(--accent)}.actor-cast-panel{border-left:1px solid var(--border);padding-left:1.1rem}.actor-cast-label{color:var(--muted);font-size:.92rem;font-weight:700;margin:.1rem 0 .45rem}.actor-cast-label:not(:first-child){margin-top:.9rem}.actor-cast-button{font-size:.92rem;line-height:1.25;text-align:left}.actor-cast-more{margin-top:.65rem;background:var(--surface-raised)}.actor-awards{margin-top:.9rem;padding-top:.75rem;border-top:1px solid var(--border)}.actor-awards-list{display:grid;gap:.35rem;margin:0;padding:0;list-style:none}.actor-award{color:#f7d98d;font-size:.92rem}.actor-award-result{color:var(--muted)}@media(max-width:72rem){.actor-movie{grid-template-columns:128px minmax(0,1fr)}.actor-cast-panel{grid-column:1/-1;border-left:0;border-top:1px solid var(--border);padding:.9rem 0 0}}@media(max-width:44rem){.actor-list{columns:1}.actor-movie{grid-template-columns:1fr}.actor-movie-poster,.actor-movie-poster-placeholder{justify-self:center}.actor-cast-panel{grid-column:auto}}
                .actor-movie{grid-template-columns:192px minmax(0,1fr) minmax(0,1fr)}
                .actor-movie-poster,.actor-movie-poster-placeholder{width:192px;height:301px}
                .actor-genres{margin-top:.9rem;padding-top:.75rem;border-top:1px solid var(--border)}
                .actor-genre-list{display:flex;flex-wrap:wrap;gap:.4rem;margin:.45rem 0 0;padding:0;list-style:none}
                .actor-genre{padding:.18rem .48rem;border:1px solid #485468;border-radius:.8rem;color:#cddcff;background:#182230;font-size:.86rem}
                .actor-primary-cast{display:grid;grid-template-columns:repeat(auto-fill,minmax(8.25rem,1fr));gap:.55rem}
                .actor-principal-card{display:grid;grid-template-columns:4rem minmax(0,1fr);align-items:center;gap:.5rem;min-height:4.5rem;padding:.35rem;text-align:left}
                .actor-photo,.actor-photo-placeholder{width:4rem;height:4rem;border-radius:50%%;object-fit:cover;border:1px solid var(--border);background:var(--surface-raised)}
                .actor-photo-placeholder{display:grid;place-items:center;color:var(--accent);font-weight:700;font-size:.82rem}
                .actor-principal-name{line-height:1.2}
                @media(max-width:72rem){.actor-movie{grid-template-columns:192px minmax(0,1fr)}}
                @media(max-width:44rem){.actor-movie{grid-template-columns:1fr}}
                </style>
                <script>
                (() => {
                  const languageSelect = document.getElementById('language-filter');
                  const qualitySelect = document.getElementById('quality-filter');
                  const genreSelect = document.getElementById('genre-filter');
                  const imdbRatingSelect = document.getElementById('imdb-rating-filter');
                  const jellyfinSelect = document.getElementById('jellyfin-filter');
                  tabs.append(languageSelect.parentElement, qualitySelect.parentElement, genreSelect.parentElement, imdbRatingSelect.parentElement, jellyfinSelect.parentElement);
                  tabs.querySelectorAll('[role=tab]').forEach(button => button.dataset.code = categories[Number(button.dataset.i)].code);
                  const allCategory = categories.find(category => category.code === 'ALL');
                  const movieIndex = new Map();
                  for (const link of allCategory.movies) {
                    let movie = movieIndex.get(link.id);
                    if (!movie) { movie = {...link, links: []}; movieIndex.set(link.id, movie); }
                    movie.links.push(link);
                  }
                  const actorCategory = categories.find(category => category.code === 'ACTORS');
                  const actorById = new Map((actorCategory?.actorGroups || []).map(actor => [actor.id, actor]));
                  const castByMovie = new Map();
                  for (const actor of actorCategory?.actorGroups || []) for (const credit of actor.movies) {
                    const cast = castByMovie.get(credit.id) || [];
                     cast.push({id: actor.id, name: actor.name, count: actor.movies.length, profileImageUrl: actor.profileImageUrl || '', character: credit.character || '', castOrder: credit.castOrder || 0});
                    castByMovie.set(credit.id, cast);
                  }
                  const unknownLanguage = '__no_link_language__';
                  const unknownQuality = '__unknown_quality__';
                  const unknownGenre = '__unknown_genre__';
                  let selectedLanguage = '';
                  let selectedQuality = '';
                  let selectedGenre = '';
                  let selectedImdbRating = '';
                  let selectedJellyfin = '';
                  let selectedInitial = '';
                  let activeIndex = 0;
                  const linkLanguages = [...new Set(allCategory.movies.flatMap(movie => movie.linkLanguages || []))]
                    .sort((left, right) => left.localeCompare(right, 'es'));
                  const option = (value, text) => { const node = document.createElement('option'); node.value = value; node.textContent = text; return node; };
                  languageSelect.append(option('', 'Todos los idiomas declarados (' + countFormatter.format(allCategory.movies.length) + ')'));
                  linkLanguages.forEach(language => languageSelect.append(option(language, language + ' (' + countFormatter.format(allCategory.movies.filter(movie => (movie.linkLanguages || []).includes(language)).length) + ')')));
                  if (allCategory.movies.some(movie => !movie.linkLanguages || !movie.linkLanguages.length)) languageSelect.append(option(unknownLanguage, 'Sin idioma declarado'));
                  const qualityOrder = ['2160p / 4K', '2K', '1440p', '1080p', '1080i', '720p', 'SD (≤576p)', 'DVD'];
                  const qualities = [...new Set(allCategory.movies.flatMap(movie => movie.qualities || []))]
                    .sort((left, right) => { const leftOrder = qualityOrder.indexOf(left), rightOrder = qualityOrder.indexOf(right); return (leftOrder < 0 ? qualityOrder.length : leftOrder) - (rightOrder < 0 ? qualityOrder.length : rightOrder) || left.localeCompare(right, 'es'); });
                  qualitySelect.append(option('', 'Todas las calidades (' + countFormatter.format(allCategory.movies.length) + ')'));
                  qualities.forEach(quality => qualitySelect.append(option(quality, quality + ' (' + countFormatter.format(allCategory.movies.filter(movie => (movie.qualities || []).includes(quality)).length) + ')')));
                  if (allCategory.movies.some(movie => !movie.qualities || !movie.qualities.length)) qualitySelect.append(option(unknownQuality, 'Sin calidad identificada'));
                  const genres = [...new Set(allCategory.movies.flatMap(movie => movie.genres || []))].sort((left, right) => left.localeCompare(right, 'es'));
                  genreSelect.append(option('', 'Todos los géneros (' + countFormatter.format(allCategory.movies.length) + ')'));
                  genres.forEach(genre => genreSelect.append(option(genre, genre + ' (' + countFormatter.format(allCategory.movies.filter(movie => (movie.genres || []).includes(genre)).length) + ')')));
                  if (allCategory.movies.some(movie => !movie.genres || !movie.genres.length)) genreSelect.append(option(unknownGenre, 'Sin género identificado'));
                  const imdbRatedMovies = allCategory.movies.filter(movie => typeof movie.imdbRating === 'number');
                  imdbRatingSelect.append(option('', 'Todas las puntuaciones IMDb (' + countFormatter.format(imdbRatedMovies.length) + ')'));
                  for (let rating = 1; rating <= 10; rating++) {
                    const lowerBound = rating === 1 ? 0 : rating;
                    const upperBound = rating === 10 ? 10 : rating + 0.9;
                    const matchesRange = movie => movie.imdbRating >= lowerBound && (rating === 10 ? movie.imdbRating <= 10 : movie.imdbRating < rating + 1);
                    imdbRatingSelect.append(option(String(rating), 'IMDb ' + lowerBound.toFixed(1) + '–' + upperBound.toFixed(1) + ' (' + countFormatter.format(imdbRatedMovies.filter(matchesRange).length) + ')'));
                  }
                  const jellyfinAvailableMovies = allCategory.movies.filter(movie => movie.jellyfinAvailable);
                  jellyfinSelect.append(option('', 'Todas (' + countFormatter.format(allCategory.movies.length) + ')'));
                  jellyfinSelect.append(option('available', 'Tengo esta resolución (' + countFormatter.format(jellyfinAvailableMovies.length) + ')'));
                  jellyfinSelect.append(option('missing', 'Sin coincidencia de resolución (' + countFormatter.format(allCategory.movies.length - jellyfinAvailableMovies.length) + ')'));
                  const matchesLanguage = movie => !selectedLanguage || (selectedLanguage === unknownLanguage ? !movie.linkLanguages || !movie.linkLanguages.length : (movie.linkLanguages || []).includes(selectedLanguage));
                  const matchesQuality = movie => !selectedQuality || (selectedQuality === unknownQuality ? !movie.qualities || !movie.qualities.length : (movie.qualities || []).includes(selectedQuality));
                  const matchesGenre = movie => !selectedGenre || (selectedGenre === unknownGenre ? !movie.genres || !movie.genres.length : (movie.genres || []).includes(selectedGenre));
                  const matchesImdbRating = movie => {
                    if (!selectedImdbRating) return true;
                    if (typeof movie.imdbRating !== 'number') return false;
                    const rating = Number(selectedImdbRating);
                    return rating === 1 ? movie.imdbRating >= 0 && movie.imdbRating < 2 : rating === 10 ? movie.imdbRating >= 10 && movie.imdbRating <= 10 : movie.imdbRating >= rating && movie.imdbRating < rating + 1;
                  };
                  const matchesJellyfin = movie => !selectedJellyfin || (selectedJellyfin === 'available' ? movie.jellyfinAvailable : !movie.jellyfinAvailable);
                  const titleInitialForLanguage = title => {
                    const normalized = title.trim().toLocaleUpperCase('es').replaceAll('Ñ', '§').normalize('NFD').replace(/\\p{M}/gu, '').replaceAll('§', 'Ñ').replace(/^[^0-9A-ZÑ]+/, '');
                    return /^[A-ZÑ]/.test(normalized) ? normalized.charAt(0) : '#';
                  };
                  const matchesInitial = movie => !selectedInitial || titleInitialForLanguage(movie.title) === selectedInitial;
                  const matchesFilters = movie => matchesLanguage(movie) && matchesQuality(movie) && matchesGenre(movie) && matchesImdbRating(movie) && matchesJellyfin(movie) && matchesInitial(movie);
                  const filtered = movies => movies.filter(movie => movie.links && movie.links.length ? movie.links.some(matchesFilters) : matchesFilters(movie));
                  const movieListForLanguage = movies => {
                    const list = document.createElement('ul'); list.className = 'movie-list';
                    for (const movie of filtered(movies)) {
                      const item = document.createElement('li');
                      if (movie.selectionLabel) { const selection = document.createElement('span'); selection.className = 'selection-label'; selection.textContent = movie.selectionLabel; selection.title = movie.selectionLabel.startsWith('#') ? 'Puesto en la selección' : 'Año del premio'; item.append(selection); }
                      if (movie.missing) { const title = document.createElement('span'), tag = document.createElement('span'); title.className = 'missing-movie'; title.textContent = movie.title; tag.className = 'missing-tag'; tag.textContent = movie.identityPending ? 'Por identificar' : 'Falta'; if (movie.identityPending) tag.title = 'Identidad pendiente de confirmar; todavía no se puede comprobar su presencia en el catálogo'; item.append(title, tag); if (movie.identityPending && movie.memberSourceUrl) { const reference = document.createElement('a'); reference.className = 'catalog-source-link'; reference.href = movie.memberSourceUrl; reference.target = '_blank'; reference.rel = 'noopener noreferrer'; reference.textContent = 'Ficha Mosfilm'; item.append(reference); } }
                      else if (movie.links && movie.links.length) {
                        const title = document.createElement('span'), variants = document.createElement('span'); title.textContent = movie.title; variants.className = 'catalog-variants'; item.append(title);
                        for (const variant of movie.links.filter(matchesFilters)) {
                          const row = document.createElement('span'), link = document.createElement('a'); row.className = 'catalog-variant'; link.href = variant.url; link.target = '_blank'; link.rel = 'noopener noreferrer';
                          link.textContent = (variant.linkQuality || 'Enlace') + ((variant.linkLanguages || []).length ? ' · ' + variant.linkLanguages.join(' / ') : ''); link.title = variant.sourceTitle; row.append(link);
                          if (variant.jellyfinAvailable) { const badge = document.createElement('span'); badge.className = 'jellyfin-badge'; badge.textContent = '✓ La tengo'; badge.title = 'Esta resolución está disponible en mi Biblioteca'; row.append(badge); }
                          variants.append(row);
                        }
                        item.append(variants);
                      }
                      else { const link = document.createElement('a'); link.href = movie.url; link.target = '_blank'; link.rel = 'noopener noreferrer'; link.textContent = movie.title; link.title = movie.sourceTitle; item.append(link); if (movie.linkQuality) { const quality = document.createElement('span'); quality.className = 'quality-badge'; quality.textContent = movie.linkQuality; quality.title = 'Calidad declarada por este enlace'; item.append(quality); } if (movie.jellyfinAvailable) { const badge = document.createElement('span'); badge.className = 'jellyfin-badge'; badge.textContent = '✓ La tengo'; badge.title = 'Esta resolución está disponible en mi Biblioteca'; item.append(badge); } }
                      list.append(item);
                    }
                    return list;
                  };
                    const renderMoviesForLanguage = (name, movies, back, controls) => {
                    const visibleMovies = filtered(movies), heading = document.createElement('h2');
                      heading.textContent = name + ' (' + countFormatter.format(visibleMovies.length) + ' enlaces)';
                    const nodes = [heading]; if (controls) nodes.push(controls);
                    if (back) { const button = document.createElement('button'); button.type = 'button'; button.className = 'back-button'; button.textContent = '← Colecciones'; button.addEventListener('click', back); nodes.push(button); }
                    nodes.push(movieListForLanguage(movies)); panel.replaceChildren(...nodes);
                  };
                  const releaseYearForLanguage = movie => { const match = movie.title.match(/\\((\\d{4})(?:-\\d{4})?\\)$/); return match ? Number(match[1]) : 0; };
                  const sortedMoviesForLanguage = (movies, order, direction) => [...movies].sort((left, right) => {
                    const comparison = order === 'year'
                      ? releaseYearForLanguage(left) - releaseYearForLanguage(right) || titleCollator.compare(left.title, right.title)
                      : titleCollator.compare(left.title, right.title);
                    return direction === 'desc' ? -comparison : comparison;
                  });
                  const movieSortControls = (name, movies, back, order, direction) => {
                    const container = document.createElement('div'), controls = document.createElement('div'), initials = document.createElement('div');
                    container.className = 'sort-control-group'; controls.className = 'sort-inline'; initials.className = 'sort-inline'; controls.setAttribute('aria-label', 'Orden de ' + name);
                    const label = document.createElement('span'); label.className = 'sort-label'; label.textContent = 'Ordenar por:'; controls.append(label);
                    for (const [key, text] of [['alphabetical', 'Alfabético'], ['year', 'Año']]) {
                      const button = document.createElement('button'); button.type = 'button'; button.className = 'sort-button'; button.textContent = text;
                      button.setAttribute('aria-pressed', String(key === order)); button.addEventListener('click', () => renderMovieCategoryForLanguage(name, movies, back, key, direction)); controls.append(button);
                    }
                    for (const [key, text] of [['asc', 'Ascendente'], ['desc', 'Descendente']]) { const button = document.createElement('button'); button.type = 'button'; button.className = 'sort-button sort-direction-button'; button.textContent = text; button.setAttribute('aria-pressed', String(key === direction)); button.addEventListener('click', () => renderMovieCategoryForLanguage(name, movies, back, order, key)); controls.append(button); }
                    for (const initial of ['', '#', ...'ABCDEFGHIJKLMNÑOPQRSTUVWXYZ']) { const button = document.createElement('button'); button.type = 'button'; button.className = 'sort-button'; button.textContent = initial || 'Todas'; button.setAttribute('aria-pressed', String(initial === selectedInitial)); button.addEventListener('click', () => { selectedInitial = initial; renderMovieCategoryForLanguage(name, movies, back, order, direction); }); initials.append(button); }
                    container.append(controls, initials); return container;
                  };
                  const renderMovieCategoryForLanguage = (name, movies, back = null, order = 'alphabetical', direction = 'asc') => {
                    const orderedMovies = sortedMoviesForLanguage(movies, order, direction);
                    renderMoviesForLanguage(name, orderedMovies, back, movieSortControls(name, movies, back, order, direction));
                  };
                  const renderAllForLanguage = (category, order, direction = 'asc') => renderMovieCategoryForLanguage(category.name, category.movies, null, order, direction);
                  const initialsForLanguage = name => name.split(/\\s+/).map(word => word[0]).join('').slice(0, 2).toUpperCase();
                  const renderDirectorsForLanguage = category => {
                    const groups = category.directorGroups.map(group => ({...group, movies: filtered(group.movies)})).filter(group => group.movies.length);
                    const heading = document.createElement('h2'), grid = document.createElement('div'); grid.className = 'director-grid';
                    heading.textContent = category.name + ' (' + countFormatter.format(groups.reduce((sum, group) => sum + group.movies.length, 0)) + ' películas)';
                    for (const group of groups) {
                      const card = document.createElement('article'), header = document.createElement('div'), identity = document.createElement('div'), name = document.createElement('h3'), meta = document.createElement('p'), movies = document.createElement('div');
                      card.className = 'director-card'; header.className = 'director-card-header'; identity.className = 'director-card-identity'; name.textContent = group.director;
                      meta.className = 'director-card-meta'; meta.textContent = countFormatter.format(group.movies.length) + ' película' + (group.movies.length === 1 ? '' : 's');
                      if (group.profileImageUrl) { const image = document.createElement('img'); image.className = 'director-photo'; image.src = group.profileImageUrl; image.alt = 'Retrato de ' + group.director; image.loading = 'lazy'; image.addEventListener('error', () => { const fallback = document.createElement('div'); fallback.className = 'director-placeholder'; fallback.textContent = initialsForLanguage(group.director); image.replaceWith(fallback); }); header.append(image); }
                      else { const fallback = document.createElement('div'); fallback.className = 'director-placeholder'; fallback.textContent = initialsForLanguage(group.director); header.append(fallback); }
                      identity.append(name, meta); header.append(identity); movies.className = 'director-movies';
                      for (const movie of group.movies) { const row = document.createElement('div'), link = document.createElement('a'); row.className = 'director-movie'; link.href = movie.url; link.target = '_blank'; link.rel = 'noopener noreferrer'; link.textContent = movie.title; link.title = movie.sourceTitle; row.append(link); if (movie.linkQuality) { const quality = document.createElement('span'); quality.className = 'quality-badge'; quality.textContent = movie.linkQuality; quality.title = 'Calidad declarada por este enlace'; row.append(quality); } if (typeof movie.imdbRating === 'number') { const rating = document.createElement('span'); rating.className = 'imdb-rating'; rating.textContent = movie.imdbRating.toFixed(1); rating.title = 'Puntuación IMDb'; row.append(rating); } movies.append(row); }
                      card.append(header, movies); grid.append(card);
                    }
                    panel.replaceChildren(heading, grid);
                  };
                  const collectionSourceForLanguage = (collection, linked = false) => {
                    const source = document.createElement('small'); source.className = 'collection-source';
                    const text = 'Fuente: ' + (collection.sourceLabel || 'TMDb') + (collection.edition ? ' · ' + collection.edition : '');
                    if (linked && collection.sourceUrl) { const link = document.createElement('a'); link.href = collection.sourceUrl; link.target = '_blank'; link.rel = 'noopener noreferrer'; link.textContent = text; source.append(link); }
                    else { source.textContent = text; source.title = collection.sourceUrl || text; }
                    return source;
                  };
                  const openCollectionForLanguage = (collection, back) => {
                    if (collection.editorial) { renderMoviesForLanguage(collection.name, collection.movies, back); panel.querySelector('h2').textContent = collection.name + ' (' + countFormatter.format(collection.availableMovies) + '/' + countFormatter.format(collection.totalMovies) + ' películas)'; }
                    else renderMovieCategoryForLanguage(collection.name, collection.movies, back);
                    const source = collectionSourceForLanguage(collection, true); source.classList.add('collection-detail-source');
                    const pending = collection.movies.filter(movie => movie.identityPending).length;
                    if (pending) { const note = document.createElement('p'); note.className = 'collection-pending-note'; note.textContent = countFormatter.format(pending) + ' títulos por identificar. Se conserva su ficha oficial para revisarlos.'; panel.querySelector('h2').after(note); }
                    panel.querySelector('h2').after(source);
                    if (collection.formatReview && collection.formatReview.length) {
                      const review = document.createElement('details'), summary = document.createElement('summary'), explanation = document.createElement('p'), entries = document.createElement('ul');
                      review.className = 'collection-format-review'; summary.textContent = 'Formato por confirmar (' + countFormatter.format(collection.formatReview.length) + ')';
                      explanation.textContent = 'Estas fichas oficiales se conservan para revisión y todavía no se cuentan como películas.';
                      for (const record of collection.formatReview) { const item = document.createElement('li'), link = document.createElement('a'); link.href = record.memberSourceUrl; link.target = '_blank'; link.rel = 'noopener noreferrer'; link.textContent = record.title; item.append(link); entries.append(item); }
                      review.append(summary, explanation, entries); panel.append(review);
                    }
                  };
                  const collectionButtonForLanguage = (collection, back) => {
                    const item = document.createElement('li'), button = document.createElement('button'), details = document.createElement('span');
                    button.type = 'button'; button.className = 'collection-button'; details.className = 'collection-button-details';
                    const title = document.createElement('span'); title.className = 'collection-title';
                    title.textContent = collection.name + ' (' + countFormatter.format(collection.availableMovies) + '/' + countFormatter.format(collection.totalMovies) + ')';
                    details.append(title, collectionSourceForLanguage(collection));
                    const years = collection.movies.map(movie => releaseYearForLanguage(movie)).filter(Boolean).sort((a, b) => a - b);
                    if (years.length) { const year = document.createElement('span'); year.className = 'collection-year'; year.textContent = years[0] + '–' + years[years.length - 1]; details.append(year); }
                    if (collection.posterUrl) {
                      const poster = document.createElement('img'); poster.className = 'collection-poster'; poster.src = collection.posterUrl; poster.alt = 'Póster de ' + collection.name; poster.loading = 'lazy';
                      poster.addEventListener('error', () => { const fallback = document.createElement('span'); fallback.className = 'collection-poster-placeholder'; fallback.textContent = 'Sin póster'; poster.replaceWith(fallback); }); button.append(poster);
                    } else { const fallback = document.createElement('span'); fallback.className = 'collection-poster-placeholder'; fallback.textContent = collection.editorial ? collection.sourceLabel : 'Sin póster'; button.append(fallback); }
                    button.append(details); button.addEventListener('click', () => openCollectionForLanguage(collection, back)); item.append(button); return item;
                  };
                  const visibleCollections = collections => collections.map(collection => { const allMovies = collection.allMovies || collection.movies; return {...collection, allMovies, totalMovies: allMovies.length, availableMovies: allMovies.filter(movie => !movie.missing).length, movies: filtered(allMovies)}; }).filter(collection => collection.movies.length);
                  const collectionStartYearForLanguage = collection => collection.movies.map(releaseYearForLanguage).filter(Boolean).sort((left, right) => left - right)[0] || 0;
                  const sortedCollectionsForLanguage = (collections, order) => [...collections].sort((left, right) => order === 'year'
                    ? collectionStartYearForLanguage(left) - collectionStartYearForLanguage(right) || titleCollator.compare(left.name, right.name)
                    : titleCollator.compare(left.name, right.name));
                  const collectionSortControls = (category, order) => {
                    const controls = document.createElement('div'); controls.className = 'sort-options'; controls.setAttribute('aria-label', 'Orden de Colecciones');
                    const label = document.createElement('span'); label.className = 'sort-label'; label.textContent = 'Ordenar por:'; controls.append(label);
                    for (const [key, text] of [['alphabetical', 'Alfabético'], ['year', 'Año']]) { const button = document.createElement('button'); button.type = 'button'; button.className = 'sort-button'; button.textContent = text; button.setAttribute('aria-pressed', String(key === order)); button.addEventListener('click', () => renderCollectionsForLanguage(category, key)); controls.append(button); }
                    return controls;
                  };
                  const renderSingleCollectionsForLanguage = (category, singleCollections, order = 'year') => { const collections = sortedCollectionsForLanguage(visibleCollections(singleCollections), order), heading = document.createElement('h2'), back = document.createElement('button'), list = document.createElement('ul'); heading.textContent = 'Colecciones de 1 película (' + countFormatter.format(collections.length) + ')'; back.type = 'button'; back.className = 'back-button'; back.textContent = '← Colecciones'; back.addEventListener('click', () => renderCollectionsForLanguage(category, order)); list.className = 'collection-list'; collections.forEach(collection => list.append(collectionButtonForLanguage(collection, () => renderSingleCollectionsForLanguage(category, singleCollections, order)))); panel.replaceChildren(heading, back, list); };
                  const renderCollectionsForLanguage = (category, order = 'year') => {
                    const visible = sortedCollectionsForLanguage(visibleCollections(category.collections), order);
                    const editorial = visible.filter(collection => collection.editorial), sagas = visible.filter(collection => !collection.editorial);
                    const multiple = sagas.filter(collection => collection.movies.length > 1), single = sagas.filter(collection => collection.movies.length === 1);
                    const heading = document.createElement('h2'), list = document.createElement('ul');
                    heading.textContent = category.name + ' (' + countFormatter.format(visible.length) + ' colecciones)'; list.className = 'collection-list';
                    const nodes = [heading, collectionSortControls(category, order)];
                    if (editorial.length) {
                      const title = document.createElement('h3'), selections = document.createElement('ul'); title.className = 'collection-section-title'; title.textContent = 'Selecciones'; selections.className = 'collection-list';
                      editorial.forEach(collection => selections.append(collectionButtonForLanguage(collection, () => renderCollectionsForLanguage(category, order))));
                      nodes.push(title, selections);
                      const sagasTitle = document.createElement('h3'); sagasTitle.className = 'collection-section-title'; sagasTitle.textContent = 'Sagas'; nodes.push(sagasTitle);
                    }
                    multiple.forEach(collection => list.append(collectionButtonForLanguage(collection, () => renderCollectionsForLanguage(category, order))));
                    if (single.length) { const item = document.createElement('li'), button = document.createElement('button'); button.type = 'button'; button.className = 'collection-button'; button.textContent = 'Colecciones de 1 película (' + countFormatter.format(single.length) + ')'; button.addEventListener('click', () => renderSingleCollectionsForLanguage(category, single, order)); item.append(button); list.append(item); }
                    nodes.push(list); panel.replaceChildren(...nodes);
                  };
                  let selectedActorInitial = '';
                  const actorInitialForLanguage = actor => titleInitialForLanguage(actor.name);
                  const visibleActorGroups = category => category.actorGroups.map(actor => {
                    const movies = actor.movies.map(movie => {
                      const details = movieIndex.get(movie.id);
                      return details ? {...movie, details, links: filtered(details.links)} : null;
                    }).filter(movie => movie && movie.links.length);
                    return {...actor, movies};
                  }).filter(actor => actor.movies.length);
                  const actorSortControls = (category, direction) => {
                    const container = document.createElement('div'), controls = document.createElement('div'), initials = document.createElement('div');
                    container.className = 'sort-control-group'; controls.className = 'sort-inline'; initials.className = 'sort-inline';
                    const label = document.createElement('span'); label.className = 'sort-label'; label.textContent = 'Ordenar por:'; controls.append(label);
                    for (const [key, text] of [['asc', 'Ascendente'], ['desc', 'Descendente']]) {
                      const button = document.createElement('button'); button.type = 'button'; button.className = 'sort-button sort-direction-button'; button.textContent = text;
                      button.setAttribute('aria-pressed', String(key === direction)); button.addEventListener('click', () => renderActorsForLanguage(category, key)); controls.append(button);
                    }
                    for (const initial of ['', '#', ...'ABCDEFGHIJKLMNÑOPQRSTUVWXYZ']) {
                      const button = document.createElement('button'); button.type = 'button'; button.className = 'sort-button'; button.textContent = initial || 'Todas';
                      button.setAttribute('aria-pressed', String(initial === selectedActorInitial)); button.addEventListener('click', () => { selectedActorInitial = initial; renderActorsForLanguage(category, direction); }); initials.append(button);
                    }
                    container.append(controls, initials); return container;
                  };
                  const renderActorDetailForLanguage = (category, actor, direction, limit) => {
                    const heading = document.createElement('h2'), back = document.createElement('button'), list = document.createElement('ul');
                    const movies = actor.movies.map(movie => {
                      const details = movie.details || movieIndex.get(movie.id);
                      return details ? {...movie, details, links: movie.links || filtered(details.links)} : null;
                    }).filter(movie => movie && movie.links.length);
                    heading.textContent = actor.name + ' (' + countFormatter.format(movies.length) + ' películas)';
                    back.type = 'button'; back.className = 'back-button'; back.textContent = '← Actores'; back.addEventListener('click', () => renderActorsForLanguage(category, direction, limit));
                    list.className = 'actor-movie-list';
                    for (const movie of movies) {
                      const details = movie.details, item = document.createElement('li'), content = document.createElement('div'), castPanel = document.createElement('aside'), title = document.createElement('span'), character = document.createElement('span'), links = document.createElement('div');
                      item.className = 'actor-movie'; content.className = 'actor-movie-content'; castPanel.className = 'actor-cast-panel'; title.className = 'actor-movie-title'; title.textContent = details.title; content.append(title);
                      if (details.posterUrl) { const poster = document.createElement('img'); poster.className = 'actor-movie-poster'; poster.src = details.posterUrl; poster.alt = 'Póster de ' + details.title; poster.loading = 'lazy'; poster.addEventListener('error', () => { const fallback = document.createElement('span'); fallback.className = 'actor-movie-poster-placeholder'; fallback.textContent = 'Sin póster'; poster.replaceWith(fallback); }); item.append(poster); } else { const fallback = document.createElement('span'); fallback.className = 'actor-movie-poster-placeholder'; fallback.textContent = 'Sin póster'; item.append(fallback); }
                      if (movie.character) { character.className = 'actor-character'; character.textContent = ' — ' + movie.character; content.append(character); }
                      if (details.overview) { const overview = document.createElement('p'); overview.className = 'actor-overview'; overview.textContent = details.overview; content.append(overview); if (details.overviewLanguage) { const language = document.createElement('span'); language.className = 'actor-overview-language'; language.textContent = 'Sinopsis: ' + details.overviewLanguage; content.append(language); } }
                      links.className = 'actor-links';
                      for (const linkMovie of movie.links) { const link = document.createElement('a'); link.className = 'actor-link club-hd-link'; link.href = linkMovie.url; link.target = '_blank'; link.rel = 'noopener noreferrer'; const languages = (linkMovie.linkLanguages || []).join('/'); link.textContent = 'Abrir en Club HD · ' + (linkMovie.linkQuality || 'Enlace') + (languages ? ' · ' + languages : ''); link.title = linkMovie.sourceTitle; links.append(link); }
                      if (details.imdbId) { const imdb = document.createElement('a'); imdb.className = 'actor-link'; imdb.href = 'https://www.imdb.com/title/' + encodeURIComponent(details.imdbId) + '/'; imdb.target = '_blank'; imdb.rel = 'noopener noreferrer'; imdb.textContent = 'IMDb'; links.append(imdb); }
                      if (details.trailerYouTubeKey) { const trailer = document.createElement('a'); trailer.className = 'actor-link'; trailer.href = 'https://www.youtube.com/watch?v=' + encodeURIComponent(details.trailerYouTubeKey); trailer.target = '_blank'; trailer.rel = 'noopener noreferrer'; trailer.textContent = 'Tráiler en YouTube'; links.append(trailer); }
                      content.append(links);
                      const awards = details.awards || [];
                      if (awards.length) { const section = document.createElement('section'), label = document.createElement('div'), awardList = document.createElement('ul'); section.className = 'actor-awards'; label.className = 'actor-cast-label'; label.textContent = 'Premios registrados'; awardList.className = 'actor-awards-list'; for (const award of awards) { const awardItem = document.createElement('li'), result = document.createElement('span'); awardItem.className = 'actor-award'; awardItem.textContent = award.body + ' · ' + award.name + ' '; result.className = 'actor-award-result'; result.textContent = award.result === 'WIN' ? 'Ganador' : award.result; awardItem.append(result); awardList.append(awardItem); } section.append(label, awardList); content.append(section); }
                      const genres = details.genres || [];
                      if (genres.length) { const section = document.createElement('section'), label = document.createElement('div'), genreList = document.createElement('ul'); section.className = 'actor-genres'; label.className = 'actor-cast-label'; label.textContent = 'Géneros'; genreList.className = 'actor-genre-list'; for (const genre of genres) { const genreItem = document.createElement('li'); genreItem.className = 'actor-genre'; genreItem.textContent = genre; genreList.append(genreItem); } section.append(label, genreList); content.append(section); }
                      const cast = [...(castByMovie.get(movie.id) || [])].sort((left, right) => left.castOrder - right.castOrder);
                      const actorInitials = name => name.split(/\s+/).map(part => part[0]).join('').slice(0, 2).toUpperCase();
                      const castButton = (member, prominent) => { const castActor = actorById.get(member.id); if (!castActor) return null; const button = document.createElement('button'), name = document.createElement('span'); button.type = 'button'; button.className = prominent ? 'actor-cast-button actor-principal-card' : 'actor-cast-button'; name.className = prominent ? 'actor-principal-name' : ''; name.textContent = member.name + ' (' + countFormatter.format(member.count) + ')'; if (prominent) { if (member.profileImageUrl) { const image = document.createElement('img'); image.className = 'actor-photo'; image.src = member.profileImageUrl; image.alt = 'Retrato de ' + member.name; image.loading = 'lazy'; image.addEventListener('error', () => { const fallback = document.createElement('span'); fallback.className = 'actor-photo-placeholder'; fallback.textContent = actorInitials(member.name); image.replaceWith(fallback); }); button.append(image); } else { const fallback = document.createElement('span'); fallback.className = 'actor-photo-placeholder'; fallback.textContent = actorInitials(member.name); button.append(fallback); } } button.append(name); button.addEventListener('click', () => renderActorDetailForLanguage(category, castActor, direction, limit)); return button; };
                      const appendCastGroup = (labelText, members, collapsible, prominent) => { const buttons = members.map(member => castButton(member, prominent)).filter(Boolean); if (!buttons.length) return; const label = document.createElement('div'), visible = document.createElement('div'); label.className = 'actor-cast-label'; label.textContent = labelText; visible.className = prominent ? 'actor-cast actor-primary-cast' : 'actor-cast'; const initial = collapsible ? buttons.slice(0, 12) : buttons; visible.append(...initial); castPanel.append(label, visible); if (buttons.length > initial.length) { const remaining = document.createElement('div'), more = document.createElement('button'); remaining.className = 'actor-cast'; remaining.hidden = true; remaining.append(...buttons.slice(initial.length)); more.type = 'button'; more.className = 'actor-cast-more'; more.textContent = 'Ver ' + countFormatter.format(buttons.length - initial.length) + ' intérpretes más'; more.addEventListener('click', () => { remaining.hidden = false; more.remove(); }); castPanel.append(remaining, more); } };
                      appendCastGroup('Reparto principal', cast.filter(member => member.castOrder < 8), false, true);
                      appendCastGroup('Resto del reparto', cast.filter(member => member.castOrder >= 8), true, false);
                      item.append(content); if (castPanel.childElementCount) item.append(castPanel); list.append(item);
                    }
                    panel.replaceChildren(heading, back, list);
                  };
                  const renderActorsForLanguage = (category, direction = 'asc', limit = 300) => {
                    const groups = visibleActorGroups(category)
                      .filter(actor => !selectedActorInitial || actorInitialForLanguage(actor) === selectedActorInitial)
                      .sort((left, right) => direction === 'desc' ? titleCollator.compare(right.name, left.name) : titleCollator.compare(left.name, right.name));
                    const visibleGroups = groups.slice(0, limit), heading = document.createElement('h2'), coverage = document.createElement('p'), list = document.createElement('ul');
                    heading.textContent = category.name + ' (' + countFormatter.format(groups.length) + ' intérpretes)';
                    coverage.className = 'cast-coverage'; coverage.textContent = 'Reparto TMDb registrado para ' + countFormatter.format(category.castMovieCount) + '/' + countFormatter.format(category.catalogMovieCount) + ' películas.';
                    list.className = 'actor-list';
                    for (const actor of visibleGroups) { const item = document.createElement('li'), button = document.createElement('button'), name = document.createElement('span'), count = document.createElement('span'); button.type = 'button'; button.className = 'actor-button'; name.textContent = actor.name; count.className = 'actor-count'; count.textContent = countFormatter.format(actor.movies.length) + ' películas'; button.append(name, count); button.addEventListener('click', () => renderActorDetailForLanguage(category, actor, direction, limit)); item.append(button); list.append(item); }
                    const nodes = [heading, coverage, actorSortControls(category, direction), list];
                    if (visibleGroups.length < groups.length) { const more = document.createElement('button'); more.type = 'button'; more.className = 'back-button'; more.textContent = 'Mostrar ' + countFormatter.format(Math.min(300, groups.length - visibleGroups.length)) + ' más'; more.addEventListener('click', () => renderActorsForLanguage(category, direction, limit + 300)); nodes.push(more); }
                    panel.replaceChildren(...nodes);
                  };
                  const renderForLanguage = index => { activeIndex = index; const category = categories[index]; tabs.querySelectorAll('[role=tab]').forEach(button => button.setAttribute('aria-selected', String(Number(button.dataset.i) === index))); if (category.code === 'ALL') renderAllForLanguage(category, 'alphabetical'); else if (category.actorGroups) renderActorsForLanguage(category); else if (category.collections) renderCollectionsForLanguage(category); else if (category.directorGroups) renderDirectorsForLanguage(category); else renderMovieCategoryForLanguage(category.name, category.movies); };
                  const clearSelectFilters = () => { selectedLanguage = ''; selectedQuality = ''; selectedGenre = ''; selectedImdbRating = ''; selectedJellyfin = ''; selectedInitial = ''; languageSelect.value = ''; qualitySelect.value = ''; genreSelect.value = ''; imdbRatingSelect.value = ''; jellyfinSelect.value = ''; };
                  tabs.querySelectorAll('[role=tab]').forEach(button => button.addEventListener('click', () => { const index = Number(button.dataset.i); if (categories[index].code === 'ALL') clearSelectFilters(); renderForLanguage(index); }));
                  const renderAllForSelectChange = () => renderForLanguage(categories.findIndex(category => category.code === 'ALL'));
                  languageSelect.addEventListener('change', () => { selectedLanguage = languageSelect.value; renderAllForSelectChange(); });
                  qualitySelect.addEventListener('change', () => { selectedQuality = qualitySelect.value; renderAllForSelectChange(); });
                  genreSelect.addEventListener('change', () => { selectedGenre = genreSelect.value; renderAllForSelectChange(); });
                  imdbRatingSelect.addEventListener('change', () => { selectedImdbRating = imdbRatingSelect.value; renderAllForSelectChange(); });
                  jellyfinSelect.addEventListener('change', () => { selectedJellyfin = jellyfinSelect.value; renderAllForSelectChange(); });
                  renderForLanguage(0);
                })();
                </script>
                """;
        html = html.replace("</body>", languageFilterScript + "</body>");
        Files.createDirectories(output.toAbsolutePath().getParent());
        Files.writeString(output, html);
    }
    private Map<String, Object> category(String code, String name, List<CatalogMovie> movies) {
        List<Map<String, Object>> values = movieValues(movies);
        Map<String, Object> value = new LinkedHashMap<>(); value.put("code", code); value.put("name", name); value.put("movies", values); return value;
    }
    private Map<String, Object> actorCategory(List<SqliteCatalogRepository.ActorGroupExport> groups, long catalogMovieCount) {
        List<Map<String, Object>> values = groups.stream().map(group -> {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("id", group.tmdbPersonId());
            value.put("name", group.personName());
            if (group.profileImageUrl() != null && !group.profileImageUrl().isBlank()) value.put("profileImageUrl", group.profileImageUrl());
            value.put("movies", group.movies().stream().map(movie -> {
                Map<String, Object> actorMovie = new LinkedHashMap<>();
                actorMovie.put("id", movie.movieId());
                if (movie.characterName() != null && !movie.characterName().isBlank()) actorMovie.put("character", movie.characterName());
                actorMovie.put("castOrder", movie.castOrder());
                return actorMovie;
            }).toList());
            return value;
        }).toList();
        long coveredMovies = groups.stream().flatMap(group -> group.movies().stream()).map(SqliteCatalogRepository.ActorMovieExport::movieId).distinct().count();
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("code", "ACTORS"); value.put("name", "Actores"); value.put("movies", List.of());
        value.put("actorGroups", values); value.put("castMovieCount", coveredMovies); value.put("catalogMovieCount", catalogMovieCount);
        return value;
    }
    private Map<String, Object> collectionCategory(String code, String name, List<SqliteCatalogRepository.CollectionExport> collections) {
        List<Map<String, Object>> values = collections.stream().map(collection -> {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("name", collection.name()); value.put("posterUrl", collection.posterUrl());
            value.put("sourceLabel", "TMDb");
            value.put("sourceUrl", "https://www.themoviedb.org/collection/" + collection.tmdbCollectionId());
            value.put("movies", collectionMemberValues(collection.members()));
            return value;
        }).collect(Collectors.toCollection(ArrayList::new));
        Map<String, Object> value = new LinkedHashMap<>(); value.put("code", code); value.put("name", name); value.put("collections", values); return value;
    }

    private List<Map<String, Object>> editorialCollectionValues(SqliteCatalogRepository repository, List<CatalogMovie> movies,
                                                               Map<String, Boolean> availability) throws SQLException {
        Map<Long, Integer> tmdbByMovie = new HashMap<>();
        for (var match : repository.matchedTmdbMovies()) tmdbByMovie.put(match.movieId(), match.tmdbId());
        Map<Integer, List<CatalogMovie>> moviesByTmdb = new HashMap<>();
        for (CatalogMovie movie : movies) {
            Integer tmdbId = tmdbByMovie.get(movie.id());
            if (tmdbId != null) moviesByTmdb.computeIfAbsent(tmdbId, ignored -> new ArrayList<>()).add(movie);
        }
        Comparator<CatalogMovie> preferred = Comparator.comparing((CatalogMovie movie) -> availability.getOrDefault(movie.url(), movie.jellyfinAvailable())).reversed()
                .thenComparingLong(CatalogMovie::id).thenComparing(CatalogMovie::url);
        List<Map<String, Object>> result = new ArrayList<>();
        for (var collection : repository.editorialCollections()) {
            List<Map<String, Object>> members = new ArrayList<>();
            List<Map<String, Object>> formatReview = new ArrayList<>();
            for (var member : collection.members()) {
                List<CatalogMovie> variants = moviesByTmdb.getOrDefault(member.tmdbId(), List.of());
                CatalogMovie movie = variants.stream().min(preferred).orElse(null);
                Map<String, Object> value = movie == null ? new LinkedHashMap<>() : new LinkedHashMap<>(movieValues(List.of(movie)).getFirst());
                if (movie == null) value.put("title", member.title() + " (" + member.releaseYear() + ")");
                value.put("missing", movie == null);
                value.put("tmdbId", member.tmdbId());
                value.put("position", member.position());
                value.put("selectionYear", member.selectionYear());
                if (!"CATALOG".equals(collection.kind()))
                    value.put("selectionLabel", "RANKED".equals(collection.kind()) ? "#" + member.position() : String.valueOf(member.selectionYear()));
                if ("CATALOG".equals(collection.kind()) && !variants.isEmpty()) value.put("links", movieValues(variants));
                value.put("memberSourceUrl", member.sourceUrl());
                members.add(value);
            }
            for (var member : collection.pendingMembers()) {
                Map<String, Object> value = new LinkedHashMap<>();
                value.put("title", member.title() + (member.releaseYear() == null ? "" : " (" + member.releaseYear() + ")"));
                value.put("position", member.position()); value.put("missing", true); value.put("identityPending", true);
                value.put("identityReason", member.reason()); value.put("memberSourceUrl", member.sourceUrl());
                if ("FORMAT".equals(member.reviewKind())) formatReview.add(value); else members.add(value);
            }
            members.sort(Comparator.comparingInt(value -> ((Number) value.get("position")).intValue()));
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("key", collection.key()); value.put("name", collection.name()); value.put("editorial", true);
            value.put("sourceLabel", collection.sourceLabel()); value.put("sourceUrl", collection.sourceUrl());
            value.put("edition", collection.edition()); value.put("movies", members);
            if (!formatReview.isEmpty()) value.put("formatReview", formatReview);
            result.add(value);
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> collectionValues(Map<String, Object> category) {
        return (List<Map<String, Object>>) category.get("collections");
    }

    /** Resolve stale missing members in one saga without refreshing the baseline snapshot. */
    private void reconcileCollection(Path output, SqliteCatalogRepository repository, Path baseline, int collectionId)
            throws IOException, SQLException {
        String html = Files.readString(baseline);
        String marker = "const categories=";
        int start = html.indexOf(marker);
        if (start < 0) throw new IllegalArgumentException("El HTML base no contiene las categorías de V1");
        start += marker.length();
        List<Map<String, Object>> previous;
        int end;
        try (var parser = objectMapper.createParser(html.substring(start))) {
            previous = objectMapper.readValue(parser, new TypeReference<List<Map<String, Object>>>() { });
            end = start + Math.toIntExact(parser.currentLocation().getCharOffset());
        }
        String sourceUrl = "https://www.themoviedb.org/collection/" + collectionId;
        Map<String, Object> category = previous.stream().filter(value -> "COLLECTIONS".equals(value.get("code")))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("El HTML base no contiene colecciones"));
        var selected = collectionValues(category).stream()
                .filter(value -> !Boolean.TRUE.equals(value.get("editorial")) && sourceUrl.equals(value.get("sourceUrl"))).toList();
        if (selected.size() != 1) throw new IllegalArgumentException("La colección debe aparecer una sola vez en el HTML base: " + collectionId);
        var current = repository.collectionsWithMovies().stream().filter(value -> value.tmdbCollectionId() == collectionId)
                .findFirst().orElseThrow(() -> new IllegalArgumentException("La colección no existe en el catálogo: " + collectionId));
        Map<String, List<SqliteCatalogRepository.CollectionMemberExport>> membersByTitle = current.members().stream()
                .collect(Collectors.groupingBy(member -> member.title() + (member.releaseYear() == null ? "" : " (" + member.releaseYear() + ")")));
        Map<String, Object> all = previous.stream().filter(value -> "ALL".equals(value.get("code"))).findFirst().orElseThrow();
        @SuppressWarnings("unchecked") var inventory = (List<Map<String, Object>>) all.get("movies");
        Map<String, List<Map<String, Object>>> inventoryByUrl = inventory.stream()
                .collect(Collectors.groupingBy(movie -> (String) movie.get("url")));
        @SuppressWarnings("unchecked") var members = (List<Map<String, Object>>) selected.getFirst().get("movies");
        for (var member : members) {
            if (!Boolean.TRUE.equals(member.get("missing"))) continue;
            var candidates = membersByTitle.getOrDefault(member.get("title"), List.of());
            if (candidates.size() > 1) throw new IllegalArgumentException("Miembro ambiguo: " + member.get("title"));
            if (candidates.isEmpty() || candidates.getFirst().availableMovie() == null) continue;
            var originals = inventoryByUrl.getOrDefault(candidates.getFirst().availableMovie().url(), List.of());
            if (originals.size() > 1) throw new IllegalArgumentException("Enlace ambiguo: " + member.get("title"));
            if (originals.isEmpty()) continue;
            Object title = member.get("title");
            member.putAll(originals.getFirst());
            member.put("title", title);
            member.put("missing", false);
        }
        String json = objectMapper.writeValueAsString(previous).replace("</", "<\\/");
        Files.writeString(output, html.substring(0, start) + json + html.substring(end));
    }

    /** Add sourced selections to an existing V1 export without rewriting its catalog snapshot. */
    private List<Map<String, Object>> readBaseline(Path baseline) throws IOException {
        String html = Files.readString(baseline);
        String marker = "const categories=";
        int start = html.indexOf(marker);
        if (start < 0) throw new IllegalArgumentException("El HTML base no contiene las categorías de V1");
        try (var parser = objectMapper.createParser(html.substring(start + marker.length()))) {
            return objectMapper.readValue(parser, new TypeReference<List<Map<String, Object>>>() { });
        }
    }

    private List<Map<String, Object>> preserveBaseline(List<Map<String, Object>> generated, List<Map<String, Object>> previous,
                                                      List<Map<String, Object>> editorial) {
        Map<String, Object> all = previous.stream().filter(value -> "ALL".equals(value.get("code"))).findFirst().orElseThrow();
        Map<String, Object> originalCollections = previous.stream().filter(value -> "COLLECTIONS".equals(value.get("code"))).findFirst().orElseThrow();
        Map<String, Object> generatedCollections = generated.stream().filter(value -> "COLLECTIONS".equals(value.get("code"))).findFirst().orElseThrow();
        Map<String, String> sourceByName = new HashMap<>();
        for (var collection : collectionValues(generatedCollections)) {
            if (!Boolean.TRUE.equals(collection.get("editorial"))) sourceByName.put((String) collection.get("name"), (String) collection.get("sourceUrl"));
        }
        Map<String, Map<String, Object>> originalsByUrl = new HashMap<>();
        @SuppressWarnings("unchecked") var originalMovies = (List<Map<String, Object>>) all.get("movies");
        for (var movie : originalMovies) originalsByUrl.put((String) movie.get("url"), movie);
        Set<Object> updatedKeys = editorial.stream().map(value -> value.get("key")).collect(Collectors.toSet());
        List<Map<String, Object>> collections = collectionValues(originalCollections);
        collections.removeIf(value -> updatedKeys.contains(value.get("key")));
        for (var collection : collections) {
            if (!collection.containsKey("sourceLabel")) {
                collection.put("sourceLabel", "TMDb");
                collection.put("sourceUrl", sourceByName.getOrDefault((String) collection.get("name"), "https://www.themoviedb.org/"));
            }
        }
        for (var collection : editorial) {
            @SuppressWarnings("unchecked") var members = (List<Map<String, Object>>) collection.get("movies");
            for (var member : members) {
                var original = originalsByUrl.get(member.get("url"));
                if (original != null) member.putAll(original);
                if (member.get("links") instanceof List<?> links) {
                    for (Object entry : links) {
                        @SuppressWarnings("unchecked") var link = (Map<String, Object>) entry;
                        var originalLink = originalsByUrl.get(link.get("url"));
                        if (originalLink != null) link.putAll(originalLink);
                    }
                }
            }
        }
        collections.addAll(editorial);
        return previous;
    }
    private Map<String, Object> directorCategory(String code, String name, List<SqliteCatalogRepository.DirectorGroupExport> groups,
                                                   SqliteCatalogRepository repository) {
        List<Map<String, Object>> values = groups.stream().map(group -> {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("director", group.director());
            value.put("profileImageUrl", repositoryDirectorProfile(repository, group.director()));
            value.put("movies", movieValues(group.movies()));
            return value;
        }).toList();
        Map<String, Object> value = new LinkedHashMap<>(); value.put("code", code); value.put("name", name); value.put("directorGroups", values); return value;
    }
    private String repositoryDirectorProfile(SqliteCatalogRepository repository, String directorName) {
        try {
            return repository.directorProfile(directorName)
                    .filter(profile -> "MATCHED".equals(profile.status()))
                    .map(SqliteCatalogRepository.DirectorProfile::profileImageUrl)
                    .orElse(null);
        } catch (SQLException exception) {
            throw new IllegalStateException("No se pudo leer el perfil de " + directorName, exception);
        }
    }
    private List<Map<String, Object>> movieValues(List<CatalogMovie> movies) {
        return movies.stream().map(movie -> {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("id", movie.id()); value.put("title", movie.displayName()); value.put("url", movie.url()); value.put("sourceTitle", movie.sourceTitle());
            if (movie.imdbRating() != null) value.put("imdbRating", movie.imdbRating());
            if (movie.imdbId() != null && !movie.imdbId().isBlank()) value.put("imdbId", movie.imdbId());
            if (movie.posterUrl() != null && !movie.posterUrl().isBlank()) value.put("posterUrl", movie.posterUrl());
            if (movie.overview() != null && !movie.overview().isBlank()) value.put("overview", movie.overview());
            if (movie.overviewLanguage() != null && !movie.overviewLanguage().isBlank()) value.put("overviewLanguage", movie.overviewLanguage());
            if (movie.trailerYouTubeKey() != null && !movie.trailerYouTubeKey().isBlank()) value.put("trailerYouTubeKey", movie.trailerYouTubeKey());
            List<SqliteCatalogRepository.AwardExport> awards = awardsByMovie.getOrDefault(movie.id(), List.of());
            if (!awards.isEmpty()) value.put("awards", awards.stream().map(award -> {
                Map<String, Object> awardValue = new LinkedHashMap<>();
                awardValue.put("body", award.awardingBody());
                awardValue.put("name", award.awardName());
                awardValue.put("result", award.result());
                return awardValue;
            }).toList());
            value.put("jellyfinAvailable", movie.jellyfinAvailable());
            String originalLanguage = canonicalLanguage(movie.originalLanguage());
            if (originalLanguage != null) value.put("originalLanguage", originalLanguage);
            if (!movie.qualities().isEmpty()) value.put("qualities", movie.qualities());
            if (!movie.linkLanguages().isEmpty()) value.put("linkLanguages", movie.linkLanguages());
            List<String> genres = canonicalGenres(movie.genres());
            if (!genres.isEmpty()) value.put("genres", genres);
            String linkQuality = compactQualityLabel(movie.linkQuality());
            if (linkQuality != null) value.put("linkQuality", linkQuality);
            return value;
        }).toList();
    }
    private List<Map<String, Object>> collectionMemberValues(List<SqliteCatalogRepository.CollectionMemberExport> members) {
        return members.stream().map(member -> {
            CatalogMovie movie = member.availableMovie();
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("title", member.title() + (member.releaseYear() == null ? "" : " (" + member.releaseYear() + ")"));
            value.put("missing", movie == null);
            if (movie != null) {
                value.put("url", movie.url()); value.put("sourceTitle", movie.sourceTitle());
                value.put("jellyfinAvailable", movie.jellyfinAvailable());
                String originalLanguage = canonicalLanguage(movie.originalLanguage());
                if (originalLanguage != null) value.put("originalLanguage", originalLanguage);
                if (!movie.qualities().isEmpty()) value.put("qualities", movie.qualities());
                if (!movie.linkLanguages().isEmpty()) value.put("linkLanguages", movie.linkLanguages());
                List<String> genres = canonicalGenres(movie.genres());
                if (!genres.isEmpty()) value.put("genres", genres);
                String linkQuality = compactQualityLabel(movie.linkQuality());
                if (linkQuality != null) value.put("linkQuality", linkQuality);
            }
            return value;
        }).toList();
    }
    private String canonicalLanguage(String languageCode) {
        if (languageCode == null || languageCode.isBlank()) return null;
        String code = languageCode.trim().toLowerCase(Locale.ROOT);
        return "cn".equals(code) ? "zh" : code;
    }
    private String compactQualityLabel(String quality) {
        if (quality == null || quality.isBlank()) return null;
        return switch (quality) {
            case "2160p / 4K" -> "4K";
            case "SD (≤576p)" -> "SD";
            default -> quality.replace(" (sin resolución)", "");
        };
    }
    private List<String> canonicalGenres(List<String> genres) {
        return genres.stream().map(this::canonicalGenre).distinct().sorted(String.CASE_INSENSITIVE_ORDER).toList();
    }
    private String canonicalGenre(String genre) {
        return switch (genre) {
            case "Action" -> "Acción";
            case "Adventure" -> "Aventura";
            case "Animation" -> "Animación";
            case "Comedy" -> "Comedia";
            case "Crime" -> "Crimen";
            case "Documentary" -> "Documental";
            case "Drama" -> "Drama";
            case "Family" -> "Familia";
            case "Fantasy" -> "Fantasía";
            case "History" -> "Historia";
            case "Horror" -> "Terror";
            case "Music" -> "Música";
            case "Mystery" -> "Misterio";
            case "Romance" -> "Romance";
            case "Science Fiction" -> "Ciencia ficción";
            case "TV Movie" -> "Película para TV";
            case "Thriller" -> "Suspenso";
            case "War" -> "Bélica";
            case "Western" -> "Western";
            default -> genre;
        };
    }
}
