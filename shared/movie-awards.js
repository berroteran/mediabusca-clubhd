(() => {
  const sort = new Intl.Collator('es', {sensitivity: 'base', numeric: true});
  const number = new Intl.NumberFormat('es');

  function node(tag, value, className) {
    const element = document.createElement(tag);
    if (value) element.textContent = value;
    if (className) element.className = className;
    return element;
  }

  function trophy() {
    const ns = 'http://www.w3.org/2000/svg';
    const icon = document.createElementNS(ns, 'svg');
    icon.setAttribute('viewBox', '0 0 24 24');
    icon.setAttribute('aria-hidden', 'true');
    icon.setAttribute('width', '16');
    icon.setAttribute('height', '16');
    const path = document.createElementNS(ns, 'path');
    path.setAttribute('d', 'M7 4h10v6a5 5 0 0 1-10 0V4Zm0 2H4v2a4 4 0 0 0 4 4m9-6h3v2a4 4 0 0 1-4 4m-4 3v5m-4 0h8');
    path.setAttribute('fill', 'none');
    path.setAttribute('stroke', 'currentColor');
    path.setAttribute('stroke-width', '1.6');
    path.setAttribute('stroke-linecap', 'round');
    icon.append(path);
    return icon;
  }

  function awardItem(award) {
    const item = node('li', '', 'movie-award-item');
    const won = award.result === 'WIN';
    const result = node('span', won ? 'Ganador' : 'Nominado', 'movie-award-result' + (won ? ' movie-award-win' : ''));
    item.append(node('span', award.name), result);
    const recipients = award.recipients ? JSON.parse(award.recipients) : [];
    if (recipients.length) item.append(node('span', recipients.join(', '), 'movie-award-credit'));
    if (award.source && award.url && /^https:\/\//i.test(award.url)) {
      const link = node('a', award.source, 'movie-award-source');
      link.href = award.url;
      link.target = '_blank';
      link.rel = 'noopener noreferrer';
      item.append(link);
    } else if (award.source) {
      item.append(node('span', award.source, 'movie-award-source'));
    }
    return item;
  }

  function renderGroups(awards) {
    const container = node('div', '', 'movie-award-groups');
    const groups = new Map();
    for (const award of awards) {
      const key = [award.body, award.year || award.ceremony].filter(Boolean).join(' · ');
      if (!groups.has(key)) groups.set(key, []);
      groups.get(key).push(award);
    }
    for (const [label, rows] of [...groups].sort(([a], [b]) => sort.compare(a, b))) {
      const list = node('ul');
      for (const row of rows.sort((a, b) => Number(b.result === 'WIN') - Number(a.result === 'WIN') || sort.compare(a.name, b.name))) {
        list.append(awardItem(row));
      }
      const group = node('section', '', 'movie-award-group');
      group.append(node('strong', label.replace(/ · Q\d+$/, ' · Edición sin fecha')), list);
      container.append(group);
    }
    return container;
  }

  window.renderMovieAwards = (awards = []) => {
    if (!awards.length) return node('span', 'Sin premios ni nominaciones registrados.', 'movie-awards-empty');
    const wins = awards.filter(award => award.result === 'WIN').length;
    const nominations = awards.length - wins;
    const counts = [];
    if (wins) counts.push(number.format(wins) + (wins === 1 ? ' premio' : ' premios'));
    if (nominations) counts.push(number.format(nominations) + (nominations === 1 ? ' nominación' : ' nominaciones'));
    const details = node('details', '', 'movie-awards');
    const summary = node('summary');
    summary.append(trophy(), node('span', counts.join(' · ')));
    details.append(summary);
    const open = () => {
      if (!details.open) return;
      details.append(renderGroups(awards));
      details.removeEventListener('toggle', open);
    };
    details.addEventListener('toggle', open);
    return details;
  };
})();
