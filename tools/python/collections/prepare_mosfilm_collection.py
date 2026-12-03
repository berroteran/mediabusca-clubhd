"""Capture the public Mosfilm catalog and its factual film metadata, resumably.

No videos or images are downloaded. Every catalog URL is accounted for, including
series and metadata failures, so later filtering cannot silently lose entries.
"""
import argparse
import concurrent.futures
import datetime
import hashlib
from html.parser import HTMLParser
import json
import math
import pathlib
import re
import sys
import time
import urllib.parse
import urllib.request


class Node:
    def __init__(self, tag='', attrs=()):
        self.tag, self.attrs, self.children = tag, dict(attrs), []

    def text(self):
        return ' '.join(''.join(c.text() if isinstance(c, Node) else c for c in self.children).split())

    def find(self, css_class=None, tag=None):
        found = []
        if (css_class is None or css_class in self.attrs.get('class', '').split()) and (tag is None or self.tag == tag):
            found.append(self)
        for child in self.children:
            if isinstance(child, Node):
                found.extend(child.find(css_class, tag))
        return found


class Document(HTMLParser):
    VOID = {'area', 'base', 'br', 'col', 'embed', 'hr', 'img', 'input', 'link', 'meta', 'param', 'source', 'track', 'wbr'}

    def __init__(self, html):
        super().__init__(convert_charrefs=True)
        self.root = Node()
        self.stack = [self.root]
        self.feed(html)

    def handle_starttag(self, tag, attrs):
        node = Node(tag, attrs)
        self.stack[-1].children.append(node)
        if tag not in self.VOID:
            self.stack.append(node)

    def handle_startendtag(self, tag, attrs):
        self.stack[-1].children.append(Node(tag, attrs))

    def handle_endtag(self, tag):
        for index in range(len(self.stack) - 1, 0, -1):
            if self.stack[index].tag == tag:
                del self.stack[index:]
                break

    def handle_data(self, data):
        self.stack[-1].children.append(data)


def public_get(url, ajax=False):
    headers = {'User-Agent': 'ClubHD-personal-catalog/1.0', 'Accept': 'application/json' if ajax else 'text/html'}
    if ajax:
        headers['X-Requested-With'] = 'XMLHttpRequest'
    for attempt in range(4):
        try:
            request = urllib.request.Request(url, headers=headers)
            with urllib.request.urlopen(request, timeout=30) as response:
                body = response.read()
            time.sleep(.15)
            return body.decode('utf-8')
        except Exception:
            if attempt == 3:
                raise
            time.sleep(2 ** attempt)


def catalog_page(page, cache):
    path = cache / ('catalog-' + str(page) + '.json')
    if path.exists():
        return json.loads(path.read_text(encoding='utf-8'))
    url = 'https://www.mosfilm.ru/cinema/films/?' + urllib.parse.urlencode(
        {'component_code': 'catalog-filters', 'sort': 'news', 'page': page})
    response = json.loads(public_get(url, ajax=True))
    document = Document(response['content']).root
    entries = []
    for card in document.find('catalog-list__card', 'a'):
        titles = card.find('card-shiny__title')
        bottom = card.find('card-shiny__bottom')
        year = re.search(r'(?<!\d)(?:18|19|20)\d{2}(?!\d)', bottom[0].text() if bottom else '')
        entries.append({'sourceUrl': urllib.parse.urljoin('https://www.mosfilm.ru', card.attrs['href']),
                        'title': titles[0].text() if titles else card.text(),
                        'catalogYear': int(year[0]) if year else None})
    value = {'requestUrl': url, 'total': int(re.sub(r'\D', '', response['totalResult'])),
             'more': bool(response['btnMore']), 'entries': entries,
             'sha256': hashlib.sha256(response['content'].encode()).hexdigest()}
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2), encoding='utf-8')
    return value


def film_detail(entry, cache):
    path = cache / ('film-' + hashlib.sha256(entry['sourceUrl'].encode()).hexdigest() + '.json')
    if path.exists():
        cached = json.loads(path.read_text(encoding='utf-8'))
        if not cached.get('fetchError'):
            return cached
    result = dict(entry)
    try:
        html = public_get(entry['sourceUrl'])
        document = Document(html).root
        title = document.find('lead-movie__title', 'h1')
        if not title:
            raise ValueError('Official film title not found')
        result['title'] = title[0].text()
        properties = {}
        for item in document.find('lead-movie__item'):
            labels = item.find('lead-movie__item-title')
            values = item.find('lead-movie__item-value') or item.find('lead-movie__item-list')
            if labels and values:
                properties[labels[0].text().rstrip(':')] = values[0].text()
        result['properties'] = properties
        year = re.search(r'(?<!\d)(?:18|19|20)\d{2}(?!\d)', properties.get('Дата выхода', ''))
        result['releaseYear'] = int(year[0]) if year else entry['catalogYear']
        result['directors'] = properties.get('Режиссёры', properties.get('Режиссеры', ''))
        result['sourceSha256'] = hashlib.sha256(html.encode()).hexdigest()
    except Exception as error:
        result['fetchError'] = str(error)
    path.write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding='utf-8')
    return result


def capture(output, workers):
    output.mkdir(parents=True, exist_ok=True)
    cache = output / 'sources'
    cache.mkdir(exist_ok=True)
    first = catalog_page(1, cache)
    total, page_size = first['total'], len(first['entries'])
    assert page_size > 0
    page_count = math.ceil(total / page_size)
    pages = [first]
    with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as executor:
        for page in executor.map(lambda n: catalog_page(n, cache), range(2, page_count + 1)):
            assert page['total'] == total, 'The official catalog changed during capture'
            pages.append(page)
    entries = [entry for page in pages for entry in page['entries']]
    assert len(entries) == len({e['sourceUrl'] for e in entries}) == total, 'Incomplete or overlapping catalog pagination'
    assert not pages[-1]['more']
    print('Official catalog:', total, 'unique URLs,', page_count, 'pages.', flush=True)
    details = []
    with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as executor:
        for index, detail in enumerate(executor.map(lambda e: film_detail(e, cache), entries), 1):
            details.append(detail)
            if index % 50 == 0:
                print('Official film records:', index, '/', total, flush=True)
    result = {'capturedAt': datetime.datetime.now(datetime.timezone.utc).isoformat(),
              'sourceUrl': 'https://www.mosfilm.ru/cinema/films/', 'sourceCount': total,
              'pageCount': page_count, 'entries': details}
    (output / 'mosfilm-source.json').write_text(json.dumps(result, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    print('Capture complete:', len(details), 'metadata failures:', sum(bool(x.get('fetchError')) for x in details), flush=True)


if __name__ == '__main__':
    sys.stdout.reconfigure(encoding='utf-8')
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output', type=pathlib.Path, required=True)
    parser.add_argument('--workers', type=int, default=3, choices=range(1, 5))
    args = parser.parse_args()
    capture(args.output, args.workers)
