import unittest

from tools.python.collections.resolve_mosfilm_collection import director_matches, queries_for, source_format, title_key


class MosfilmSourceTest(unittest.TestCase):
    def test_cinematic_parts_are_not_classified_as_a_tv_series(self):
        row = {'title': 'Битва за Москву', 'properties': {'Вид': 'кинофильм', 'Количество серий': '4'}}
        self.assertEqual('FILM', source_format(row)[0])

    def test_unstated_formats_and_multipart_tv_require_review(self):
        self.assertEqual('REVIEW_FORMAT', source_format({'title': 'Ермак', 'properties': {}})[0])
        row = {'title': 'Телевизионная работа', 'properties': {'Вид': 'телефильм', 'Количество серий': '4'}}
        self.assertEqual('REVIEW_TV_MULTIPART', source_format(row)[0])
        self.assertEqual('EXCLUDED_SERIES', source_format({'title': 'Анна Каренина (телесериал)', 'properties': {}})[0])

    def test_director_identity_does_not_accept_a_similar_given_name(self):
        self.assertTrue(director_matches('Тарковский Андрей', [{'name': 'Andrei Tarkovsky'}]))
        self.assertFalse(director_matches('Тарковский Андрей', [{'name': 'Andrei Konchalovsky'}]))
        self.assertTrue(director_matches('Аларкон Себастьян', [{'name': 'Sebastián Alarcón'}]))

    def test_number_signs_and_film_part_subtitles_are_retained(self):
        self.assertEqual(title_key('Палата №6'), title_key('Палата N°6'))
        queries = queries_for('Освобождение. Фильм 1. Огненная дуга')
        self.assertIn('Освобождение. Огненная дуга', queries)
        self.assertNotIn('Освобождение', queries)


if __name__ == '__main__':
    unittest.main()
