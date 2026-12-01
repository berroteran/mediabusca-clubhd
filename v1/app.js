window.startCatalogV1 = function(categories) {
  const tabs = document.getElementById('tabs');
  const panel = document.getElementById('panel');
  const countFormatter = new Intl.NumberFormat('en-US');
  const titleCollator = new Intl.Collator('es', {sensitivity: 'base', numeric: true, ignorePunctuation: true});
  categories.forEach((category, index) => {
    const button = document.createElement('button');
    button.type = 'button';
    button.setAttribute('role', 'tab');
    button.dataset.i = index;
    button.textContent = category.name;
    tabs.append(button);
  });

return (() => {
  const qualitySelect = document.getElementById('quality-filter');
  const genreSelect = document.getElementById('genre-filter');
  const imdbRatingSelect = document.getElementById('imdb-rating-filter');
  const jellyfinSelect = document.getElementById('jellyfin-filter');
  tabs.append(qualitySelect.parentElement, genreSelect.parentElement, imdbRatingSelect.parentElement, jellyfinSelect.parentElement);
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
  const unknownQuality = '__unknown_quality__';
  const unknownGenre = '__unknown_genre__';
  let selectedQuality = '';
  let selectedGenre = '';
  let selectedImdbRating = '';
  let selectedJellyfin = '';
  let selectedInitial = '';
  let activeIndex = 0;
  let selectedActorInitial = '';
  let currentRoute = {view: 'category', category: 'ALL', actor: '', collection: '', single: false,
    order: 'alphabetical', direction: 'asc', collectionOrder: 'year', actorDirection: 'asc', limit: 300};
  const option = (value, text) => { const node = document.createElement('option'); node.value = value; node.textContent = text; return node; };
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
    const normalized = title.trim().toLocaleUpperCase('es').replaceAll('Ñ', '§').normalize('NFD').replace(/\p{M}/gu, '').replaceAll('§', 'Ñ').replace(/^[^0-9A-ZÑ]+/, '');
    return /^[A-ZÑ]/.test(normalized) ? normalized.charAt(0) : '#';
  };
  const matchesInitial = movie => !selectedInitial || titleInitialForLanguage(movie.title) === selectedInitial;
  const matchesFilters = movie => matchesQuality(movie) && matchesGenre(movie) && matchesImdbRating(movie) && matchesJellyfin(movie) && matchesInitial(movie);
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
          link.textContent = [variant.linkQuality || 'Enlace',variant.method,variant.variant].filter(Boolean).join(' · '); link.title = variant.sourceTitle; row.append(link);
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
  const releaseYearForLanguage = movie => { const match = movie.title.match(/\((\d{4})(?:-\d{4})?\)$/); return match ? Number(match[1]) : 0; };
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
      button.setAttribute('aria-pressed', String(key === order)); button.addEventListener('click', () => navigate({order: key})); controls.append(button);
    }
    for (const [key, text] of [['asc', 'Ascendente'], ['desc', 'Descendente']]) { const button = document.createElement('button'); button.type = 'button'; button.className = 'sort-button sort-direction-button'; button.textContent = text; button.setAttribute('aria-pressed', String(key === direction)); button.addEventListener('click', () => navigate({direction: key})); controls.append(button); }
    for (const initial of ['', '#', ...'ABCDEFGHIJKLMNÑOPQRSTUVWXYZ']) { const button = document.createElement('button'); button.type = 'button'; button.className = 'sort-button'; button.textContent = initial || 'Todas'; button.setAttribute('aria-pressed', String(initial === selectedInitial)); button.addEventListener('click', () => navigate({}, {initial})); initials.append(button); }
    container.append(controls, initials); return container;
  };
  const renderMovieCategoryForLanguage = (name, movies, back = null, order = 'alphabetical', direction = 'asc') => {
    const orderedMovies = sortedMoviesForLanguage(movies, order, direction);
    renderMoviesForLanguage(name, orderedMovies, back, movieSortControls(name, movies, back, order, direction));
  };
  const renderAllForLanguage = (category, order, direction = 'asc') => renderMovieCategoryForLanguage(category.name, category.movies, null, order, direction);
  const initialsForLanguage = name => name.split(/\s+/).map(word => word[0]).join('').slice(0, 2).toUpperCase();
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
    else renderMovieCategoryForLanguage(collection.name, collection.movies, back, currentRoute.order, currentRoute.direction);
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
    button.append(details); button.addEventListener('click', () => navigate({view: 'collection', collection: String(collection.id), order: 'alphabetical', direction: 'asc'})); item.append(button); return item;
  };
  const prepareCollection = collection => { const allMovies = collection.allMovies || collection.movies; return {...collection, allMovies, totalMovies: allMovies.length, availableMovies: allMovies.filter(movie => !movie.missing).length, movies: filtered(allMovies)}; };
  const visibleCollections = collections => collections.map(prepareCollection).filter(collection => collection.movies.length);
  const collectionStartYearForLanguage = collection => collection.movies.map(releaseYearForLanguage).filter(Boolean).sort((left, right) => left - right)[0] || 0;
  const sortedCollectionsForLanguage = (collections, order) => [...collections].sort((left, right) => order === 'year'
    ? collectionStartYearForLanguage(left) - collectionStartYearForLanguage(right) || titleCollator.compare(left.name, right.name)
    : titleCollator.compare(left.name, right.name));
  const collectionSortControls = (category, order) => {
    const controls = document.createElement('div'); controls.className = 'sort-options'; controls.setAttribute('aria-label', 'Orden de Colecciones');
    const label = document.createElement('span'); label.className = 'sort-label'; label.textContent = 'Ordenar por:'; controls.append(label);
    for (const [key, text] of [['alphabetical', 'Alfabético'], ['year', 'Año']]) { const button = document.createElement('button'); button.type = 'button'; button.className = 'sort-button'; button.textContent = text; button.setAttribute('aria-pressed', String(key === order)); button.addEventListener('click', () => navigate({collectionOrder: key})); controls.append(button); }
    return controls;
  };
  const renderSingleCollectionsForLanguage = (category, singleCollections, order = 'year') => { const collections = sortedCollectionsForLanguage(visibleCollections(singleCollections), order), heading = document.createElement('h2'), back = document.createElement('button'), list = document.createElement('ul'); heading.textContent = 'Colecciones de 1 película (' + countFormatter.format(collections.length) + ')'; back.type = 'button'; back.className = 'back-button'; back.textContent = '← Colecciones'; back.addEventListener('click', () => navigate({view: 'collections', single: false, collection: ''})); list.className = 'collection-list'; collections.forEach(collection => list.append(collectionButtonForLanguage(collection))); panel.replaceChildren(heading, back, list); };
  const renderCollectionsForLanguage = (category, order = 'year') => {
    const visible = sortedCollectionsForLanguage(visibleCollections(category.collections), order);
    const editorial = visible.filter(collection => collection.editorial), sagas = visible.filter(collection => !collection.editorial);
    const multiple = sagas.filter(collection => collection.movies.length > 1), single = sagas.filter(collection => collection.movies.length === 1);
    const heading = document.createElement('h2'), list = document.createElement('ul');
    heading.textContent = category.name + ' (' + countFormatter.format(visible.length) + ' colecciones)'; list.className = 'collection-list';
    const nodes = [heading, collectionSortControls(category, order)];
    if (editorial.length) {
      const title = document.createElement('h3'), selections = document.createElement('ul'); title.className = 'collection-section-title'; title.textContent = 'Selecciones'; selections.className = 'collection-list';
      editorial.forEach(collection => selections.append(collectionButtonForLanguage(collection)));
      nodes.push(title, selections);
      const sagasTitle = document.createElement('h3'); sagasTitle.className = 'collection-section-title'; sagasTitle.textContent = 'Sagas'; nodes.push(sagasTitle);
    }
    multiple.forEach(collection => list.append(collectionButtonForLanguage(collection)));
    if (single.length) { const item = document.createElement('li'), button = document.createElement('button'); button.type = 'button'; button.className = 'collection-button'; button.textContent = 'Colecciones de 1 película (' + countFormatter.format(single.length) + ')'; button.addEventListener('click', () => navigate({view: 'collections', single: true})); item.append(button); list.append(item); }
    nodes.push(list); panel.replaceChildren(...nodes);
  };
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
      button.setAttribute('aria-pressed', String(key === direction)); button.addEventListener('click', () => navigate({actorDirection: key, limit: 300})); controls.append(button);
    }
    for (const initial of ['', '#', ...'ABCDEFGHIJKLMNÑOPQRSTUVWXYZ']) {
      const button = document.createElement('button'); button.type = 'button'; button.className = 'sort-button'; button.textContent = initial || 'Todas';
      button.setAttribute('aria-pressed', String(initial === selectedActorInitial)); button.addEventListener('click', () => navigate({limit: 300}, {actorInitial: initial})); initials.append(button);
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
    back.type = 'button'; back.className = 'back-button'; back.textContent = '← Actores'; back.addEventListener('click', () => navigate({view: 'actors', actor: ''}));
    list.className = 'actor-movie-list';
    for (const movie of movies) {
      const details = movie.details, item = document.createElement('li'), content = document.createElement('div'), castPanel = document.createElement('aside'), title = document.createElement('span'), character = document.createElement('span'), links = document.createElement('div');
      item.className = 'actor-movie'; content.className = 'actor-movie-content'; castPanel.className = 'actor-cast-panel'; title.className = 'actor-movie-title'; title.textContent = details.title; content.append(title);
      if (details.posterUrl) { const poster = document.createElement('img'); poster.className = 'actor-movie-poster'; poster.src = details.posterUrl; poster.alt = 'Póster de ' + details.title; poster.loading = 'lazy'; poster.addEventListener('error', () => { const fallback = document.createElement('span'); fallback.className = 'actor-movie-poster-placeholder'; fallback.textContent = 'Sin póster'; poster.replaceWith(fallback); }); item.append(poster); } else { const fallback = document.createElement('span'); fallback.className = 'actor-movie-poster-placeholder'; fallback.textContent = 'Sin póster'; item.append(fallback); }
      if (movie.character) { character.className = 'actor-character'; character.textContent = ' — ' + movie.character; content.append(character); }
      if (details.overview) { const overview = document.createElement('p'); overview.className = 'actor-overview'; overview.textContent = details.overview; content.append(overview); if (details.overviewLanguage) { const language = document.createElement('span'); language.className = 'actor-overview-language'; language.textContent = 'Sinopsis: ' + details.overviewLanguage; content.append(language); } }
      links.className = 'actor-links';
      for (const linkMovie of movie.links) { const link = document.createElement('a'); link.className = 'actor-link club-hd-link'; link.href = linkMovie.url; link.target = '_blank'; link.rel = 'noopener noreferrer'; link.textContent = 'Abrir en Club HD · ' + (linkMovie.linkQuality || 'Enlace') + (linkMovie.method ? ' · '+linkMovie.method : '') + (linkMovie.variant ? ' · '+linkMovie.variant : ''); link.title = linkMovie.sourceTitle; links.append(link); }
      if (details.imdbId) { const imdb = document.createElement('a'); imdb.className = 'actor-link'; imdb.href = 'https://www.imdb.com/title/' + encodeURIComponent(details.imdbId) + '/'; imdb.target = '_blank'; imdb.rel = 'noopener noreferrer'; imdb.textContent = 'IMDb'; links.append(imdb); }
      if (details.trailerYouTubeKey) { const trailer = document.createElement('a'); trailer.className = 'actor-link'; trailer.href = 'https://www.youtube.com/watch?v=' + encodeURIComponent(details.trailerYouTubeKey); trailer.target = '_blank'; trailer.rel = 'noopener noreferrer'; trailer.textContent = 'Tráiler en YouTube'; links.append(trailer); }
      content.append(links);
      const awards = details.awards || [];
      if (awards.length) { const section = document.createElement('section'), label = document.createElement('div'), awardList = document.createElement('ul'); section.className = 'actor-awards'; label.className = 'actor-cast-label'; label.textContent = 'Premios registrados'; awardList.className = 'actor-awards-list'; for (const award of awards) { const awardItem = document.createElement('li'), result = document.createElement('span'); awardItem.className = 'actor-award'; awardItem.textContent = award.body + ' · ' + award.name + ' '; result.className = 'actor-award-result'; result.textContent = award.result === 'WIN' ? 'Ganador' : award.result; awardItem.append(result); awardList.append(awardItem); } section.append(label, awardList); content.append(section); }
      const genres = details.genres || [];
      if (genres.length) { const section = document.createElement('section'), label = document.createElement('div'), genreList = document.createElement('ul'); section.className = 'actor-genres'; label.className = 'actor-cast-label'; label.textContent = 'Géneros'; genreList.className = 'actor-genre-list'; for (const genre of genres) { const genreItem = document.createElement('li'); genreItem.className = 'actor-genre'; genreItem.textContent = genre; genreList.append(genreItem); } section.append(label, genreList); content.append(section); }
      const cast = [...(castByMovie.get(movie.id) || [])].sort((left, right) => left.castOrder - right.castOrder);
      const actorInitials = name => name.split(/ +/).map(part => part[0]).join('').slice(0, 2).toUpperCase();
      const castButton = (member, prominent) => { const castActor = actorById.get(member.id); if (!castActor) return null; const button = document.createElement('button'), name = document.createElement('span'); button.type = 'button'; button.className = prominent ? 'actor-cast-button actor-principal-card' : 'actor-cast-button'; name.className = prominent ? 'actor-principal-name' : ''; name.textContent = member.name + ' (' + countFormatter.format(member.count) + ')'; if (prominent) { if (member.profileImageUrl) { const image = document.createElement('img'); image.className = 'actor-photo'; image.src = member.profileImageUrl; image.alt = 'Retrato de ' + member.name; image.loading = 'lazy'; image.addEventListener('error', () => { const fallback = document.createElement('span'); fallback.className = 'actor-photo-placeholder'; fallback.textContent = actorInitials(member.name); image.replaceWith(fallback); }); button.append(image); } else { const fallback = document.createElement('span'); fallback.className = 'actor-photo-placeholder'; fallback.textContent = actorInitials(member.name); button.append(fallback); } } button.append(name); button.addEventListener('click', () => navigate({view: 'actor', actor: String(castActor.id)})); return button; };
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
    for (const actor of visibleGroups) { const item = document.createElement('li'), button = document.createElement('button'), name = document.createElement('span'), count = document.createElement('span'); button.type = 'button'; button.className = 'actor-button'; name.textContent = actor.name; count.className = 'actor-count'; count.textContent = countFormatter.format(actor.movies.length) + ' películas'; button.append(name, count); button.addEventListener('click', () => navigate({view: 'actor', actor: String(actor.id)})); item.append(button); list.append(item); }
    const nodes = [heading, coverage, actorSortControls(category, direction), list];
    if (visibleGroups.length < groups.length) { const more = document.createElement('button'); more.type = 'button'; more.className = 'back-button'; more.textContent = 'Mostrar ' + countFormatter.format(Math.min(300, groups.length - visibleGroups.length)) + ' más'; more.addEventListener('click', () => navigate({limit: limit + 300})); nodes.push(more); }
    panel.replaceChildren(...nodes);
  };
  const collectionCategory = categories.find(category => category.collections);
  const initials = ['', '#', ...'ABCDEFGHIJKLMNÑOPQRSTUVWXYZ'];
  const defaultRoute = () => ({view: 'category', category: 'ALL', actor: '', collection: '', single: false,
    order: 'alphabetical', direction: 'asc', collectionOrder: 'year', actorDirection: 'asc', limit: 300});
  function categoryRoute(index) {
    const category = categories[index];
    return {...defaultRoute(), category: category.code,
      view: category.actorGroups ? 'actors' : category.collections ? 'collections' : 'category'};
  }
  function routeHash() {
    let path = currentRoute.category === 'ALL' ? '/catalogo' : '/categoria/' + encodeURIComponent(currentRoute.category);
    if (currentRoute.view === 'actors') path = '/actores';
    else if (currentRoute.view === 'actor') path = '/actor/' + encodeURIComponent(currentRoute.actor);
    else if (currentRoute.view === 'collections') path = '/colecciones' + (currentRoute.single ? '/unicas' : '');
    else if (currentRoute.view === 'collection') path = '/coleccion/' + encodeURIComponent(currentRoute.collection);
    const params = new URLSearchParams();
    for (const [name, value] of [['calidad', selectedQuality], ['genero', selectedGenre], ['imdb', selectedImdbRating],
      ['biblioteca', selectedJellyfin], ['inicial', selectedInitial], ['letraActor', selectedActorInitial]]) {
      if (value) params.set(name, value);
    }
    if (currentRoute.order !== 'alphabetical') params.set('orden', currentRoute.order);
    if (currentRoute.direction !== 'asc') params.set('sentido', currentRoute.direction);
    if (currentRoute.collectionOrder !== 'year') params.set('ordenColecciones', currentRoute.collectionOrder);
    if (currentRoute.actorDirection !== 'asc') params.set('sentidoActores', currentRoute.actorDirection);
    if (currentRoute.limit !== 300) params.set('limite', currentRoute.limit);
    if (currentRoute.view === 'collection' && currentRoute.single) params.set('grupo', 'unicas');
    return '#' + path + (params.size ? '?' + params : '');
  }
  function navigate(patch = {}, filters = {}) {
    Object.assign(currentRoute, patch);
    if ('quality' in filters) selectedQuality = filters.quality;
    if ('genre' in filters) selectedGenre = filters.genre;
    if ('rating' in filters) selectedImdbRating = filters.rating;
    if ('library' in filters) selectedJellyfin = filters.library;
    if ('initial' in filters) selectedInitial = filters.initial;
    if ('actorInitial' in filters) selectedActorInitial = filters.actorInitial;
    const hash = routeHash();
    if (location.hash !== hash) location.hash = hash;
  }
  function restoreRoute() {
    const raw = location.hash.replace(/^#/, '') || '/catalogo';
    const separator = raw.indexOf('?');
    const params = new URLSearchParams(separator < 0 ? '' : raw.slice(separator + 1));
    let parts;
    try { parts = (separator < 0 ? raw : raw.slice(0, separator)).split('/').slice(1).map(decodeURIComponent); }
    catch { parts = []; }
    currentRoute = defaultRoute();
    if (parts[0] === 'categoria') {
      const index = categories.findIndex(category => category.code === parts[1]);
      if (index >= 0) currentRoute = categoryRoute(index);
    } else if ((parts[0] === 'actores' || parts[0] === 'actor') && actorCategory) {
      currentRoute.category = actorCategory.code;
      currentRoute.view = 'actors';
      if (parts[0] === 'actor' && actorById.has(Number(parts[1]))) {
        currentRoute.view = 'actor'; currentRoute.actor = String(Number(parts[1]));
      }
    } else if ((parts[0] === 'colecciones' || parts[0] === 'coleccion') && collectionCategory) {
      currentRoute.category = collectionCategory.code;
      currentRoute.view = 'collections';
      currentRoute.single = parts[1] === 'unicas' || params.get('grupo') === 'unicas';
      if (parts[0] === 'coleccion' && collectionCategory.collections.some(collection => String(collection.id) === parts[1])) {
        currentRoute.view = 'collection'; currentRoute.collection = parts[1];
      }
    }
    const validOption = (select, value) => [...select.options].some(option => option.value === value) ? value : '';
    selectedQuality = validOption(qualitySelect, params.get('calidad') || '');
    selectedGenre = validOption(genreSelect, params.get('genero') || '');
    selectedImdbRating = validOption(imdbRatingSelect, params.get('imdb') || '');
    selectedJellyfin = validOption(jellyfinSelect, params.get('biblioteca') || '');
    selectedInitial = initials.includes(params.get('inicial')) ? params.get('inicial') : '';
    selectedActorInitial = initials.includes(params.get('letraActor')) ? params.get('letraActor') : '';
    currentRoute.order = params.get('orden') === 'year' ? 'year' : 'alphabetical';
    currentRoute.direction = params.get('sentido') === 'desc' ? 'desc' : 'asc';
    currentRoute.collectionOrder = params.get('ordenColecciones') === 'alphabetical' ? 'alphabetical' : 'year';
    currentRoute.actorDirection = params.get('sentidoActores') === 'desc' ? 'desc' : 'asc';
    const limit = Number(params.get('limite') || 300);
    currentRoute.limit = Number.isSafeInteger(limit) && limit >= 300 ? Math.min(limit, Math.max(300, actorById.size)) : 300;
    qualitySelect.value = selectedQuality; genreSelect.value = selectedGenre;
    imdbRatingSelect.value = selectedImdbRating; jellyfinSelect.value = selectedJellyfin;
    const canonical = routeHash();
    if (location.hash !== canonical) history.replaceState(history.state, '', canonical);
    activeIndex = categories.findIndex(category => category.code === currentRoute.category);
    const category = categories[activeIndex];
    tabs.querySelectorAll('[role=tab]').forEach(button => button.setAttribute('aria-selected', String(Number(button.dataset.i) === activeIndex)));
    if (currentRoute.view === 'actor') renderActorDetailForLanguage(category, actorById.get(Number(currentRoute.actor)), currentRoute.actorDirection, currentRoute.limit);
    else if (currentRoute.view === 'actors') renderActorsForLanguage(category, currentRoute.actorDirection, currentRoute.limit);
    else if (currentRoute.view === 'collection') {
      const collection = category.collections.find(item => String(item.id) === currentRoute.collection);
      openCollectionForLanguage(prepareCollection(collection), () => navigate({view: 'collections', collection: ''}));
    } else if (currentRoute.view === 'collections' && currentRoute.single) {
      const single = visibleCollections(category.collections).filter(collection => !collection.editorial && collection.movies.length === 1);
      renderSingleCollectionsForLanguage(category, single, currentRoute.collectionOrder);
    } else if (currentRoute.view === 'collections') renderCollectionsForLanguage(category, currentRoute.collectionOrder);
    else if (category.directorGroups) renderDirectorsForLanguage(category);
    else if (category.code === 'ALL') renderAllForLanguage(category, currentRoute.order, currentRoute.direction);
    else renderMovieCategoryForLanguage(category.name, category.movies, null, currentRoute.order, currentRoute.direction);
    document.title = (panel.querySelector('h2')?.textContent || category.name) + ' · MediaBusca ClubHD · V1';
  }
  tabs.querySelectorAll('[role=tab]').forEach(button => button.addEventListener('click', () => {
    const index = Number(button.dataset.i);
    navigate(categoryRoute(index), categories[index].code === 'ALL'
      ? {quality: '', genre: '', rating: '', library: '', initial: ''} : {});
  }));
  const filterChange = filters => navigate(categoryRoute(categories.findIndex(category => category.code === 'ALL')), filters);
  qualitySelect.addEventListener('change', () => filterChange({quality: qualitySelect.value}));
  genreSelect.addEventListener('change', () => filterChange({genre: genreSelect.value}));
  imdbRatingSelect.addEventListener('change', () => filterChange({rating: imdbRatingSelect.value}));
  jellyfinSelect.addEventListener('change', () => filterChange({library: jellyfinSelect.value}));
  window.addEventListener('hashchange', restoreRoute);
  restoreRoute();
  return () => window.removeEventListener('hashchange', restoreRoute);
})();

};
