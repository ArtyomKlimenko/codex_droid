"""Check both Android resource sets without requiring an Android SDK."""

import re
import unittest
from pathlib import Path
from xml.etree import ElementTree

RES = Path(__file__).resolve().parents[1] / "android" / "res"


class Locales(unittest.TestCase):
    def catalog(self, directory):
        strings = {}
        for element in ElementTree.parse(RES / directory / "strings.xml").findall("string"):
            name = element.attrib["name"]
            self.assertNotIn(name, strings)
            text = "".join(element.itertext()).strip('" ')
            self.assertTrue(text, name)
            formatted = element.get("formatted", "true") == "true"
            args = sorted(re.findall(r"%(?:\d+\$)?(?:\.\d+)?[dfs]", text)) if formatted else []
            strings[name] = (formatted, args)
        return strings

    def test_android_catalogs_and_format_specifiers(self):
        default, ru = self.catalog("values"), self.catalog("values-ru")
        self.assertEqual(default.keys(), ru.keys())
        for name in default:
            with self.subTest(name=name):
                self.assertEqual(default[name], ru[name])
