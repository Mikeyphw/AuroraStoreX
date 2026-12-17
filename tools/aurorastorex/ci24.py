# SPDX-License-Identifier: GPL-3.0-or-later
"""Deterministic hosted Python qualification across 24 nonempty shards."""
import argparse
import hashlib
import json
from pathlib import Path
import sys
import unittest

SHARDS = 24


def flatten(suite):
    for item in suite:
        if isinstance(item, unittest.TestSuite):
            yield from flatten(item)
        else:
            yield item


def partition(suite):
    tests = list(flatten(suite))
    ids = [case.id() for case in tests]
    if len(ids) < SHARDS or len(set(ids)) != len(ids):
        raise ValueError('CI24 requires at least 24 distinct discovered tests')
    if any(isinstance(case, unittest.loader._FailedTest) for case in tests):
        raise ValueError('CI24 discovery failed; refusing incomplete roster')
    ordered = sorted(tests, key=lambda case: case.id())
    return [ordered[i::SHARDS] for i in range(SHARDS)]


def run_shard(suite, shard, output, *, catalog):
    if not 1 <= shard <= SHARDS:
        raise ValueError('Invalid CI24 shard')
    roster = partition(suite)
    ids = [[case.id() for case in lane] for lane in roster]
    selected = roster[shard-1]
    result = unittest.TextTestRunner(verbosity=2).run(unittest.TestSuite(selected))
    passed = (result.wasSuccessful() and result.testsRun == len(selected)
              and not result.skipped and not result.expectedFailures
              and not result.unexpectedSuccesses)
    report = dict(catalog=catalog, shard=shard, shard_count=SHARDS,
                  roster_sha256=hashlib.sha256(json.dumps(ids, separators=(',', ':')).encode()).hexdigest(),
                  total_tests=sum(map(len, ids)), tests=ids[shard-1],
                  run=result.testsRun, skipped=len(result.skipped),
                  failures=len(result.failures), errors=len(result.errors), passed=passed)
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps(report, indent=2, sort_keys=True)+'\n')
    return passed


def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('--shard', required=True, type=int)
    p.add_argument('--catalog', required=True)
    p.add_argument('--output', required=True, type=Path)
    args = p.parse_args()
    suite = unittest.defaultTestLoader.discover('tests/aurorastorex')
    return 0 if run_shard(suite, args.shard, args.output, catalog=args.catalog) else 1


if __name__ == '__main__':
    sys.exit(main())
