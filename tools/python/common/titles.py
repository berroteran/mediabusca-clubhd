"""Title keys shared by link audits and catalog statistics."""
import unicodedata


def normalize_title(value):
    decomposed = unicodedata.normalize('NFKD', (value or '').casefold())
    return ' '.join(''.join(
        char if char.isalnum() else ' '
        for char in decomposed if not unicodedata.combining(char)
    ).split())
