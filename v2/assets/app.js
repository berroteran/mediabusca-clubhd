window.startCatalogV2 = function() {
  let disposed = false;
  let renderSequence = 0;
  const root = document.querySelector('#app');
  const nav = document.querySelector('#navigation');
  const viewNavigation = document.querySelector('#view-navigation');
  const catalog = window.MediaBusca.chunks.get('bootstrap');
  const manifest = window.MediaBusca.chunks.get('manifest');
  const format = new Intl.NumberFormat('es');
  const collator = new Intl.Collator('es', {sensitivity: 'base', numeric: true});
  const qualitySubtitles = new Map([['720p', 'HD'], ['1080p', 'FULL HD'], ['4K', 'ULTRA HD']]);
  const editionRules = [
    ['Director’s Cut', /\b(?:directors? cut|corte del director|montaje del director)\b/],
    ['Versión de cine', /\b(?:theatrical|version (?:de cine|cinematografica)|corte cinematografico)\b/],
    ['Versión extendida', /\b(?:extended|(?:version|edicion) (?:extendida|ampliada))\b/],
    ['Final Cut', /\bfinal cut\b/],
    ['Super Duper Cut', /\bsuper duper cut\b/],
    ['Edición especial', /\b(?:special edition|edicion especial)\b/],
    ['Remasterizada', /\b(?:remastered|remasterizada|remasterizado|remasterizacion)\b/],
    ['Unrated', /\b(?:unrated|sin clasificacion)\b/],
    ['Sin cortes', /\b(?:uncut|sin cortes)\b/],
    ['Sin censura', /\b(?:uncensored|sin censura)\b/],
    ['Edición IMAX', /\b(?:imax edition|edicion imax)\b/],
  ];
  const formatRules = [
    ['3D H-SBS', /\b3d h sbs\b/],
    ['3D', /\b3d\b/],
    ['BDRemux', /\b(?:bdremux|remux)\b/],
    ['BDRip', /\bbdrip\b/],
    ['BluRay', /\bblu ray\b|\bbluray\b/],
    ['WEB-DL', /\bweb dl\b/],
    ['WEBRip', /\b(?:webrip|web rip)\b/],
    ['HDTV', /\bhdtv\b/],
    ['DVDRip', /\b(?:dvdrip|dvd rip)\b/],
  ];
  const catalogInitials = ['', '#', ...'ABCDEFGHIJKLMNÑOPQRSTUVWXYZ'];
  const catalogPageSize = 48;
  const state = {category: 'ALL', page: 0, initial: '', edition: '', quality: '', genre: '', rating: '', library: ''};
  const movies = Object.values(catalog.movies);
  const directorsById = new Map();
  const directingRoles = {
    'series-director': 'dirección de serie',
    'sequence-director': 'dirección de secuencias',
  };
  for (const movie of movies) {
    for (const credit of movie.directorCredits || []) {
      if (credit.role) continue;
      if (!Number.isInteger(credit.personId) || credit.personId <= 0) continue;
      if (!directorsById.has(credit.personId)) directorsById.set(credit.personId, {
        id: credit.personId, name: credit.name, profileImageUrl: credit.profileImageUrl, movieIds: new Set(),
      });
      const director = directorsById.get(credit.personId);
      director.movieIds.add(Number(movie.id));
      if (!director.profileImageUrl && credit.profileImageUrl) director.profileImageUrl = credit.profileImageUrl;
    }
  }
  const linksByMovie = new Map();
  const publicationInfoByLink = new WeakMap();
  const sourceLinks = movie => linksByMovie.get(Number(movie.id)) || [];
  for (const link of catalog.links) {
    const links = linksByMovie.get(link.movieId) || [];
    links.push(link);
    linksByMovie.set(link.movieId, links);
  }
  const element = (tag, properties = {}, ...children) => {
    const node = document.createElement(tag);
    for (const [name, value] of Object.entries(properties)) {
      if (value == null) continue;
      if (name === 'class') node.className = value;
      else if (name === 'text') node.textContent = value;
      else if (name.startsWith('on')) node.addEventListener(name.slice(2), value);
      else node.setAttribute(name, value);
    }
    node.append(...children.flat().filter(Boolean));
    return node;
  };
  const poster = (url, alt, className = 'poster') => {
    if (!url) return element('div', {class: className + '-placeholder', text: 'Sin imagen'});
    const image = element('img', {class: className, src: url, alt, loading: 'lazy'});
    image.onerror = () => image.replaceWith(element('div', {class: className + '-placeholder', text: 'Sin imagen'}));
    return image;
  };
  const moviePoster = movie => element('a', {
    class: 'movie-poster-link', href: '#/pelicula/' + movie.id,
    'aria-label': 'Ver ficha de ' + movie.title,
  }, poster(movie.posterUrl, 'Póster de ' + movie.title));
  const route = () => location.hash.replace(/^#/, '') || '/catalogo';
  const query = () => new URLSearchParams(route().split('?')[1] || '');
  const shortsRoute = '/catalogo?categoria=SHORT_FILMS';
  const isShortListing = value => {
    const [path, search] = value.split('?');
    return path === '/catalogo' && new URLSearchParams(search).get('categoria') === 'SHORT_FILMS';
  };
  const navigate = value => { location.hash = value; };
  const category = code => catalog.categories.find(item => item.code === code);
  const setView = (...nodes) => {
    if (disposed) return;
    root.replaceChildren(...nodes);
    renderLocation();
  };
  const load = (name, source) => window.MediaBusca.load(name, source);
  const collectionsByMovie = new Map();
  const movieCollectionsRoute = (movieId, collectionId) =>
    '/colecciones?' + (collectionId == null ? '' : 'id=' + encodeURIComponent(collectionId) + '&')
    + 'pelicula=' + encodeURIComponent(movieId);
  let collectionsReady;
  function getCollections() {
    if (!collectionsReady) collectionsReady = load('collections').then(collections => {
      for (const collection of collections) {
        const ids = new Set(collection.members.filter(member => member.movieId && !member.identityPending).map(member => Number(member.movieId)));
        for (const id of ids) {
          if (!catalog.movies[id]) continue;
          if (!collectionsByMovie.has(id)) collectionsByMovie.set(id, []);
          collectionsByMovie.get(id).push(collection);
        }
      }
      return collections;
    });
    return collectionsReady;
  }
  const historyKey = 'mediabusca-v2-navigation:' + location.pathname;
  let trail = {id: crypto.randomUUID(), entries: [route()], index: 0};
  try {
    const saved = JSON.parse(sessionStorage.getItem(historyKey));
    const marker = history.state?.mediaBuscaV2;
    if (saved?.id === marker?.id && Array.isArray(saved.entries)
        && Number.isInteger(marker.index) && saved.entries[marker.index] === route()) {
      trail = {...saved, index: marker.index};
    }
  } catch { /* Navigation remains available when session storage is disabled. */ }
  function saveTrail() {
    try { sessionStorage.setItem(historyKey, JSON.stringify(trail)); } catch { /* Keep the current tab's history in memory. */ }
  }
  function markEntry() {
    history.replaceState({...history.state, mediaBuscaV2: {id: trail.id, index: trail.index}}, '', '#' + route());
    saveTrail();
  }
  markEntry();
  function syncHistory() {
    const marker = history.state?.mediaBuscaV2;
    const currentRoute = route();
    const existingEntry = marker?.id === trail.id && trail.entries[marker.index] === currentRoute;
    const newEntry = !existingEntry && trail.entries[trail.index] !== currentRoute;
    if (existingEntry) {
      trail.index = marker.index;
    } else if (newEntry) {
      trail.entries.splice(trail.index + 1);
      trail.entries.push(currentRoute);
      trail.index = trail.entries.length - 1;
    }
    markEntry();
    return newEntry;
  }
  function replaceRoute(value) {
    trail.entries[trail.index] = value;
    history.replaceState(history.state, '', '#' + value);
    saveTrail();
  }
  function lastListing(path, matches = () => true) {
    for (let i = trail.index; i >= 0; --i) {
      const entry = trail.entries[i];
      if (entry.split('?')[0] === path && matches(entry)) return entry;
    }
    return path;
  }
  const lastCatalogListing = () => lastListing('/catalogo', entry => !isShortListing(entry));
  function renderLocation() {
    const path = route().split('?')[0];
    const catalogRoute = path === '/packs' ? lastCatalogListing() : lastListing('/catalogo');
    const button = (label, text, disabled, action) => element('button', {
      type: 'button', class: 'button', text, title: label, 'aria-label': label, disabled: disabled ? '' : null, onclick: action,
    });
    const controls = element('div', {class: 'history-controls', role: 'group', 'aria-label': 'Historial de V2'},
      button('Atrás', '←', trail.index === 0, () => { if (trail.index > 0) history.back(); }),
      button('Adelante', '→', trail.index + 1 >= trail.entries.length, () => { if (trail.index + 1 < trail.entries.length) history.forward(); }));
    const heading = root.querySelector('h1')?.textContent;
    const crumbs = [{text: 'Catálogo', href: '#' + catalogRoute}];
    if (path.startsWith('/pelicula/')) crumbs.push({text: catalog.movies[path.slice(10)]?.title || 'Película'});
    else if (path.startsWith('/actor/')) crumbs.push({text: 'Actores', href: '#' + lastListing('/actores')}, {text: heading || 'Ficha de actor'});
    else if (path.startsWith('/director/')) {
      const origin = catalog.movies[query().get('pelicula')];
      const director = directorsById.get(Number(path.slice(10)));
      if (origin && director?.movieIds.has(Number(origin.id))) crumbs.push({text: origin.title, href: '#/pelicula/' + origin.id});
      crumbs.push({text: heading || 'Ficha de director'});
    }
    else if (path === '/actores') crumbs.push({text: 'Actores · Inicial ' + (query().get('inicial') || 'A')});
    else if (path === '/jellyfin') crumbs.push({text: 'Lo tengo'});
    else if (path === '/packs') crumbs.push({text: 'Packs'});
    else if (path === '/colecciones') {
      const movieId = query().get('pelicula');
      crumbs.push({text: 'Colecciones', href: '#/colecciones' + (movieId ? '?pelicula=' + encodeURIComponent(movieId) : '')});
      if (query().has('id')) crumbs.push({text: heading || 'Colección'});
      else if (movieId) crumbs.push({text: catalog.movies[movieId]?.title || 'Película'});
    } else if (path === '/directores') crumbs.push({text: 'Obras cumbre'});
    const list = element('ol', {});
    crumbs.forEach((crumb, index) => list.append(element('li', {},
      index === crumbs.length - 1 ? element('span', {'aria-current': 'page', text: crumb.text})
        : element('a', {href: crumb.href, text: crumb.text, 'aria-label': index === 0 ? 'Volver al catálogo' : null}))));
    const collectionsListing = path === '/colecciones' && !query().get('id');
    const showViewNavigation = path !== '/catalogo' && !path.startsWith('/pelicula/') && !collectionsListing;
    viewNavigation.hidden = !showViewNavigation;
    viewNavigation.replaceChildren(...(!showViewNavigation ? []
      : [controls, element('nav', {class: 'breadcrumbs', 'aria-label': 'Ubicación actual'}, list)]));
    document.title = (heading || crumbs.at(-1).text) + ' · Catalogo Club-HD · V2';
  }
  const catalogFields = {category: 'categoria', initial: 'inicial', edition: 'edicion', quality: 'calidad', genre: 'genero', rating: 'imdb', library: 'biblioteca'};
  function readCatalogState() {
    const params = query();
    for (const [field, name] of Object.entries(catalogFields)) state[field] = params.get(name) || (field === 'category' ? 'ALL' : '');
    if (!category(state.category)) state.category = 'ALL';
    if (!catalogInitials.includes(state.initial)) state.initial = '';
    state.page = requestedPage();
  }
  function catalogRouteFor(values) {
    const params = new URLSearchParams();
    for (const [field, name] of Object.entries(catalogFields)) {
      if (values[field] && !(field === 'category' && values[field] === 'ALL')) params.set(name, values[field]);
    }
    if (values.page) params.set('pagina', values.page);
    return '/catalogo' + (params.size ? '?' + params : '');
  }
  function changeCatalog(patch) { navigate(catalogRouteFor({...state, page: 0, ...patch})); }
  function requestedPage() {
    const value = query().get('pagina') || '0';
    const number = Number(value);
    return /^\d+$/.test(value) && Number.isSafeInteger(number) ? number : 0;
  }
  function boundedPage(total, size) {
    const page = Math.min(requestedPage(), Math.max(0, Math.ceil(total / size) - 1));
    if (query().has('pagina') && query().get('pagina') !== String(page)) {
      const params = query();
      if (page) params.set('pagina', page); else params.delete('pagina');
      replaceRoute(route().split('?')[0] + (params.size ? '?' + params : ''));
    }
    return page;
  }
  function listingPage(page) {
    const params = query();
    if (page) params.set('pagina', page); else params.delete('pagina');
    navigate(route().split('?')[0] + (params.size ? '?' + params : ''));
  }
  function pagination(total, size, page, onChange, label) {
    const pages = Math.max(1, Math.ceil(total / size));
    const compact = label.endsWith('inicio');
    const button = (text, symbol, target, disabled) => element('button', {
      class: 'button', type: 'button', text: compact ? symbol : text, title: text, 'aria-label': text, disabled: disabled ? '' : null,
      onclick: () => onChange(target),
    });
    return element('nav', {class: 'pager view-pagination' + (compact ? ' pagination-compact' : ''), 'aria-label': label},
      element('div', {class: 'page-summary', role: 'status'},
        element('strong', {text: 'Página ' + format.format(page + 1) + ' de ' + format.format(pages)}),
        element('span', {class: 'muted', text: total ? 'Mostrando ' + format.format(page * size + 1) + '–' + format.format(Math.min(total, (page + 1) * size)) + ' de ' + format.format(total) : 'Sin resultados'})),
      element('div', {class: 'page-actions'},
        button('« Primera', '«', 0, page === 0), button('← Anterior', '‹', page - 1, page === 0),
        button('Siguiente →', '›', page + 1, page + 1 >= pages), button('Última »', '»', pages - 1, page + 1 >= pages)));
  }
  function linkButtons(links) {
    return publicationLabels(links, true).map(({link, text}) => element('a', {
      class: 'button primary', ...clubDestination(link), title: link.sourceTitle,
      text: 'Abrir en Club HD · ' + text + (link.jellyfinAvailable ? ' (✓ La tengo)' : ''),
    }));
  }
  function renderNavigation() {
    const current = route();
    const shorts = isShortListing(current);
    const item = (label, href, active) => element('a', {class: 'nav-link ' + (active ? 'active' : ''), href, text: label, 'aria-current': active ? 'page' : null});
    nav.replaceChildren(
      item('Catálogo', '#' + lastCatalogListing(), (current.startsWith('/catalogo') && !shorts) || current.startsWith('/pelicula/') || current.startsWith('/director/')),
      item('Cortos', '#' + shortsRoute, shorts),
      item('Packs', '#/packs', current.split('?')[0] === '/packs'),
      item('Lo tengo', '#/jellyfin', current.startsWith('/jellyfin')),
      item('Actores', '#' + lastListing('/actores'), current.startsWith('/actor')),
      item('Colecciones', '#/colecciones', current.startsWith('/colecciones')),
      item('Obras cumbre', '#/directores', current.startsWith('/directores')));
  }
  function filterLabel(label, input, defaultValue = '') {
    const active = input.value !== defaultValue && input.value !== '';
    input.setAttribute('aria-label', label);
    input.setAttribute('aria-description', active ? 'Filtro activo' : 'Sin filtro');
    return element('label', {class: active ? 'filter-active' : null},
      element('span', {class: 'filter-label'}, element('span', {text: label}),
        active && element('span', {class: 'filter-mark', text: '✓', title: 'Filtro activo', 'aria-hidden': 'true'})), input);
  }
  function select(label, values, value, onChange, allLabel = 'Todos') {
    const input = element('select', {onchange: event => onChange(event.target.value)});
    input.append(element('option', {value: '', text: allLabel}), ...values.map(item => element('option', {value: item, text: item})));
    input.value = value;
    return filterLabel(label, input);
  }
  function controls() {
    const categorySelect = element('select', {onchange: event => changeCatalog({category: event.target.value})});
    categorySelect.append(...catalog.categories.map(item => element('option', {value: item.code, text: item.name})));
    categorySelect.value = state.category;
    const qualities = [...new Set(catalog.links.map(link => link.quality).filter(Boolean))].sort(collator.compare);
    const genres = [...new Set(movies.flatMap(movie => movie.genres || []))].sort(collator.compare);
    const reset = field => value => changeCatalog({[field]: value});
    return element('div', {class: 'filters'},
      filterLabel('Categoría', categorySelect, 'ALL'),
      select('Calidad / resolución', qualities, state.quality, reset('quality')),
      select('Ediciones', editionOptions, state.edition, reset('edition'), 'Todas las ediciones'),
      select('Género', genres, state.genre, reset('genre')),
      select('Rating IMDb', ['0–1.9', '2–2.9', '3–3.9', '4–4.9', '5–5.9', '6–6.9', '7–7.9', '8–8.9', '9–10'], state.rating, reset('rating')),
      select('Biblioteca', ['Disponible', 'No disponible'], state.library, reset('library')));
  }
  function matchesLinkFilters(link) {
    return (state.category !== 'SHORT_FILMS' || (link.isCorto && !link.isPack))
      && (!state.quality || link.quality === state.quality)
      && (!state.edition || publicationInfo(link).editions.includes(state.edition));
  }

  function titleInitial(title) {
    const normalized = title.toLocaleUpperCase('es').normalize('NFD')
      .replace(/N\u0303/g, 'Ñ')
      .replace(/\p{M}/gu, '')
      .replace(/^[^\p{L}\p{N}]+/u, '');
    return /^[A-ZÑ]/.test(normalized) ? normalized[0] : '#';
  }

  function visibleMovies() {
    const selected = category(state.category) || category('ALL');
    const allowed = new Set(selected.movieIds.map(Number));
    const linkFilterActive = state.edition || state.quality || state.category === 'SHORT_FILMS';
    return movies.filter(movie => {
      if (!allowed.has(Number(movie.id))) return false;
      if (state.initial && titleInitial(movie.title) !== state.initial) return false;
      const matchingLinks=linkFilterActive?sourceLinks(movie).filter(matchesLinkFilters):sourceLinks(movie);
      if (linkFilterActive && !matchingLinks.length) return false;
      if (state.genre && !(movie.genres || []).includes(state.genre)) return false;
      const available=movie.jellyfinAvailable;
      if (state.library === 'Disponible' && !available) return false;
      if (state.library === 'No disponible' && available) return false;
      if (state.rating) { const [minimum, maximum] = state.rating.split('–').map(Number); if (typeof movie.imdbRating !== 'number' || movie.imdbRating < minimum || movie.imdbRating > maximum) return false; }
      return true;
    }).sort((left, right) => collator.compare(left.title, right.title));
  }
  const clubDestination = link => ({href: link.url, target: '_blank', rel: 'noopener noreferrer'});

  function publicationInfo(link) {
    const cached = publicationInfoByLink.get(link);
    if (cached) return cached;
    const metadata=(link.variant||'').toLowerCase().normalize('NFD').replace(/\p{M}/gu,'').replace(/['’´]/g,'').replace(/[\W_]+/g,' ');
    const editions=editionRules.filter(([,pattern])=>pattern.test(metadata)).map(([label])=>label);
    const info={editions,edition:link.variant||'',format:link.method||''};
    publicationInfoByLink.set(link, info);
    return info;
  }

  const editionOptions = [...new Set(catalog.links.flatMap(link => publicationInfo(link).editions))].sort(collator.compare);

  function publicationLabels(links, includeQuality = false) {
    const entries = links.map(link => {
      const {edition, format} = publicationInfo(link);
      const base = [includeQuality && link.quality, edition || format || link.sourceTitle || 'Club HD'].filter(Boolean);
      return {link, base, edition, format};
    });
    const counts = new Map();
    for (const entry of entries) {
      entry.text = [...entry.base].filter(Boolean).join(' · ');
      counts.set(entry.text, (counts.get(entry.text) || 0) + 1);
    }

    const refinedCounts = new Map();
    for (const entry of entries) {
      if (counts.get(entry.text) > 1 && entry.edition && entry.format) {
        entry.text = [...entry.base, entry.format].filter(Boolean).join(' · ');
      }
      refinedCounts.set(entry.text, (refinedCounts.get(entry.text) || 0) + 1);
    }
    for (const entry of entries) {
      if (refinedCounts.get(entry.text) > 1) {
        const thread = entry.link.url.match(/\.(\d+)\/?$/)?.[1];
        entry.text += ' · ' + (thread ? 'Hilo ' + thread : entry.link.url);
      }
    }
    return entries;
  }

  function qualityLinks(links) {
    if (!links.length) return null;
    const groups = new Map();
    for (const link of links) {
      const label = link.quality || 'Sin calidad';
      if (!groups.has(label)) groups.set(label, []);
      groups.get(label).push(link);
    }

    const badges = [...groups].sort(([left], [right]) => collator.compare(left, right)).map(([label, entries]) => {
      const subtitle = qualitySubtitles.get(label);
      const mark = element('span', {class: 'quality-mark', 'aria-hidden': 'true'},
        element('span', {class: 'quality-resolution', text: label + (entries.some(link => link.jellyfinAvailable) ? ' ✓' : '')}),
        subtitle && element('span', {class: 'quality-subtitle', text: subtitle}));
      if (entries.length === 1) {
        const [link] = entries;
        const {edition} = publicationInfo(link);
        const description = ['Abrir en Club HD', label, edition, link.jellyfinAvailable && 'Disponible en Jellyfin'].filter(Boolean).join(' · ');
        return element('div', {class: 'quality-single'},
          element('a', {class: 'quality-badge', ...clubDestination(link), title: link.sourceTitle || description, 'aria-label': description},
            mark, element('span', {class: 'quality-indicator', 'aria-hidden': 'true', text: '↗'})),
          edition && element('span', {class: 'quality-edition', text: edition}));
      }

      const summary = element('summary', {
        class: 'quality-badge',
        title: 'Elegir enlace de Club HD · ' + label,
        'aria-label': label + ' · ' + entries.length + ' enlaces de Club HD',
      }, mark, element('span', {class: 'quality-count', text: String(entries.length)}),
      element('span', {class: 'quality-indicator', 'aria-hidden': 'true', text: '▾'}));
      const choices = publicationLabels(entries).map(({link, text}) => element('li', {}, element('a', {
        ...clubDestination(link), title: link.sourceTitle, text: text + (link.jellyfinAvailable ? ' · ✓ La tengo' : ''),
      })));
      return element('details', {class: 'quality-group'}, summary, element('ul', {class: 'quality-choices'}, ...choices));
    });
    return element('div', {class: 'quality-links', role: 'group', 'aria-label': 'Calidades en Club HD'}, ...badges);
  }
  function ownershipBanner(movie) {
    return movie.jellyfinAvailable && element('div', {
      class: 'ownership-banner', title: 'Película disponible en mi biblioteca de Jellyfin',
    }, element('span', {class: 'ownership-check', 'aria-hidden': 'true', text: '✓'}),
      element('span', {text: 'YA LA TENGO'}));
  }

  const shortRuntime = movie => movie.isShort && movie.runtimeMinutes > 0 ? movie.runtimeMinutes : null;
  const runtimeLabel = (minutes, className) => element('time', {
    class: className, datetime: 'PT' + minutes + 'M', title: 'Duración', text: format.format(minutes) + ' min',
  });

  function movieCard(movie, character, links = sourceLinks(movie)) {
    const genres = (movie.genres || []).slice(0, 3).map(genre => element('span', {class: 'chip', text: genre}));
    const rating = movie.imdbRating != null && element('span', {class: 'chip', text: 'IMDb ' + movie.imdbRating.toFixed(1)});
    const minutes = shortRuntime(movie);
    const collections = collectionsByMovie.get(Number(movie.id)) || [];
    const collectionsUrl = movieCollectionsRoute(movie.id, collections.length === 1 ? collections[0].id : null);
    const actions = element('div', {class: 'card-actions'},
      element('button', {class: 'button card-detail', type: 'button', text: 'Ver ficha',
        'aria-label': 'Ver ficha de ' + movie.title, onclick: () => navigate('/pelicula/' + movie.id)}),
      collections.length > 0 && element('a', {class: 'button card-collections', href: '#' + collectionsUrl,
        text: 'Colecciones', title: 'Ver colecciones de esta película', 'aria-label': 'Ver colecciones de ' + movie.title}));
    return element('article', {class: 'movie-card' + (movie.jellyfinAvailable ? ' is-owned' : '')},
      moviePoster(movie),
      ownershipBanner(movie),
      element('div', {class: 'card-body'},
        element('h3', {text: movie.title}),
        character && element('p', {class: 'muted', text: character}),
        qualityLinks(links),
        element('div', {class: 'chips'}, ...genres, rating, minutes && runtimeLabel(minutes, 'chip short-runtime')),
        actions));
  }
  function catalogInitialFilter() {
    return element('div', {class: 'catalog-initials', role: 'group', 'aria-label': 'Filtrar por inicial'},
      ...catalogInitials.map(initial => element('button', {
        type: 'button',
        class: 'button',
        text: initial || 'Todas',
        title: initial === '#' ? 'Títulos numéricos y otras iniciales' : null,
        'aria-pressed': String(initial === state.initial),
        onclick: () => {
          if (initial === state.initial) return;
          changeCatalog({initial});
        },
      })));
  }

  function renderCatalog() {
    readCatalogState();
    const result = visibleMovies();
    state.page = boundedPage(result.length, catalogPageSize);
    const start = state.page * catalogPageSize;
    const shown = result.slice(start, start + catalogPageSize);
    const selected = category(state.category);
    const header = element('section', {class: 'catalog-header', 'aria-label': 'Filtros del catálogo'},
      element('h1', {class: 'visually-hidden', text: (state.category === 'ALL' ? 'Catálogo' : selected?.name || 'Catálogo') + ' · ' + format.format(result.length) + ' películas'}),
      controls());
    const cards = shown.map(movie => {
      const links = sourceLinks(movie);
      return movieCard(movie, null, state.edition || state.quality || state.category === 'SHORT_FILMS' ? links.filter(matchesLinkFilters) : links);
    });
    const content = cards.length ? element('div', {class: 'grid movie-grid'}, ...cards)
      : element('p', {class: 'empty', text: 'No hay películas que coincidan con los filtros.'});
    const pager = position => pagination(result.length, catalogPageSize, state.page,
      page => changeCatalog({page}), 'Páginas del catálogo · ' + position);
    const tools = element('div', {class: 'catalog-tools'}, catalogInitialFilter(), pager('inicio'));
    setView(header, tools, content, pager('final'));
  }
  function castSections(members) {
    if (!members.length) {
      return [element('section', {class: 'section'},
        element('h2', {text: 'Reparto registrado'}),
        element('p', {class: 'muted', text: 'Sin reparto registrado.'}))];
    }

    const principal = [];
    const remaining = [];
    for (const member of members) {
      // Las primeras ocho posiciones de los créditos son el reparto principal.
      const {castOrder} = member;
      const isPrincipal = Number.isInteger(castOrder) && castOrder >= 0 && castOrder < 8;
      const group = isPrincipal ? principal : remaining;
      const character = member.character?.trim();
      const credit = isPrincipal
        ? element('span', {class: 'main-cast-credit'},
          element('strong', {text: member.name}),
          character && element('span', {class: 'main-cast-character', text: character}))
        : element('span', {text: member.character ? member.name + ' — ' + member.character : member.name});
      group.push(element('a', {class: 'person-card', href: '#/actor/' + member.actorId},
        poster(member.profileImageUrl, 'Retrato de ' + member.name, 'person'), credit));
    }

    return [
      ['Reparto principal', principal, 'main-cast'],
      ['Resto del reparto', remaining],
    ].filter(([, cards]) => cards.length).map(([heading, cards, className]) => element('section', {class: 'section' + (className ? ' ' + className : '')},
      element('h2', {text: heading}),
      element('div', {class: 'cast-grid'}, ...cards)));
  }

  let localImdbTitles;
  function loadLocalImdbTitles() {
    if (!localImdbTitles) {
      localImdbTitles = new Promise(resolve => {
        const script = document.createElement('script');
        script.src = '../private/imdb-titles.js';
        script.onload = () => resolve(window.MediaBuscaImdbTitles);
        script.onerror = () => resolve(undefined);
        document.head.append(script);
      });
    }
    return localImdbTitles;
  }

  async function renderMovie(id) {
    const requestedRoute = route();
    const movie = catalog.movies[id]; if (!movie) return setView(element('p', {class: 'empty', text: 'Película no encontrada.'}));
    const name = 'movies-' + (Number(id) % manifest.movieChunkCount);
    const [chunk, imdbTitles] = await Promise.all([
      load(name, 'data/' + name + '.js'),
      location.protocol === 'file:' && movie.imdbId &&
        (movie.matchStatus === 'MATCHED' || movie.matchStatus === 'IDENTIFIED_IMDB_ONLY')
        ? loadLocalImdbTitles()
        : undefined,
    ]);
    if (disposed || requestedRoute !== route()) return;
    const detail = chunk.movies[id] || {};
    const [spanish, english, imdbOriginal] = imdbTitles?.[movie.imdbId] || [];
    const heading = english || spanish || movie.canonicalTitle;
    const spanishSubtitle = english && spanish && english.toLocaleLowerCase('en') !== spanish.toLocaleLowerCase('es')
      ? spanish : null;
    const originalTitle = imdbOriginal || movie.originalTitle?.trim();
    const releaseLabel = movie.releaseLabel?.trim() || movie.year;
    const minutes = shortRuntime(movie);
    const imdb = movie.imdbId && element('a', {class: 'button detail-external detail-imdb', href: 'https://www.imdb.com/title/' + movie.imdbId + '/', target: '_blank', rel: 'noopener noreferrer'},
      element('span', {class: 'imdb-icon', 'aria-hidden': 'true', text: 'IMDB'}),
      element('span', {text: 'Ver en IMDB'}));
    const tmdb = movie.tmdbId && element('a', {class: 'button detail-external detail-tmdb', href: 'https://www.themoviedb.org/movie/' + movie.tmdbId, target: '_blank', rel: 'noopener noreferrer', title: 'Ficha en The Movie Database'},
      element('span', {text: 'Ver en TMDB'}));
    const trailer = detail.trailerYouTubeKey && element('a', {class: 'button detail-external detail-youtube', href: 'https://www.youtube.com/watch?v=' + detail.trailerYouTubeKey, target: '_blank', rel: 'noopener noreferrer'},
      element('span', {class: 'youtube-icon', 'aria-hidden': 'true'}),
      element('span', {text: 'Tráiler en YouTube'}));
    const ratings = [];
    if (Number.isFinite(movie.imdbRating)) {
      ratings.push(element(movie.imdbId ? 'a' : 'div', {
        class: 'detail-rating rating-imdb',
        ...(movie.imdbId && {href: imdb.href, target: '_blank', rel: 'noopener noreferrer'}),
        'aria-label': 'Puntaje IMDB: ' + movie.imdbRating.toFixed(1) + ' de 10',
      }, element('span', {class: 'rating-label', text: 'IMDB'}),
      element('span', {class: 'rating-number'}, element('span', {class: 'rating-star', 'aria-hidden': 'true', text: '★'}),
        element('strong', {text: movie.imdbRating.toFixed(1)}), element('span', {class: 'rating-scale', text: '/10'}))));
    }
    if (Number.isFinite(movie.tmdbRating)) {
      const percentage = Math.round(movie.tmdbRating * 10);
      ratings.push(element(movie.tmdbId ? 'a' : 'div', {
        class: 'detail-rating rating-tmdb',
        ...(movie.tmdbId && {href: tmdb.href, target: '_blank', rel: 'noopener noreferrer'}),
        title: movie.tmdbRatingDate ? 'Puntuación TMDB registrada el ' + movie.tmdbRatingDate : 'Puntuación de usuarios de TMDB',
        'aria-label': 'Puntuación de usuarios de TMDB: ' + percentage + ' por ciento',
      }, element('span', {class: 'rating-label', text: 'TMDB'}),
      element('span', {class: 'tmdb-score-ring', style: '--score:' + percentage + '%;--score-color:' + (percentage >= 70 ? '#21d07a' : percentage >= 40 ? '#d2d531' : '#db2360')},
        element('strong', {text: percentage + '%'}))));
    }
    const genres = (movie.genres || []).map(genre => element('a', {
      class: 'chip genre-link', href: '#' + catalogRouteFor({genre}),
      'aria-label': 'Ver películas de género ' + genre, text: genre,
    }));
    const directorNames = (movie.directorCredits || []).length
      ? movie.directorCredits.map(credit => credit.role
        ? element('span', {class: 'director-name', text: credit.name + ' (' + (directingRoles[credit.role] || credit.role) + ')'})
        : element('a', {
          class: 'director-name director-link', href: '#/director/' + credit.personId + '?pelicula=' + movie.id,
          title: 'Ver películas dirigidas por ' + credit.name, text: credit.name,
        }))
      : (movie.directors || []).map(name => element('span', {class: 'director-name', text: name}));
    const collections = collectionsByMovie.get(Number(movie.id)) || [];
    const metadata = element('table', {
      class: 'detail-metadata',
      'aria-label': collections.length ? 'Dirección, guion, géneros, premios y colecciones' : 'Dirección, guion, géneros y premios',
    },
      element('tbody', {},
        element('tr', {},
          element('th', {scope: 'row', text: 'Dirección'}),
          element('td', {}, ...(directorNames.length ? directorNames : ['Sin dirección registrada.']))),
        element('tr', {},
          element('th', {scope: 'row', text: 'Guion'}),
          element('td', {text: (movie.writers || []).join(' · ') || 'Sin guionistas registrados.'})),
        element('tr', {},
          element('th', {scope: 'row', text: 'Géneros'}),
          element('td', {}, genres.length ? element('div', {class: 'chips'}, ...genres) : element('span', {class: 'muted', text: 'Sin géneros registrados.'}))),
        element('tr', {},
          element('th', {scope: 'row', text: 'Premios'}),
          element('td', {}, window.renderMovieAwards(detail.awards))),
        collections.length > 0 && element('tr', {},
          element('th', {scope: 'row', text: collections.length === 1 ? 'Colección' : 'Colecciones'}),
          element('td', {}, element('ul', {class: 'detail-collection-links', role: 'list'},
            ...collections.map(collection => element('li', {}, element('a', {
              href: '#' + movieCollectionsRoute(movie.id, collection.id),
              text: collection.name,
            }))))))));
    setView(element('article', {class: 'movie-detail'},
      element('aside', {class: 'detail-sidebar', 'aria-label': 'Póster y ficha técnica'},
        element('div', {class: 'detail-poster'}, moviePoster(movie),
          movie.jellyfinAvailable && element('span', {class: 'poster-ownership'},
            element('span', {class: 'ownership-check', 'aria-hidden': 'true', text: '✓'}),
            element('span', {text: 'La tengo'}))),
        metadata),
      element('div', {class: 'detail-body'},
        element('header', {class: 'detail-heading'},
          element('div', {class: 'detail-title'}, element('h1', {text: heading}),
            spanishSubtitle && element('p', {class: 'detail-spanish-title', text: spanishSubtitle}),
            originalTitle && element('p', {class: 'detail-original-title'}, 'Título original: ',
              element('bdi', {text: originalTitle}))),
          (releaseLabel || minutes || ratings.length > 0) && element('div', {class: 'detail-facts'},
            releaseLabel && element('div', {class: 'detail-release'},
              element('span', {class: 'rating-label', text: 'Año'}),
              element('strong', {class: 'rating-number', text: releaseLabel})),
            minutes && element('div', {class: 'detail-release'},
              element('span', {class: 'rating-label', text: 'Duración'}),
              element('strong', {}, runtimeLabel(minutes, 'rating-number short-runtime'))),
            ratings.length > 0 && element('div', {class: 'detail-ratings', role: 'group', 'aria-label': 'Calificaciones'}, ...ratings))),
        element('p', {class: 'detail-overview', text: detail.overview || 'Sin sinopsis registrada.'}),
        (imdb || tmdb || trailer) && element('div', {class: 'link-list detail-info-links', role: 'group', 'aria-label': 'Información y tráiler'}, imdb, tmdb, trailer),
        element('section', {class: 'detail-club-options', 'aria-labelledby': 'club-options-heading'},
          element('h2', {id: 'club-options-heading', text: 'Opciones en Club HD'}),
          element('div', {class: 'link-list'}, ...linkButtons(detail.links || []))),
        ...castSections(detail.cast || []),
        (english || spanish || imdbOriginal) &&
          element('footer', {class: 'detail-title-source'}, 'Information courtesy of ',
          element('a', {href: 'https://www.imdb.com', target: '_blank', rel: 'noopener noreferrer', text: 'IMDb'}),
          '. Used with permission.'))));
  }
  async function actorData(id) { const initial = catalog.actorLookup[id]; if (!initial) return null; const chunk = await load('actors-' + initial, 'data/actors-' + initial + '.js'); return (chunk.actors || []).find(actor => String(actor.id) === String(id)) || null; }
  async function renderActors() {
    const requestedRoute = route();
    const initial = query().get('inicial') || 'A';
    const chunk = await load('actors-' + initial, 'data/actors-' + initial + '.js');
    if (disposed || requestedRoute !== route()) return;
    const actors = chunk.actors || [];
    const page = boundedPage(actors.length, 300);
    const buttons = Object.keys(catalog.actorInitialCounts).sort(collator.compare).map(letter => element('a', {
      class: 'button ' + (letter === initial ? 'primary' : ''),
      href: '#/actores?inicial=' + encodeURIComponent(letter),
      text: letter + ' (' + format.format(catalog.actorInitialCounts[letter]) + ')',
      'aria-current': letter === initial ? 'page' : null,
    }));
    const pager = position => pagination(actors.length, 300, page, listingPage, 'Páginas de actores · ' + position);
    setView(element('h1', {text: 'Actores · ' + initial + ' (' + format.format(actors.length) + ')'}),
      element('div', {class: 'toolbar'}, ...buttons), pager('inicio'),
      element('div', {class: 'collection-list'}, ...actors.slice(page * 300, (page + 1) * 300).map(actor => element('a', {
        class: 'collection-card', href: '#/actor/' + actor.id}, poster(actor.profileImageUrl, 'Retrato de ' + actor.name),
        element('div', {}, element('h3', {text: actor.name}), element('p', {class: 'muted', text: format.format(actor.movies.length) + ' películas'}))))),
      pager('final'));
  }
  async function renderActor(id) {
    const requestedRoute = route();
    const actor = await actorData(id);
    if (disposed || requestedRoute !== route()) return;
    if (!actor) return setView(element('p', {class: 'empty', text: 'Actor no encontrado.'}));
    const cards = actor.movies.map(credit => ({movie: catalog.movies[credit.movieId], character: credit.character})).filter(item => item.movie);
    setView(element('a', {class: 'button', href: '#' + lastListing('/actores'), text: '← Volver a actores'}),
      element('article', {class: 'actor-profile'}, poster(actor.profileImageUrl, 'Retrato de ' + actor.name),
        element('div', {}, element('h1', {text: actor.name}), element('p', {class: 'muted', text: format.format(cards.length) + ' películas registradas en Club HD'}),
          element('p', {class: 'muted', text: 'Datos biográficos pendientes de enriquecimiento verificable.'}),
          element('h2', {text: 'Filmografía disponible'}), element('div', {class: 'grid'}, ...cards.map(item => movieCard(item.movie, item.character))))));
  }
  function renderJellyfin() {
    const available = movies.filter(movie => movie.jellyfinAvailable).sort((left, right) => collator.compare(left.title, right.title));
    const page = boundedPage(available.length, 48);
    const pager = position => pagination(available.length, 48, page, listingPage, 'Páginas de Lo tengo · ' + position);
    setView(element('h1', {text: 'Lo tengo (' + format.format(available.length) + ' películas)'}), pager('inicio'),
      element('div', {class: 'grid movie-grid'}, ...available.slice(page * 48, (page + 1) * 48).map(movie => movieCard(movie))), pager('final'));
  }
  // Review against the saved publication title or URL, using local collection members
  // only when the published years and count match. Pixar's titles come from the
  // overview of movie 3862, which lists the shorts in the linked second volume.
  const packContents = {
    1807: {description: 'Segundo volumen de cortometrajes de Pixar.', titles: [
      'Tu amiga la rata', 'Presto', 'BURN-E', 'Parcialmente nublado', 'La misión especial de Dug', 'George y A.J.',
      'Día y noche', 'Vacaciones en Hawái', 'Air Mate', 'Pequeño gran Buzz', 'Mate viaja en el tiempo', 'La luna',
    ]},
    2539: {description: 'Dos especiales animados navideños.', titles: ['Prep & Landing', 'Prep & Landing: Naughty vs. Nice']},
    25150: {description: 'Duología de comedia criminal.', titles: ['Horrible Bosses (2011)', 'Horrible Bosses 2 (2014)']},
    29510: {description: 'Trilogía estadounidense de terror de The Ring.', titles: ['The Ring (2002)', 'The Ring Two (2005)', 'Rings (2017)']},
    29522: {description: 'Dos comedias sobre la mafia.', titles: ['Analyze This (1999)', 'Analyze That (2002)']},
    30616: {description: 'Trilogía de terror de I Spit on Your Grave.', titles: [
      'I Spit on Your Grave (2010)', 'I Spit on Your Grave 2 (2013)', 'I Spit on Your Grave III: Vengeance Is Mine (2015)',
    ]},
  };
  function packDescription(title) {
    const count = title.match(/\b(\d+)\s+(?:movies|películas)\b/i);
    if (count) return 'El título indica ' + format.format(Number(count[1])) + ' películas.';
    if (/\b(?:short films?|cortos|cortometrajes)\b/i.test(title)) return 'Recopilación de cortometrajes.';
    if (/\b(?:duología|duology)\b/i.test(title)) return 'Publicación anunciada como duología.';
    if (/\b(?:trilogía|trilogy)\b/i.test(title)) return 'Publicación anunciada como trilogía.';
    if (/\bsaga\b/i.test(title)) return 'Películas agrupadas de una saga.';
    return '';
  }
  async function renderPacks() {
    const requestedRoute = route();
    const packs = await load('packs');
    if (disposed || requestedRoute !== route()) return;
    const cards = [...packs].sort((a, b) => collator.compare(a.title, b.title)).map(pack => {
      const threadId = pack.url.match(/^https?:\/\/(?:www\.)?club-hd\.com\/threads\/(?:[^/?#]+\.)?(\d+)(?:[/?#]|$)/i)?.[1];
      const content = packContents[threadId];
      const description = content?.description || packDescription(pack.title || '');
      const details = content ? element('details', {},
        element('summary', {text: 'Títulos identificados (' + format.format(content.titles.length) + ')'}),
        element('ul', {}, ...content.titles.map(title => element('li', {text: title}))))
        : description && element('small', {class: 'muted', text: 'Títulos por verificar'});
      const formatLabel = [pack.quality, pack.method].filter(Boolean).join(' · ');
      const title = pack.title || 'Pack de Club HD';
      return element('article', {class: 'pack-card'},
        element('h2', {text: title}),
        element('p', {class: 'muted', text: description || 'Contenido por verificar'}),
        details,
        element('div', {class: 'pack-actions'},
          element('a', {class: 'button secondary', ...clubDestination(pack), text: 'Abrir en Club HD', 'aria-label': 'Abrir ' + title + ' en Club HD'}),
          formatLabel && element('span', {class: 'muted', text: formatLabel})));
    });
    setView(element('h1', {text: 'Packs (' + format.format(packs.length) + ')'}),
      cards.length ? element('div', {class: 'pack-list'}, ...cards) : element('p', {class: 'empty', text: 'No hay packs registrados.'}));
  }
  async function renderCollections() {
    const requestedRoute = route();
    const collections = await getCollections();
    if (disposed || requestedRoute !== route()) return;
    const movieId = query().get('pelicula');
    const movie = movieId ? catalog.movies[movieId] : null;
    if (movieId && !movie) return setView(element('p', {class: 'empty', text: 'Película no encontrada.'}));
    const related = movieId ? collectionsByMovie.get(Number(movieId)) || [] : collections;
    const listRoute = '/colecciones' + (movieId ? '?pelicula=' + encodeURIComponent(movieId) : '');
    const source = collection => element('a', {class:'muted',href:collection.sourceUrl,target:'_blank',rel:'noopener noreferrer',
      text:'Fuente: '+(collection.sourceLabel||'TMDb')+(collection.edition?' · '+collection.edition:'')});
    const id = query().get('id');
    if (id) {
      const current = related.find(item=>String(item.id)===id);
      if (!current) return setView(element('p',{class:'empty',text:'Colección no encontrada.'}));
      const cards=current.members.map(member=>{
        const selection=member.selectionLabel&&element('span',{class:'chip',text:member.selectionLabel});
        let card;
        if(member.movieId&&catalog.movies[member.movieId]) card=movieCard(catalog.movies[member.movieId]);
        else {
          const label=member.identityPending?'Por identificar':'Falta: No está en ClubHD';
          card=element('article',{class:'movie-card'},element('div',{class:'poster-placeholder',text:label}),
            element('div',{class:'card-body'},element('h3',{text:member.title+(member.year?' ('+member.year+')':'')}),
              element('span',{class:'chip',text:label}),member.identityReason&&element('p',{class:'muted',text:member.identityReason})));
        }
        const body=card.querySelector('.card-body');
        if(selection)body.append(selection);
        if(member.memberSourceUrl)body.append(element('a',{href:member.memberSourceUrl,target:'_blank',rel:'noopener noreferrer',text:'Ficha oficial'}));
        return card;
      });
      const review=current.formatReview||[];
      const reviewPanel=review.length&&element('details',{class:'section'},
        element('summary',{text:'Formato por confirmar ('+review.length+')'}),
        element('p',{class:'muted',text:'Fichas conservadas para revisión; no se cuentan como películas.'}),
        element('ul',{},...review.map(member=>element('li',{},element('a',{href:member.memberSourceUrl,target:'_blank',rel:'noopener noreferrer',text:member.title+(member.year?' ('+member.year+')':'')})))));
      return setView(element('a',{class:'button',text:'← Colecciones',href:'#' + listRoute}),
        element('h1',{text:current.name+' ('+current.members.filter(item=>item.movieId).length+'/'+current.members.length+')'}),
        source(current),element('div',{class:'grid' + (current.members.length > 5 ? ' collection-grid-compact' : '')},...cards),reviewPanel);
    }
    setView(element('h1',{text:(movie ? 'Colecciones de ' + movie.title : 'Colecciones') + ' ('+format.format(related.length)+')'}),
      related.length ? element('div',{class:'collection-list'},...related.map(item=>element('a',{
        class:'collection-card',href:'#/colecciones?id='+encodeURIComponent(item.id)+(movieId ? '&pelicula=' + encodeURIComponent(movieId) : '')},poster(item.posterUrl,'Póster de '+item.name),
        element('div',{},element('h3',{text:item.name}),element('p',{class:'muted',text:item.members.filter(member=>member.movieId).length+'/'+item.members.length+' películas disponibles'}),
          element('small',{class:'muted',text:'Fuente: '+(item.sourceLabel||'TMDb')})))))
        : element('p', {class:'empty', text:'No hay colecciones registradas para esta película.'}));
  }
  function renderDirector(id) {
    const director = /^[1-9]\d*$/.test(id) && directorsById.get(Number(id));
    if (!director) return setView(element('p', {class: 'empty', text: 'Director no encontrado.'}));
    const filmography = [...director.movieIds].map(movieId => catalog.movies[movieId])
      .filter(Boolean).sort((a, b) => b.year - a.year || collator.compare(a.title, b.title));
    const origin = catalog.movies[query().get('pelicula')];
    const returnMovie = origin && director.movieIds.has(Number(origin.id));
    setView(element('a', {
      class: 'button director-return', href: '#' + (returnMovie ? '/pelicula/' + origin.id : lastListing('/catalogo')),
      text: returnMovie ? '← Volver a ' + origin.title : '← Volver al catálogo',
    }), element('article', {class: 'actor-profile director-profile'},
      poster(director.profileImageUrl, 'Retrato de ' + director.name),
      element('div', {}, element('h1', {text: director.name}),
        element('p', {class: 'muted', text: format.format(filmography.length) + ' películas dirigidas en el catálogo'}))),
    element('section', {class: 'director-filmography'},
      element('h2', {text: 'Filmografía disponible'}),
      element('div', {class: 'grid movie-grid'}, ...filmography.map(movie => movieCard(movie)))));
  }
  async function renderDirectors() { const requestedRoute = route(); const groups = await load('directors', 'data/directors.js'); if (disposed || requestedRoute !== route()) return; setView(element('h1', {text: 'Obras cumbre de sus directores'}), element('div', {class: 'collection-list'}, ...groups.map(group => element('article', {class: 'collection-card'}, poster(group.profileImageUrl, 'Retrato de ' + group.director), element('div', {}, element('h3', {text: group.director}), element('div', {class: 'chips'}, ...group.movieIds.map(id => element('a', {class: 'chip', href: '#/pelicula/' + id, text: catalog.movies[id]?.title || String(id)})))))))); }
  async function render() {
    const sequence = ++renderSequence;
    const newEntry = syncHistory();
    renderNavigation();
    renderLocation();
    root.setAttribute('aria-busy', 'true');
    const requestedRoute = route();
    try {
      await getCollections();
      if (disposed || sequence !== renderSequence) return;
      const path = route().split('?')[0];
      if (path === '/catalogo' || !path) {
        renderCatalog();
        if (newEntry && isShortListing(requestedRoute)) window.scrollTo(0, 0);
      }
      else if (path === '/jellyfin') renderJellyfin();
      else if (path === '/packs') {
        await renderPacks();
        if (newEntry && !disposed && sequence === renderSequence && requestedRoute === route()) window.scrollTo(0, 0);
      }
      else if (path === '/actores') await renderActors();
      else if (path.startsWith('/actor/')) {
        await renderActor(path.slice(7));
        if (newEntry && !disposed && sequence === renderSequence && requestedRoute === route()) window.scrollTo(0, 0);
      }
      else if (path.startsWith('/director/')) renderDirector(path.slice(10));
      else if (path === '/colecciones') await renderCollections();
      else if (path === '/directores') await renderDirectors();
      else if (path.startsWith('/pelicula/')) await renderMovie(path.slice(10));
      else { replaceRoute('/catalogo'); renderCatalog(); }
    } catch (error) {
      if (disposed || requestedRoute !== route()) return;
      console.error(error);
      setView(element('p', {class: 'empty', text: 'No se pudo cargar esta vista. ' + error.message}));
    } finally {
      if (!disposed && sequence === renderSequence) {
        root.setAttribute('aria-busy', 'false');
      }
    }
  }
  window.addEventListener('hashchange', render);
  const ready = render();
  const dispose = () => { disposed = true; window.removeEventListener('hashchange', render); };
  dispose.ready = ready;
  return dispose;
};
