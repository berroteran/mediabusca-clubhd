// The browser and the local comparison run the same read-only query.
window.MediaBuscaStatisticsQuery = `
WITH non_pack_links AS (
    SELECT id, link, movie_id, is_corto FROM links WHERE is_pack = 0
), linked_works AS (
    SELECT l.movie_id, count(DISTINCT l.link) AS publications, max(l.is_corto) AS is_short
    FROM non_pack_links l JOIN movie m ON m.id = l.movie_id
    GROUP BY l.movie_id
), imdb_ids AS (
    SELECT id, trim(imdb_id) AS imdb FROM movie
    WHERE trim(imdb_id) GLOB 'tt[0-9]*' AND substr(trim(imdb_id), 3) NOT GLOB '*[^0-9]*'
)
SELECT
    (SELECT count(DISTINCT link) FROM links) AS links,
    (SELECT count(*) FROM movie) AS works,
    (SELECT count(*) FROM imdb_ids) AS imdb,
    (SELECT count(*) FROM movie WHERE tmdb_id > 0) AS tmdb,
    (SELECT count(*) FROM imdb_ids i JOIN movie m ON m.id = i.id WHERE m.tmdb_id > 0) AS paired,
    (SELECT count(DISTINCT link) FROM links WHERE is_pack = 1) AS packs,
    (SELECT count(DISTINCT link) FROM non_pack_links WHERE movie_id IS NULL) AS unlinked,
    (SELECT count(*) FROM linked_works) AS nonPackWorks,
    (SELECT COALESCE(sum(publications - 1), 0) FROM linked_works) AS variants,
    (SELECT count(*) FROM linked_works WHERE publications > 1) AS worksWithVariants,
    (SELECT count(*) FROM linked_works WHERE is_short = 1) AS shorts,
    (SELECT count(*) FROM linked_works w JOIN movie_metadata m ON m.movie_id = w.movie_id
     WHERE EXISTS (SELECT 1 FROM json_each(CASE WHEN json_valid(m.genres) THEN m.genres ELSE '[]' END)
                   WHERE value = 'Documentary')) AS documentaries,
    (SELECT count(DISTINCT w.movie_id) FROM linked_works w
     JOIN movie_category mc ON mc.movie_id = w.movie_id JOIN category c ON c.id = mc.category_id
     WHERE c.code = 'CONCIERTOS_MUSICALES') AS concerts
`;
