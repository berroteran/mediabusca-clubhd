(() => {
  'use strict';

  const find = id => document.getElementById(id);
  const numbers = new Intl.NumberFormat('es-ES', {useGrouping: 'always'});
  const delta = new Intl.NumberFormat('es-ES', {useGrouping: 'always', signDisplay: 'exceptZero'});
  const percent = new Intl.NumberFormat('es-ES', {style: 'percent', maximumFractionDigits: 1});
  const dates = new Intl.DateTimeFormat('es-GT', {
    dateStyle: 'medium', timeStyle: 'short', hourCycle: 'h23', timeZone: 'America/Guatemala',
  });
  const calendarDates = new Intl.DateTimeFormat('es-GT', {dateStyle: 'medium', timeZone: 'UTC'});
  const amount = value => value == null ? 'Sin evidencia' : numbers.format(value);
  const metrics = {
    links: 'Enlaces originales de Club-HD',
    works: 'Registros distintos del catálogo',
    imdb: 'Registros con ID de IMDb',
    tmdb: 'Registros con ID de TMDb',
    paired: 'Registros con ambos IDs',
    nonPackWorks: 'Registros enlazados fuera de packs',
    variants: 'Variantes adicionales fuera de packs',
    worksWithVariants: 'Registros con varias publicaciones',
    packs: 'Publicaciones de packs',
    unlinked: 'Enlaces individuales sin registro',
    documentaries: 'Documentales',
    concerts: 'Conciertos',
    shorts: 'Cortos',
  };
  const primary = {links: 'link', works: 'film', imdb: 'star', tmdb: 'screen'};
  const linkCounts = {
    nonPackWorks: 'Publicaciones base (una por registro fuera de packs)',
    variants: 'Variantes adicionales fuera de packs',
    packs: 'Publicaciones de packs',
    unlinked: 'Enlaces individuales sin registro',
  };
  const typeCounts = ['documentaries', 'concerts', 'shorts'];
  const classificationLabels = {
    MOVIE: 'Películas', DOCUMENTARY: 'Documentales', SERIES: 'Series', PACK: 'Packs',
    SHORT: 'Cortos', CONCERT: 'Conciertos', EPISODE: 'Episodios', PENDING: 'Pendientes',
  };

  function element(tag, text) {
    const node = document.createElement(tag);
    node.textContent = text;
    return node;
  }

  function icon(name) {
    const namespace = 'http://www.w3.org/2000/svg';
    const svg = document.createElementNS(namespace, 'svg');
    svg.setAttribute('class', 'icon');
    svg.setAttribute('aria-hidden', 'true');
    const use = document.createElementNS(namespace, 'use');
    use.setAttribute('href', `#icon-${name}`);
    svg.append(use);
    return svg;
  }

  function statistic(label, value, note, symbol) {
    const entry = document.createElement('div');
    const term = element('dt', label);
    if (symbol) term.prepend(icon(symbol));
    entry.append(term, element('dd', amount(value)));
    if (note) entry.lastChild.append(element('small', note));
    return entry;
  }

  function row(label, ...values) {
    const entry = document.createElement('tr');
    const heading = element('th', label);
    heading.scope = 'row';
    entry.append(heading, ...values.map(value => element('td', value)));
    return entry;
  }

  function coverage(value, total) {
    if (value == null || total == null) return amount(value);
    return `${amount(value)} de ${amount(total)}`;
  }

  function ratio(value, total) {
    return value == null || !total ? null : percent.format(value / total);
  }

  function formatDate(value, formatter = dates) {
    const date = value ? new Date(value) : null;
    return date && !Number.isNaN(date.getTime()) ? formatter.format(date) : 'Fecha sin evidencia';
  }

  function showMetrics(id, entries) {
    find(id).replaceChildren(...entries.map(([label, value]) => statistic(label, value)));
  }

  function showBalance(id, parts, expected) {
    const sum = parts.reduce((total, part) => total + part, 0);
    const difference = sum - expected;
    const badge = element('span', difference ? 'Diferencia en el total' : 'Cuadra con el total publicado');
    badge.className = 'balance-label';
    badge.prepend(icon(difference ? 'alert' : 'check'));
    const equation = element('span', `${parts.map(amount).join(' + ')} = ${amount(sum)}`);
    equation.className = 'balance-equation';
    const balance = find(id);
    balance.classList.toggle('balance-warning', difference !== 0);
    balance.replaceChildren(badge, equation);
    if (difference) {
      const quantity = Math.abs(difference);
      const verb = difference < 0 ? 'Falta' : 'Sobra';
      const count = quantity === 1 ? `${verb} 1 enlace` : `${verb}n ${amount(quantity)} enlaces`;
      balance.append(element('span', `${count} frente al total de ${amount(expected)}.`));
    }
  }

  function showPublished(totals) {
    const share = key => totals.works ? `${percent.format(totals[key] / totals.works)} de los registros` : '';
    find('summary-cards').replaceChildren(...Object.entries(primary).map(([key, symbol]) => statistic(
      key === 'works' ? 'Registros publicados' : metrics[key], totals[key],
      key === 'imdb' || key === 'tmdb' ? share(key) : '', symbol,
    )));
    find('link-counts').replaceChildren(...Object.entries(linkCounts).map(([key, label]) => statistic(label, totals[key])));
    showBalance('link-balance', Object.keys(linkCounts).map(key => totals[key]), totals.links);
    find('works-with-variants').textContent = `${amount(totals.worksWithVariants)} registros tienen varias publicaciones. Cada uno aporta una publicación base al total.`;
    find('type-counts').replaceChildren(...typeCounts.map(key => statistic(metrics[key], totals[key])));
    find('catalog-status').hidden = true;
    find('catalog-summary').hidden = false;
  }

  async function showPublishedIdentity() {
    const columns = new Set((await MediaBuscaDatabase.query('PRAGMA table_info(links)')).map(column => column.name));
    const fields = ['forum_declared_imdb_id', 'forum_imdb_id', 'forum_imdb_source_link_id', 'imdb_id', 'tmdb_id', 'tmdb_imdb_id', 'check_1'];
    if (!fields.every(field => columns.has(field))) return;
    const [stats] = await MediaBuscaDatabase.query(`
      SELECT count(forum_declared_imdb_id) AS declared,
             count(forum_imdb_id) AS forum, count(forum_imdb_source_link_id) AS variants,
             count(imdb_id) AS imdb, count(*) - count(imdb_id) AS imdbMissing,
             count(tmdb_id) AS tmdb, count(*) - count(tmdb_id) AS tmdbMissing,
             count(tmdb_imdb_id) AS tmdbImdb, count(CASE WHEN check_1 = 1 THEN 1 END) AS check1
      FROM links
    `);
    showMetrics('published-identity-counts', [
      ['IMDb declarado en el primer mensaje', stats.declared],
      ['IMDb vigente del foro', stats.forum],
      ['IMDb del foro procedente de otra variante', stats.variants],
      ['IMDb corroborado para el enlace', stats.imdb],
      ['Sin IMDb corroborado', stats.imdbMissing],
      ['Con Check 1', stats.check1],
      ['Con TMDb corroborado', stats.tmdb],
      ['Sin TMDb corroborado', stats.tmdbMissing],
      ['IMDb externo informado por TMDb', stats.tmdbImdb],
    ]);
    find('published-identities').hidden = false;
  }

  function showForumAudit(forum, total) {
    if (forum === null) {
      find('forum-status').textContent = 'La base privada todavía no contiene evidencia de lectura de Club-HD.';
    }
    if (!forum) return;
    const attempts = forum.read + forum.failed;
    const failures = statistic('Sin validar por fallo de lectura', forum.failed,
      attempts ? `De ${amount(attempts)} enlaces con intento registrado` : 'Sin intentos registrados', 'alert');
    failures.classList.toggle('metric-warning', forum.failed > 0);
    find('forum-counts').replaceChildren(
      statistic('Publicaciones leídas', forum.read, '', 'link'),
      failures,
      statistic('Pendientes de lectura', forum.pending, '', 'clock'),
      statistic('Packs con marca previa', forum.markedPacks, 'Omitidos del barrido de lectura', 'film'),
    );
    showBalance('forum-balance', [forum.read, forum.failed, forum.pending, forum.markedPacks], total);
    find('forum-no-imdb').textContent = `${amount(forum.noImdb)} publicaciones leídas sin un ID de IMDb declarado en el primer mensaje.`;
    find('forum-status').hidden = true;
    find('forum-evidence').hidden = false;
  }

  function showLinkImdb(links) {
    if (!links) return;
    const result = find('forum-link-imdb');
    result.textContent = `${amount(links.associated)} enlaces publicados con IMDb asociado. `
      + (links.recovered == null ? 'La procedencia por variante no está disponible en este corte.'
        : `${amount(links.recovered)} recuperaron el ID de otra variante.`);
    result.hidden = false;
  }

  function showMovieIdentity(identity, matches) {
    const status = find('movie-status');
    if (!matches) {
      status.textContent = 'El corte guardado corresponde a otra publicación. Abre Estadisticas.bat para actualizar los indicadores de películas.';
      return;
    }
    if (!identity || identity.groups == null) {
      status.textContent = 'El corte actual carece del conteo de películas por título saneado y año. Abre Estadisticas.bat para obtenerlo.';
      return;
    }

    find('movie-total').textContent = amount(identity.groups);
    const inventory = [`${amount(identity.publications)} enlaces de película`, `${amount(identity.variants)} enlaces adicionales del mismo título y año`];
    if (identity.ungrouped) inventory.push(`${amount(identity.ungrouped)} sin título o año para agrupar`);
    find('movie-inventory').textContent = inventory.join(' · ');
    find('movie-shares').replaceChildren(
      shareStatistic('Cobertura de IMDb por película', ratio(identity.imdbGroups, identity.groups), identity.groups),
      shareStatistic('Cobertura de TMDb por película', ratio(identity.tmdbGroups, identity.groups), identity.groups),
    );
    find('movie-indicators').replaceChildren(
      statistic('Películas con IMDb corroborado', identity.imdbGroups, '', 'star'),
      statistic('Películas pendientes de IMDb', identity.imdbPendingGroups, '', 'clock'),
      statistic('Películas con TMDb', identity.tmdbGroups, '', 'screen'),
      statistic('Películas con Check 1', identity.check1Groups, '', 'check'),
    );
    showMetrics('movie-link-metrics', [
      ['IMDb declarado en el primer mensaje', identity.forumDeclaredLinks],
      ['IMDb vigente del foro', identity.forumImdbLinks],
      ['IMDb del foro procedente de otra variante', identity.forumVariantLinks],
      ['IMDb corroborado para el enlace', identity.imdbLinks],
      ['Con Check 1', identity.check1Links],
      ['Con TMDb corroborado para el enlace', identity.tmdbLinks],
    ]);
    const checks = [
      ['IMDb del enlace distinto al de la ficha', identity.imdbDifferent],
      ['IMDb del enlace ausente en la ficha', identity.imdbMissingInMovie],
      ['IMDb del enlace distinto al de TMDb', identity.imdbTmdbDifferent],
      ['Diferencias de título o año al cruzar las bases', identity.titleYearMismatches],
    ];
    if (identity.unclassifiedLinks != null) checks.push(['Enlaces sin clasificación al cruzar las bases', identity.unclassifiedLinks]);
    showMetrics('movie-identity-checks', checks);
    showLinkConflicts(identity.conflicts);
    if (identity.typeCounts) {
      showMetrics('classified-type-counts', Object.entries(classificationLabels)
        .map(([type, label]) => [label, identity.typeCounts[type]]));
      find('classified-types').hidden = false;
    }
    status.hidden = true;
    find('movie-dashboard').hidden = false;
  }

  function showMovieRecords(movies, consistencyDetails, totalLinks) {
    if (!movies) return;

    const pairNote = movies.tmdbReviewed == null ? '' : `De ${amount(movies.paired)} con ambos IDs · ${amount(movies.tmdbPairConflicts)} discrepancias en el contraste`;
    const issueNote = movies.consistencyIssues == null ? '' : `${amount(movies.documentedConflicts)} conflictos documentados · ${amount(movies.pendingConsistency)} discrepancias por revisar`;
    const originalShare = ratio(movies.works, totalLinks);
    const classifiedShare = ratio(movies.works, movies.publications);
    const shares = [
      originalShare && `${originalShare} de los enlaces originales`,
      classifiedShare && `${classifiedShare} de las publicaciones de películas`,
    ].filter(Boolean).join(' · ');
    const issues = statistic('Problemas de consistencia', movies.consistencyIssues, issueNote, 'alert');
    issues.classList.toggle('metric-warning', movies.consistencyIssues > 0);
    addConsistencyAction(issues, movies.consistencyIssues, consistencyDetails);
    find('movie-record-indicators').replaceChildren(
      statistic('Fichas con enlaces de película', movies.works, shares, 'film'),
      statistic('Fichas con IMDb declarado en el foro', movies.forumImdb, ratio(movies.forumImdb, movies.works), 'link'),
      statistic('Fichas con IMDb en el catálogo', movies.catalogImdb, ratio(movies.catalogImdb, movies.works), 'star'),
      statistic('Fichas con TMDb en el catálogo', movies.catalogTmdb, ratio(movies.catalogTmdb, movies.works), 'screen'),
      statistic('Pares IMDb–TMDb contrastados', movies.tmdbReviewed, pairNote, 'check'),
      issues,
    );
    find('movie-records').hidden = false;
  }

  function evidenceLink(url, label) {
    try {
      const source = new URL(url);
      if (!['https:', 'http:'].includes(source.protocol) || source.username || source.password) return null;
      const link = element('a', label);
      link.href = source.href;
      link.target = '_blank';
      link.rel = 'noopener noreferrer';
      return link;
    } catch {
      return null;
    }
  }

  function showLinkConflicts(conflicts) {
    if (!Array.isArray(conflicts) || !conflicts.length) return;
    const rows = conflicts.map(conflict => {
      const title = conflict.title || 'Publicación de Club-HD';
      const label = conflict.year ? `${title} (${conflict.year})` : title;
      const entry = row(label, conflict.linkImdb || 'Sin IMDb', conflict.movieImdb || 'Sin IMDb', conflict.tmdbImdb || 'Sin IMDb');
      const source = evidenceLink(conflict.link, label);
      if (source) entry.firstChild.replaceChildren(source);
      return entry;
    });
    find('link-conflict-rows').replaceChildren(...rows);
    find('link-conflict-detail').hidden = false;
  }

  function consistencyRow(movie) {
    const entry = document.createElement('tr');
    entry.dataset.movieId = movie.id;
    const title = element('th', movie.title);
    title.scope = 'row';
    if (movie.year) title.append(element('small', movie.year));
    if (movie.imdb) title.append(element('small', `IMDb ${movie.imdb}`));
    if (movie.tmdb) title.append(element('small', `TMDb ${movie.tmdb}`));
    const cell = document.createElement('td');
    const findings = document.createElement('ul');
    findings.className = 'consistency-findings';
    for (const item of movie.findings) {
      const detail = document.createElement('li');
      const label = item.documented || !movie.documented ? item.label : `${item.label} por revisar`;
      detail.append(element('strong', label));
      for (const reason of item.reasons) detail.append(element('span', reason));
      const links = item.urls.map((url, index) => evidenceLink(url,
        item.urls.length === 1 ? 'Publicación de Club-HD' : `Publicación ${index + 1} de Club-HD`)).filter(Boolean);
      if (links.length) {
        const sources = document.createElement('div');
        sources.className = 'consistency-sources';
        sources.append(...links);
        detail.append(sources);
      }
      findings.append(detail);
    }
    cell.append(findings);
    entry.append(title, cell);
    return entry;
  }

  function showConsistencyGroup(id, label, movies) {
    const group = find(id);
    group.hidden = !movies.length;
    if (!movies.length) return;
    const heading = document.createElement('tr');
    const cell = element('th', `${label} (${amount(movies.length)})`);
    cell.scope = 'rowgroup';
    cell.colSpan = 2;
    heading.className = 'consistency-group';
    heading.append(cell);
    group.replaceChildren(heading, ...movies.map(consistencyRow));
  }

  function addConsistencyAction(card, total, details) {
    if (!total) return;
    if (!Array.isArray(details) || details.length !== total) {
      card.lastChild.append(element('small', 'Abre Estadisticas.bat para cargar el detalle.'));
      return;
    }
    const panel = find('consistency-detail');
    const button = element('button', 'Ver películas');
    button.type = 'button';
    button.className = 'consistency-action';
    button.setAttribute('aria-label', 'Ver películas con problemas de consistencia');
    button.setAttribute('aria-controls', panel.id);
    button.setAttribute('aria-expanded', 'false');
    card.classList.add('consistency-card');
    card.lastChild.append(button);

    function close() {
      panel.hidden = true;
      button.textContent = 'Ver películas';
      button.setAttribute('aria-label', 'Ver películas con problemas de consistencia');
      button.setAttribute('aria-expanded', 'false');
      button.focus();
    }

    let loaded = false;
    button.addEventListener('click', () => {
      if (!panel.hidden) {
        close();
        return;
      }
      if (!loaded) {
        showConsistencyGroup('consistency-documented', 'Conflictos documentados', details.filter(movie => movie.documented));
        showConsistencyGroup('consistency-pending', 'Discrepancias por revisar', details.filter(movie => !movie.documented));
        loaded = true;
      }
      panel.hidden = false;
      button.textContent = 'Ocultar detalle';
      button.setAttribute('aria-label', 'Ocultar el detalle de problemas de consistencia');
      button.setAttribute('aria-expanded', 'true');
      find('consistency-title').focus();
    });
    find('close-consistency').onclick = close;
  }

  function shareStatistic(label, share, denominator) {
    const entry = document.createElement('div');
    entry.append(element('dt', `${label} (${amount(denominator)})`), element('dd', share ?? 'Sin base de cálculo'));
    return entry;
  }

  function reviewPanel(title, review, metrics) {
    const panel = document.createElement('article');
    panel.className = 'panel';
    const metricsList = document.createElement('dl');
    metricsList.className = 'metric-list';
    metricsList.append(...metrics.map(([label, count]) => statistic(label, count)));
    const date = element('p', formatDate(review.date, calendarDates));
    date.className = 'note review-date';
    panel.append(element('h3', title), date, metricsList);
    return panel;
  }

  function showReviews(reviews, matches) {
    const status = find('reviews-status');
    const cards = [];
    if (reviews?.exact) {
      const exact = reviews.exact;
      cards.push(reviewPanel('Segundo cotejo IMDb · Año exacto', exact, [
        ['Grupos de título y año revisados', exact.groups],
        ['Enlaces revisados', exact.links],
        ['Grupos con confirmación', exact.confirmedGroups],
        ['Enlaces con IMDb guardado', exact.confirmed],
        ['Enlaces pendientes en el lote', exact.pending],
        ['Candidatos de otra obra entre los pendientes', exact.wrongCandidates],
      ]));
    }
    if (reviews?.oneYear) {
      const oneYear = reviews.oneYear;
      const card = reviewPanel('IMDb · Diferencia de un año', oneYear, [
        ['Enlaces revisados', oneYear.total],
        ['Con estreno documentado en el año del enlace', oneYear.documented],
        ['Identidad respaldada sin fecha de estreno documentada en el año del foro', oneYear.yearPending],
        ['Conflictos o evidencia insuficiente', oneYear.review],
      ]);
      if (typeof oneYear.report === 'string' && /^private\/identity-work\/[a-z0-9][a-z0-9._-]*\.md$/i.test(oneYear.report)) {
        const link = element('a', 'Abrir informe por enlace');
        link.href = oneYear.report;
        link.className = 'review-report';
        card.append(link);
      }
      cards.push(card);
    }
    if (reviews?.documentedReleases) {
      const applied = reviews.documentedReleases;
      cards.push(reviewPanel('IMDb · Estrenos alternativos aplicados', applied, [
        ['Enlaces reevaluados', applied.links],
        ['Enlaces con IMDb guardado', applied.applied],
        ['Películas con IMDb corroborado en el lote', applied.groups],
        ['Enlaces pendientes en el lote', applied.pending],
        ['Fichas del catálogo corregidas', applied.moviesFixed],
      ]));
    }
    if (reviews?.priorConfirmations) {
      const applied = reviews.priorConfirmations;
      cards.push(reviewPanel('IMDb · Cotejos previos incorporados', applied, [
        ['Grupos verificados en la auditoría anterior', applied.previouslyVerified],
        ['Grupos confirmados con un año de diferencia', applied.oneYear],
        ['Enlaces con IMDb guardado', applied.links],
        ['Grupos con IMDb corroborado en el lote', applied.groups],
      ]));
    }
    if (reviews?.alternateTitles) {
      const applied = reviews.alternateTitles;
      cards.push(reviewPanel('IMDb y TMDb · Títulos alternativos', applied, [
        ['Grupos de título y año revisados', applied.groups],
        ['Grupos con IMDb corroborado en el lote', applied.appliedGroups],
        ['Grupos pendientes en el lote', applied.pendingGroups],
        ['Enlaces revisados', applied.links],
        ['Enlaces con IMDb guardado', applied.applied],
        ['Enlaces pendientes en el lote', applied.pendingLinks],
      ]));
    }
    if (reviews?.remainingYearDifferences) {
      const applied = reviews.remainingYearDifferences;
      cards.push(reviewPanel('IMDb y TMDb · Revisión de diferencias de año pendientes', applied, [
        ['Grupos examinados con diferencia de año', applied.groups],
        ['Enlaces revisados', applied.links],
        ['Grupos con título o alias concordante', applied.titleMatches],
        ['Grupos con un año de diferencia', applied.withinOneYear],
        ['Grupos con más de un año de diferencia', applied.exceedsOneYear],
        ['Enlaces con IMDb guardado', applied.applied],
        ['Grupos con IMDb corroborado en el lote', applied.appliedGroups],
        ['Grupos con un año de diferencia aún pendientes', applied.pendingWithinOneYear],
      ]));
    }
    if (reviews?.tmdb) {
      const tmdb = reviews.tmdb;
      const card = reviewPanel('Cotejo de TMDb por enlace', tmdb, [
        ['Enlaces del inventario', tmdb.totalLinks],
        ['Enlaces de película', tmdb.movieLinks],
        ['IDs TMDb distintos', tmdb.distinctTmdb],
        ['Enlaces con TMDb', tmdb.withTmdb],
        ['Coincidencias exactas de título y año', tmdb.exact],
        ['Coincidencias por título principal', tmdb.primary],
        ['Coincidencias por título alternativo', tmdb.alias],
        ['Identidad corroborada por IMDb', tmdb.verifiedImdb],
        ['Otra fecha de estreno documentada', tmdb.alternateDate],
        ['TMDb incorrecto en el corte', tmdb.wrongTmdb],
        ['Conflictos de IMDb en el corte', tmdb.imdbConflict],
        ['Otras diferencias por revisar', tmdb.otherDifferences],
        ['Sin TMDb en el corte', tmdb.missingTmdb],
      ]);
      card.classList.add('tmdb-review');
      cards.push(card);
    }
    if (!cards.length) {
      status.textContent = 'El archivo local carece de los resultados de las revisiones recientes. Actualízalo con Estadisticas.bat.';
      return;
    }
    status.hidden = matches;
    if (!matches) {
      status.textContent = 'Resultados archivados en un corte anterior. Abre Estadisticas.bat para actualizar el comparativo.';
      status.classList.add('notice-warning');
    }
    find('review-summary').replaceChildren(...cards);
    find('review-summary').hidden = false;
  }

  function showComparison(data, publishedSha) {
    const snapshot = data.current;
    const date = formatDate(data.updatedAt);
    const status = find('comparison-status');
    const matches = Boolean(publishedSha && snapshot.publishedSha256 === publishedSha);
    status.textContent = matches ? `Comparativo actualizado el ${date}. Diferencia = privado menos publicado.`
      : `Comparativo histórico del ${date}. Abre Estadisticas.bat para comparar con el catálogo vigente.`;
    status.classList.toggle('notice-warning', !matches);
    showMovieIdentity(snapshot.movieIdentity, matches);
    if (matches) showMovieRecords(snapshot.publishedMovies, data.movieConsistencyDetails, snapshot.published.links);
    showReviews(snapshot.reviews, matches);
    showForumAudit(snapshot.publishedForum, snapshot.published.links);
    showLinkImdb(snapshot.publishedLinkImdb);
    find('inventory-comparison').replaceChildren(...Object.entries(metrics).map(([key, label]) => {
      const published = snapshot.published[key];
      const privateValue = snapshot.private[key];
      return row(label, amount(published), amount(privateValue), delta.format(privateValue - published));
    }));

    const publishedAudit = snapshot.publishedAudit;
    const privateAudit = snapshot.privateAudit;
    find('audit-comparison').replaceChildren(
      row('IMDb corroborado por una publicación',
        coverage(publishedAudit.imdbVerified, snapshot.published.imdb),
        coverage(privateAudit.imdbVerified, snapshot.private.imdb)),
      row('Pares de IMDb y TMDb contrastados',
        coverage(publishedAudit.tmdbReviewed, snapshot.published.paired),
        coverage(privateAudit.tmdbReviewed, snapshot.private.paired)),
      row('Pares con conflicto entre IMDb y TMDb',
        coverage(publishedAudit.tmdbPairConflicts, publishedAudit.tmdbReviewed),
        coverage(privateAudit.tmdbPairConflicts, privateAudit.tmdbReviewed)),
      row('TMDb incompatible con la publicación original',
        amount(publishedAudit.tmdbPostConflicts), amount(privateAudit.tmdbPostConflicts)),
    );
    find('audit-data').hidden = false;
    if (snapshot.classification) {
      const {publications, works, variants} = snapshot.classification;
      find('movie-counts').replaceChildren(
        statistic('Publicaciones clasificadas como película', publications),
        statistic('Fichas vinculadas a esas publicaciones', works),
        statistic('Enlaces adicionales de una misma ficha', variants),
      );
      find('classification-data').hidden = false;
    }
    find('comparison-data').hidden = false;
  }

  function showHistory(cuts) {
    if (!cuts.length) return;
    find('history-rows').replaceChildren(...cuts.map(cut => row(
      formatDate(cut.capturedAt), amount(cut.published?.links), amount(cut.published?.works), amount(cut.private?.works),
      amount(cut.movieIdentity?.groups), amount(cut.movieIdentity?.imdbLinks), amount(cut.movieIdentity?.check1Links),
      amount(cut.publishedAudit?.imdbVerified), amount(cut.publishedAudit?.tmdbPostConflicts), amount(cut.publishedForum?.failed),
      amount(cut.reviews?.exact?.confirmed), amount(cut.reviews?.oneYear?.documented),
    )));
    find('history-status').hidden = true;
    find('history-data').hidden = false;
  }

  function loadComparison(publishedSha) {
    const local = document.createElement('script');
    local.src = 'private/estadisticas.js';
    local.onload = () => {
      const data = window.MediaBuscaPrivateStatistics;
      if (data?.current && Array.isArray(data.cuts)) {
        showComparison(data, publishedSha);
        showHistory(data.cuts);
      }
    };
    document.head.append(local);
  }

  async function run() {
    let publishedSha;
    try {
      await MediaBuscaDatabase.openEmbedded();
      const [totals] = await MediaBuscaDatabase.query(window.MediaBuscaStatisticsQuery);
      showPublished(totals);
      publishedSha = window.MediaBuscaEmbeddedCatalog.sha256;
      await showPublishedIdentity();
    } catch (error) {
      const status = find('catalog-status');
      status.setAttribute('role', 'alert');
      status.textContent = `No se pudo consultar el catálogo publicado. ${error.message}`;
    } finally {
      find('publicado').setAttribute('aria-busy', 'false');
    }
    loadComparison(publishedSha);
  }

  run();
})();
