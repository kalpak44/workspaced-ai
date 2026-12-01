#!/usr/bin/env python3
"""Shared cron contract; run with python3 apps/harness/test-cron-cases.py."""
import json
from datetime import datetime
from pathlib import Path
import sys
import unittest
from zoneinfo import ZoneInfo

from task import check_cron, next_run

CASES = json.loads((Path(__file__).parent / "fixtures/cron-cases.json").read_text())


def actual(case):
    try:
        cron = check_cron(case["cron"])
        result = next_run(cron, ZoneInfo(case["timezone"]), datetime.fromisoformat(case["after"]))
        return result.astimezone(ZoneInfo("UTC")).isoformat().replace("+00:00", "Z") if result else "none"
    except (SystemExit, ValueError, ZeroDivisionError) as error:
        return "rejected:" + type(error).__name__


class CronCasesTest(unittest.TestCase):
    def test_shared_cases(self):
        for case in CASES:
            with self.subTest(case=case["name"]):
                if case.get("valid", True):
                    cron = check_cron(case["cron"])
                    result = next_run(cron, ZoneInfo(case["timezone"]), datetime.fromisoformat(case["after"]))
                    self.assertIsNotNone(result)
                    self.assertEqual(result.astimezone(ZoneInfo("UTC")), datetime.fromisoformat(case["next"]))
                else:
                    with self.assertRaises(SystemExit):
                        check_cron(case["cron"])


if __name__ == "__main__":
    if "--record" in sys.argv:
        for case in CASES:
            print(case["name"] + "=" + actual(case))
    else:
        unittest.main()
