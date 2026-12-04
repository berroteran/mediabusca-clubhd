(() => {
  'use strict';

  const find = id => document.getElementById(id);
  const numbers = new Intl.NumberFormat('es-ES', {useGrouping: 'always'});
  const delta = new Intl.NumberFormat('es-ES', {useGrouping: 'always', signDisplay: 'exceptZero'});
  const percent = new Intl.NumberFormat('es-ES', {style: 'percent', maximumFractionDigits: 1});
  const dates = new Intl.DateTimeFormat('es-GT', {
    dateStyle: 'medium', timeStyle: 'short', hourCycle: 'h23', timeZone: 'America/Guatemala',
  });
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

  function showMovieDashboard(snapshot, matches, consistencyDetails) {
    const movies = snapshot.publishedMovies;
    const status = find('movie-status');
    if (!matches) {
      status.textContent = 'El corte guardado corresponde a otra publicación. Abre Estadisticas.bat para actualizar los indicadores de películas.';
      return;
    }
    if (movies === null) {
      status.textContent = 'La clasificación de películas todavía no está disponible en la base de trabajo.';
    }
    if (!movies) return;

    find('movie-total').textContent = amount(movies.works);
    find('movie-inventory').textContent = `${amount(movies.publications)} publicaciones de películas · ${amount(movies.variants)} variantes adicionales`;
    const publishedShare = ratio(movies.works, snapshot.published.links);
    const movieShare = ratio(movies.works, movies.publications);
    find('movie-shares').replaceChildren(
      shareStatistic('De los enlaces originales', publishedShare, snapshot.published.links),
      shareStatistic('De las publicaciones de películas', movieShare, movies.publications),
    );

    const pairNote = movies.tmdbReviewed == null ? '' : `De ${amount(movies.paired)} con ambos IDs · ${amount(movies.tmdbPairConflicts)} discrepancias en el contraste`;
    const issueNote = movies.consistencyIssues == null ? '' : `${amount(movies.documentedConflicts)} conflictos documentados · ${amount(movies.pendingConsistency)} discrepancias por revisar`;
    const issues = statistic('Problemas de consistencia', movies.consistencyIssues, issueNote, 'alert');
    issues.classList.toggle('metric-warning', movies.consistencyIssues > 0);
    addConsistencyAction(issues, movies.consistencyIssues, consistencyDetails);
    find('movie-indicators').replaceChildren(
      statistic('IMDb declarado en el foro', movies.forumImdb, ratio(movies.forumImdb, movies.works), 'link'),
      statistic('IMDb encontrado en el catálogo publicado', movies.catalogImdb, ratio(movies.catalogImdb, movies.works), 'star'),
      statistic('Películas únicas con TMDb', movies.catalogTmdb, ratio(movies.catalogTmdb, movies.works), 'screen'),
      statistic('Pares IMDb–TMDb contrastados', movies.tmdbReviewed, pairNote, 'check'),
      issues,
    );
    status.hidden = true;
    find('movie-dashboard').hidden = false;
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

  function showComparison(data, publishedSha) {
    const snapshot = data.current;
    const date = dates.format(new Date(data.updatedAt));
    const status = find('comparison-status');
    const matches = snapshot.publishedSha256 === publishedSha;
    status.textContent = matches ? `Comparativo actualizado el ${date}. Diferencia = privado menos publicado.`
      : `Corte del ${date} para otra publicación. Abre Estadisticas.bat para comparar con el catálogo actual.`;
    status.classList.toggle('notice-warning', !matches);
    showMovieDashboard(snapshot, matches, data.movieConsistencyDetails);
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
        statistic('Películas únicas según registro', works),
        statistic('Variantes adicionales de películas', variants),
      );
      find('classification-data').hidden = false;
    }
    find('comparison-data').hidden = false;
  }

  function showHistory(cuts) {
    if (!cuts.length) return;
    find('history-rows').replaceChildren(...cuts.map(cut => row(
      dates.format(new Date(cut.capturedAt)), amount(cut.published.links), amount(cut.published.works),
      amount(cut.private.works), amount(cut.publishedAudit.imdbVerified), amount(cut.publishedAudit.tmdbPostConflicts),
      amount(cut.publishedForum?.failed),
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
