> Historical checkpoint. Current implementation: [M01H.md](M01H.md).

# AURX-M01A/B: patch catalog and upstream lock

The clean `master` remains upstream-owned. The fork's `custom` branch is the future integration branch. M01A/B introduces no Android application changes and no Material UI redesign.

The catalog `config/aurorastorex/patches.json` holds the approved P00–P13 group structure. All are planned and contain no executable payload. A group becomes active only after its dependencies are active and its nonempty payload is declared. M01A validates strict JSON, unique IDs, deterministic topological ordering, safe paths, regular-file blob pre/postimages, exact payload size/digest and explicit dependency order for shared paths. Extensions are checked as additions preceding the group's patches. Unlisted payload files are rejected, including inactive payloads. Only source/build integration targets are currently admitted; CI/release metadata will require a separate reviewed ownership policy. No patch is executed by this stage. Feature profiles arrive in M01G.

`config/aurorastorex/upstream.lock.json` records the exact upstream repository/ref, SHA-1 commit and tree. The initial commit was independently observed on the upstream and clean fork; the delivery derives the tree from that exact local Git commit after validating the remote ref. This avoids fabricating a tree ID. Local lock validation checks object type and tree identity, not online freshness or a cryptographic maintainer signature. An explicit remote check reports drift without advancing the lock. Git replacement refs and inherited GIT_* overrides are disabled in the validator; this is not a sandbox for an adversarial Git installation or local config.

Run from the repository root:

```
PYTHONPATH=tools python3 -B -m aurorastorex --repo .
PYTHONPATH=tools python3 -B -m aurorastorex --repo . --check-remote
PYTHONPATH=tools python3 -B -m unittest discover -s tests/aurorastorex -v
```

Exit 0 = local lock/catalog validated (and remote equal if requested); 1 = refusal; 2 = remote has moved. A remote update needs review, not automatic repinning. The manifest and lock are read from the working copy; committed-byte admission and isolated patch application are M01C, not implied by this validator. No Android build or hosted qualification is claimed.

Reference patterns: AppManagerX cumulative patch compatibility (f2341f605d0f8f13ab3cdf628dd5295b1fb86d34) and InstaDMX M18 reviewed stack (5ba7e4374d0529e4d720048799736c46e17ea4c8).
