"""Each job inherits the language of the Android request that created it."""

from contextvars import ContextVar

language = ContextVar("language", default="ru")


def tr(ru, en):
    return ru if language.get() == "ru" else en
