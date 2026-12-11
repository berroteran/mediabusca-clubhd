(() => {
  // Editorial observations by thread. The published catalog selects the rows.
  const reviews = [
    {threads: [27024], imdb: 'tt11639062', imdbContext: 'Miniserie original', note: 'Mantener como película. Prime Video distribuye el montaje de 2022 de 136 min. El IMDb identifica la miniserie de 2021.'},
    {threads: [26355], note: 'Reclasificar como extra. Dura 5 min y sigue sin IMDb propio identificado.'},
    {threads: [23766], imdb: 'tt13597388', note: 'Reclasificar como especial de TV de Bia.'},
    {threads: [16518], imdb: 'tt0142245', note: 'Reclasificar como especial de TV de Dragon Ball Z, dedicado a Bardock.'},
    {threads: [16707], imdb: 'tt6979738', imdbContext: 'Edición sin confirmar', note: 'Reclasificar como recopilación. El foro informa 2012 y 85 min. El IMDb declarado registra un video de 2011 de 70 min.'},
    {threads: [33044], imdb: 'tt0340477', note: 'Reclasificar como miniserie de 2003.'},
    {threads: [24332], imdb: 'tt0099864', note: 'Reclasificar como miniserie de 1990. La ficha actual apunta a Strike It Rich.'},
    {threads: [27226], imdb: 'tt21599874', note: 'Reclasificar como OVA. IMDb identifica el video de 24 min en 2021. El foro indica 2022.'},
    {threads: [24511, 24850], imdb: 'tt14602326', note: 'Reclasificar como especial de TV. Ambas variantes corresponden a la misma obra.'},
    {threads: [27478], imdb: 'tt21970564', note: 'Reclasificar como especial animado. IMDb identifica la miniserie y Netflix publica el montaje de 64 min.'},
    {threads: [1943], imdb: 'tt0203082', note: 'Reclasificar como serie de OVA. El hilo incluye los cuatro episodios.'},
    {threads: [23403], imdb: 'tt0805448', note: 'Reclasificar como serie de OVA. El ID corresponde al arco de 2002–2008.'},
    {threads: [7132], imdb: 'tt3845232', note: 'Reclasificar como episodio especial de Sherlock. El IMDb del foro identifica el episodio. TMDb tiene una ficha separada con otro ID.'},
    {threads: [28454], note: 'Mantener como película. El largometraje peruano está identificado en TMDb (490007), con el IMDb vacío.'},
    {threads: [25010], imdb: 'tt2250192', note: 'Reclasificar como temporada de serie. El hilo publica la primera temporada y el IMDb identifica la serie.'},
    {threads: [13662], imdb: 'tt7235270', note: 'Reclasificar como premiación. Es la ceremonia de 2018.'},
    {threads: [28463], imdb: 'tt20231352', note: 'Reclasificar como premiación. Es la ceremonia de 2023.'},
    {threads: [34661], imdb: 'tt33552770', note: 'Reclasificar como premiación. Es la ceremonia de 2025.'},
    {threads: [30762], imdb: 'tt28863512', note: 'Reclasificar como especial de TV.'},
    {threads: [27778], imdb: 'tt13623136', note: 'Reclasificar como especial de TV.'},
    {threads: [23243], imdb: 'tt11268354', imdbContext: 'Miniserie original', note: 'Categoría por decidir. El montaje de 58 min se distribuye como película y el IMDb identifica la miniserie original.'},
    {threads: [17024], imdb: 'tt4164468', imdbContext: 'Ficha de la Parte II', note: 'Mantener como película. IMDb menciona el corte internacional de 154 min en la ficha de la Parte II. TMDb (1276259) separa el corte completo y no tiene IMDb asociado.'},
  ];

  const reviewByThread = new Map(reviews.flatMap(review => review.threads.map(thread => [thread, review])));
  const status = document.querySelector('#pending-status');
  const table = document.querySelector('#pending-table');
  const body = document.querySelector('#pending-rows');
  const collator = new Intl.Collator('es', { numeric: true });
  const isImdbId = value => /^tt[0-9]+$/.test(value ?? '');

  function forumThread(url) {
    const match = /^https:\/\/(?:www\.)?club-hd\.com\/threads\/(?:[^/?#]*\.)?(\d+)\/?$/i.exec(url);
    return match ? Number(match[1]) : null;
  }

  function externalLink(href, label, title) {
    const link = document.createElement('a');
    link.href = href;
    link.textContent = label;
    link.setAttribute('aria-label', `${label}: ${title}`);
    link.target = '_blank';
    link.rel = 'noopener noreferrer';
    return link;
  }

  function imdbReference(link, review) {
    const references = [
      [review?.imdb, review?.imdbContext],
      [link.forum_declared_imdb_id, 'Declarado en este hilo'],
      [link.forum_imdb_id, link.forum_imdb_source_link_id ? 'Heredado de otro hilo' : 'IMDb del foro'],
      [link.tmdb_imdb_id, 'Referencia de TMDb'],
      [link.movie_imdb_id, 'Ficha del catálogo'],
    ];
    return references.find(([imdb]) => isImdbId(imdb)) ?? [];
  }

  function renderRow(entry, multipleVariants) {
    const { link, extracted_title: title, release_year: year, quality } = entry;
    const review = reviewByThread.get(forumThread(link));
    const row = document.createElement('tr');
    const forumCell = row.insertCell();
    if (/^https?:\/\//i.test(link)) forumCell.append(externalLink(link, 'Abrir hilo', `${title}${quality ? ` · ${quality}` : ''}`));
    else forumCell.textContent = link || '—';
    const heading = document.createElement('th');
    heading.scope = 'row';
    heading.textContent = title || 'Título sin recuperar';
    if (quality && (multipleVariants || entry.corroboratedVariant)) {
      const variant = document.createElement('small');
      variant.textContent = quality;
      heading.append(variant);
    }
    row.append(heading);
    row.insertCell().textContent = year ?? '—';
    const [imdb, imdbContext] = imdbReference(entry, review);
    const imdbCell = row.insertCell();
    imdbCell.textContent = imdb ?? 'Sin IMDb confirmado';
    if (imdbContext) {
      const detail = document.createElement('small');
      detail.textContent = imdbContext;
      imdbCell.append(detail);
    }
    row.insertCell().textContent = [
      entry.corroboratedVariant && 'Variante pendiente de una película con IMDb corroborado en otro hilo.',
      review?.note || (!entry.corroboratedVariant && 'Pendiente de cotejo con IMDb.'),
    ].filter(Boolean).join(' ');
    const imdbLink = row.insertCell();
    if (imdb) imdbLink.append(externalLink(`https://www.imdb.com/title/${imdb}/`, 'Ver ficha', title));
    else imdbLink.textContent = '—';
    return row;
  }

  async function load() {
    const index = window.MediaBuscaEmbeddedCatalog?.pendingImdb;
    if (!Array.isArray(index)) {
      throw new Error('Esta edición del catálogo carece del listado. Regenerá el catálogo desde la base de mantenimiento.');
    }
    if (!index.length) {
      status.textContent = 'No hay enlaces clasificados como película pendientes de IMDb.';
      return;
    }
    const database = window.MediaBuscaDatabase;
    await database.openEmbedded();
    const byLinkId = new Map(index.map(item => [item.linkId, item]));
    const placeholders = index.map(() => '?').join(',');
    const links = await database.query(`
      SELECT l.id, l.link, l.extracted_title, l.release_year, l.quality, l.imdb_id,
             l.forum_declared_imdb_id, l.forum_imdb_id, l.forum_imdb_source_link_id,
             l.tmdb_imdb_id, m.imdb_id AS movie_imdb_id
      FROM links l LEFT JOIN movie m ON m.id = l.movie_id
      WHERE l.is_pack = 0 AND l.id IN (${placeholders})
      ORDER BY l.id
    `, index.map(item => item.linkId));
    if (links.length !== index.length || links.some(link => isImdbId(link.imdb_id))) {
      throw new Error('El listado de pendientes no coincide con este catálogo.');
    }
    const pending = links.map(link => ({ ...link, ...byLinkId.get(link.id) }));
    pending.sort((a, b) => collator.compare(a.extracted_title ?? '', b.extracted_title ?? ''));
    const countsByGroup = new Map();
    for (const { groupId } of pending) countsByGroup.set(groupId, (countsByGroup.get(groupId) ?? 0) + 1);
    const unresolvedGroups = new Set(pending.filter(item => !item.corroboratedVariant).map(item => item.groupId));
    const variantCount = pending.filter(item => item.corroboratedVariant).length;
    const rows = document.createDocumentFragment();
    for (const entry of pending) rows.append(renderRow(entry, countsByGroup.get(entry.groupId) > 1));
    body.replaceChildren(rows);
    const groupCount = unresolvedGroups.size;
    status.textContent = `${pending.length} ${pending.length === 1 ? 'hilo pendiente' : 'hilos pendientes'}. `
      + `${groupCount} ${groupCount === 1 ? 'grupo sin IMDb' : 'grupos sin IMDb'}. `
      + `${variantCount} ${variantCount === 1 ? 'variante de una película corroborada' : 'variantes de películas corroboradas'}.`;
    table.hidden = false;
  }

  load().catch(error => {
    status.classList.add('notice-warning');
    status.textContent = `No se pudo abrir la lista de pendientes. ${error.message}`;
  });
})();
