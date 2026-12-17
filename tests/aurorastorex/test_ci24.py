# SPDX-License-Identifier: GPL-3.0-or-later
import unittest
from pathlib import Path
from aurorastorex import ci24, delivery

ROOT = Path(__file__).resolve().parents[2]


class CI24Tests(unittest.TestCase):
    def test_all_discovered_tests_assigned_once(self):
        # A synthetic roster tests partitioning without recursively importing
        # the real test suite or depending on its current test count.
        fixture = type('Fixture', (unittest.TestCase,), {
            f'test_{i:03}': lambda self: None for i in range(209)})
        tests = list(unittest.defaultTestLoader.loadTestsFromTestCase(fixture))
        roster = ci24.partition(unittest.TestSuite(tests))
        self.assertEqual(len(roster), 24)
        self.assertEqual(sorted(t.id() for lane in roster for t in lane), sorted(t.id() for t in tests))
        self.assertLessEqual(max(map(len, roster))-min(map(len, roster)), 1)
        self.assertEqual([[t.id() for t in lane] for lane in roster],
                         [[t.id() for t in lane] for lane in ci24.partition(unittest.TestSuite(reversed(tests)))])

    def test_empty_or_duplicate_roster_refused(self):
        with self.assertRaises(ValueError):
            ci24.partition(unittest.TestSuite())
        with self.assertRaises(ValueError):
            ci24.partition(unittest.TestSuite([self]*24))

    def test_single_workflow_owner_and_local_smoke(self):
        workflow = (ROOT/'.github/workflows/aurx-patch-qualification.yml').read_text()
        self.assertIn('name: CI24', workflow)
        self.assertIn('needs: [python, replay, android, instrumentation]', workflow)
        self.assertIn('success:success:success:success', workflow)
        for name in ('android', 'instrumentation'):
            text = (ROOT/f'.github/workflows/aurx-{name}.yml').read_text()
            self.assertIn('workflow_call:', text)
            self.assertNotIn('  pull_request:', text)
            self.assertNotIn('  push:', text)
        self.assertLessEqual(len(delivery.TARGETED), 8)
        self.assertTrue(all(x.startswith('test_foundation.') for x in delivery.TARGETED))

    def test_gradle_retry_and_style_gate(self):
        android = (ROOT / '.github/workflows/aurx-android.yml').read_text()
        device = (ROOT / '.github/workflows/aurx-instrumentation.yml').read_text()
        helper = (ROOT / 'tools/aurorastorex/gradle-ci.sh').read_text()
        self.assertIn('ktlintCheck', android)
        self.assertIn('steps.style.outcome', android)
        self.assertIn('test "$STYLE" = success', android)
        for workflow in (android, device):
            self.assertIn('cache-read-only: false', workflow)
            self.assertIn('gradle-ci.sh', workflow)
        self.assertIn('PIPESTATUS[0]', helper)
        self.assertIn('exit "$status"', helper)
        self.assertIn('attempt in 1 2 3', helper)
