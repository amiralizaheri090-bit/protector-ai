"""Persian-aware text normalization for search.

Normalization is only for matching.  The exact display text and confirmed
names are stored separately and are never rewritten by this module.
"""

from __future__ import annotations

import re
import unicodedata

# Arabic-script variants that Persian users and keyboards commonly mix.
_CHAR_MAP = str.maketrans(
    {
        "ي": "ی",  # Arabic yeh -> Persian yeh
        "ى": "ی",  # alef maksura -> Persian yeh
        "ك": "ک",  # Arabic kaf -> Persian kaf
        "ة": "ه",  # teh marbuta -> heh
        "ؤ": "و",
        "إ": "ا",
        "أ": "ا",
        "ٱ": "ا",
        "ۀ": "ه",
        "‌": " ",  # ZWNJ -> space for token matching
        "‍": " ",  # ZWJ -> space
        "ـ": "",  # tatweel
    }
)

_DIGIT_MAP = str.maketrans(
    {
        **{chr(0x06F0 + i): str(i) for i in range(10)},  # Persian digits
        **{chr(0x0660 + i): str(i) for i in range(10)},  # Arabic-Indic digits
    }
)

# Arabic vowel marks and related combining marks.  Removing them lets a
# search without diacritics find the exact, diacritic-preserving display text.
_DIACRITICS_RE = re.compile(
    "[\u0610-\u061a\u064b-\u065f\u0670\u06d6-\u06dc\u06df-\u06e4\u06e7\u06e8\u06ea-\u06ed]"
)
_NON_WORD_RE = re.compile(r"[^\w\s]+", re.UNICODE)
_SPACE_RE = re.compile(r"\s+")


def normalize_text(text: str) -> str:
    """Return a search-only normalized form of ``text``.

    The result is suitable for exact-name lookup and FTS indexing.  It is not
    a replacement for the user's exact text.
    """

    if text is None:
        return ""
    value = unicodedata.normalize("NFKC", str(text))
    value = value.translate(_CHAR_MAP)
    value = value.translate(_DIGIT_MAP)
    value = _DIACRITICS_RE.sub("", value)
    value = value.casefold()
    value = _NON_WORD_RE.sub(" ", value)
    value = _SPACE_RE.sub(" ", value).strip()
    return value


def normalized_tokens(text: str) -> list[str]:
    """Return normalized search tokens in their original order."""

    normalized = normalize_text(text)
    return normalized.split() if normalized else []
