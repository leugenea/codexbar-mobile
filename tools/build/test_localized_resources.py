"""Check app-owned Android copy in the existing hosted build-contract suite."""

from collections import Counter
from pathlib import Path
import re
import unittest
import xml.etree.ElementTree as ET


RES = Path(__file__).resolve().parents[2] / "app/src/main/res"
# Tokenize positional arguments and escaped percent signs, not prose such as "exact %".
FORMAT = re.compile(r"%%|%\d+\$[ds]")
RUSSIAN_PERCENTAGE_POINT_LABELS = {"dashboard_over_pace", "dashboard_reserve"}


def texts(resource):
    return "".join(resource.itertext()).strip()


class LocalizedResourcesTest(unittest.TestCase):
    def inventory(self, directory):
        entries = {}
        for path in sorted((RES / directory).glob("*.xml")):
            for resource in ET.parse(path).getroot():
                if resource.tag not in {"string", "plurals"}:
                    continue
                if resource.get("translatable") == "false" and directory == "values":
                    continue
                name = resource.attrib["name"]
                key = resource.tag, name
                self.assertNotIn(key, entries, str(path))
                if resource.tag == "string":
                    entries[key] = {None: texts(resource)}
                else:
                    forms = {}
                    for item in resource:
                        quantity = item.attrib["quantity"]
                        self.assertNotIn(quantity, forms, name)
                        forms[quantity] = texts(item)
                    entries[key] = forms
        return entries

    def test_russian_has_matching_copy_plural_forms_and_format_arguments(self):
        english = self.inventory("values")
        russian = self.inventory("values-ru")
        self.assertTrue(english)
        self.assertEqual(english.keys(), russian.keys())
        for (kind, name), local in russian.items():
            canonical = english[(kind, name)]
            if kind == "plurals":
                self.assertEqual({"one", "few", "many", "other"}, local.keys(), name)
            for quantity, copy in local.items():
                with self.subTest(resource=name, quantity=quantity):
                    self.assertTrue(copy)
                    expected = canonical[quantity] if quantity in canonical else canonical["other"]
                    expected_arguments = Counter(FORMAT.findall(expected))
                    local_arguments = Counter(FORMAT.findall(copy))
                    expected_percents = expected_arguments.pop("%%", 0)
                    local_percents = local_arguments.pop("%%", 0)
                    self.assertEqual(expected_arguments, local_arguments)
                    self.assertEqual(0 if name in RUSSIAN_PERCENTAGE_POINT_LABELS else expected_percents, local_percents)


if __name__ == "__main__":
    unittest.main()
