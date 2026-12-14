import hashlib
import sys
import unittest
from pathlib import Path

PYTHON_SOURCE = Path(__file__).resolve().parents[1] / "src" / "python"
sys.path.insert(0, str(PYTHON_SOURCE))

import jsonpath


class VendoredJsonPathCompatibilityTest(unittest.TestCase):
    def test_upstream_version_and_exact_source(self):
        self.assertEqual(jsonpath.__version__, "0.82.2")
        source = (PYTHON_SOURCE / "jsonpath.py").read_bytes()
        self.assertEqual(
            hashlib.sha256(source).hexdigest(),
            "41a1d195649383e13efd72b8dbedebf66c68865a690a2aa3c6c62da52ee369fb",
        )

    def test_value_filter_semantics(self):
        data = {
            "store": {
                "book": [
                    {"title": "A", "price": 8.95},
                    {"title": "B", "price": 12.99},
                    {"title": "C", "price": 8.99},
                ]
            }
        }
        self.assertEqual(
            jsonpath.jsonpath(data, "$.store.book[?(@.price<10)].title"),
            ["A", "C"],
        )

    def test_path_result_semantics(self):
        data = {"store": {"book": [{"price": 8.95}, {"price": 12.99}, {"price": 8.99}]}}
        self.assertEqual(
            jsonpath.jsonpath(data, "$.store.book[?(@.price<10)]", "PATH"),
            ["$['store']['book'][0]", "$['store']['book'][2]"],
        )

    def test_no_match_returns_false(self):
        data = {"store": {"book": [{"price": 8.95}]}}
        self.assertIs(
            jsonpath.jsonpath(data, "$.store.book[?(@.price>99)]"),
            False,
        )


if __name__ == "__main__":
    unittest.main()
