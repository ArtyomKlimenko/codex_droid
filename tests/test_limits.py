"""Home summary and the existing details panel share a single quota read."""

import unittest
from unittest.mock import AsyncMock

from codex_droid.codex_adapter import CodexAdapter
from codex_droid.lang import language


class Limits(unittest.IsolatedAsyncioTestCase):
    async def usage(self, payload, locale="ru"):
        adapter = CodexAdapter(".")
        adapter.read_limits = AsyncMock(return_value=payload)
        token = language.set(locale)
        try:
            result = await adapter.usage()
        finally:
            language.reset(token)
        adapter.read_limits.assert_awaited_once()
        return result

    async def test_main_bucket_and_details(self):
        main = dict(
            primary=dict(windowDurationMins=300, usedPercent=18, resetsAt=1798521600),
            secondary=dict(windowDurationMins=10080, usedPercent=57),
        )
        more = dict(primary=dict(windowDurationMins=15, usedPercent=99))
        payload = dict(rateLimitsByLimitId={"other": more, "codex": main}, rateLimits=main)
        result = await self.usage(payload)
        self.assertEqual(result["summary"], "5 ч  82%  ·  7 дн.  43%")
        self.assertIn("осталось 1%", result["text"])
        self.assertIn("обновление", result["text"])
        self.assertFalse(result["blocked"])
        result = await self.usage(payload, "en")
        self.assertEqual(result["summary"], "5h  82%  ·  7d  43%")
        self.assertEqual(result["text"].count("82% left"), 1)
        self.assertIn("resets", result["text"])

    async def test_legacy_and_missing_windows(self):
        for raw, expected in ((None, ""), (float("nan"), ""), (120, "1h  0%"), (-2, "1h  100%")):
            main = dict(primary=dict(windowDurationMins=60, usedPercent=raw))
            result = await self.usage(dict(rateLimits=main, ordinaryUsageAllowed=False), "en")
            self.assertEqual(result["summary"], expected)
            self.assertTrue(result["blocked"])
        result = await self.usage({})
        self.assertFalse(result["summary"])
        self.assertIn("пока не передал", result["text"])
