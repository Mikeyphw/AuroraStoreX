> Historical checkpoint. Current implementation: [M01H.md](M01H.md).

# M01 cumulative reconstruction — recovery checkpoint

## Source identity and scope

- Intended repository: `Mikeyphw/AuroraStoreX`.
- Official upstream: `AuroraOSS/AuroraStore`, `refs/heads/master`.
- Pinned initial commit: `bcd6a76bf5131e9ef12615bfb008fb7483ad2621`.
- Recovered M01AB package SHA-256: `033b72e74263b6a82c0fb5cc90322cf021b60cc7e79aa1c0f0642950f90f868d`.
- The seven original source payloads were compared byte-for-byte with the recovered M01AB PYZ, then amended. The original C–G source was unavailable; these components are reconstructions, not exact historical recovery. M01H exporter source was recovered from the previous partial archive and integrated.
- Initial actual upstream tree is not guessed. `initial-lock` derives it from the exact authenticated commit object and checks the official remote head. No initial `upstream.lock.json` is included until that binding is performed on the real upstream repository. Fixture catalogs use real local commit and tree identities.
- All application feature groups remain planned. Material UI redesign excluded. No remote refs, PRs or branches have been mutated. No production delivery package has been generated.

## Usage of reconstructed infrastructure (development, not delivery)

The Python code lives in `tools/aurorastorex`. Use `PYTHONPATH=tools python -B -m unittest discover -s tests/aurorastorex -v` from the source root. Git 2.30+ with SHA-1 object support and Python 3.9+ are required; the exporter requires filesystem support for modes, symlinks, locks and Linux/Android atomic no-replace rename. This is source recovery, not the user-facing PYZ delivery interface.

Commands from the source root (replace the placeholders with real exact identities):

```
PYTHONPATH=tools python -B -m aurorastorex --repo /path/to/AuroraStoreX initial-lock
PYTHONPATH=tools python -B -m aurorastorex --repo /path/to/AuroraStoreX --catalog FULL_COMMIT verify --check-remote
PYTHONPATH=tools python -B -m aurorastorex --repo /path/to/AuroraStoreX --catalog FULL_COMMIT apply
PYTHONPATH=tools python -B -m aurorastorex --repo /path/to/AuroraStoreX --catalog FULL_COMMIT --profile upstream-only export --output /path/to/generated
PYTHONPATH=tools python -B -m aurorastorex --repo /path/to/AuroraStoreX --catalog FULL_COMMIT review --fetch
PYTHONPATH=tools python -B -m aurorastorex --repo /path/to/AuroraStoreX --catalog FULL_COMMIT regenerate --plan /path/to/plan.json --output /path/to/reviewed-catalog
```

The catalog commit must contain `config/aurorastorex/{patches.json,upstream.lock.json,profiles.json}` and exactly declared payloads under `patches/` and `extensions/`. Application/review use committed objects; modifying checkout payloads does not alter replay. The regeneration plan has `upstream` (full prospective commit), `groups` (each `id`, `title`, `requires`, `checkpoint` full reviewed cumulative commit or null for planned, and `extensions` list of added destinations), `profiles` (complete profiles schema), and `acknowledged_removed` (sorted pairs of group ID and previously owned path no longer owned). All reviewed checkpoint commits must descend from the prospective upstream. Extension additions precede integration patches within a group. Explicitly splitting a structural deletion into an earlier dependency group is necessary if an extension cannot be added first. Regeneration exports a standalone reviewed catalog repository, not a change to the source or accepted lock.

## Acceptance audit

| Area | Implementation | Exercised locally | Boundary |
|---|---|---|---|
| M01A | strict manifest, graph, dependency closure and exact ownership chains | positive and negative manifest tests | no application feature payloads active |
| M01B | raw Git object hashing, exact commit/tree lock, reachable object checking | real local Git objects, missing blob, incorrect lock, initial lock derivation fixture | official remote fetch not available in this container |
| M01C | committed byte admission, private bare store/index, exact text/binary patch application, before/after pins, changed path/whitespace checks | actual patches, stale pins, tampered/extra payload, repeated replay, dirty source, source object/ref preservation | application target path allowlist, SHA-1 regular files only |
| M01D | independent extension materialization, module ownership, collision preflight, exact file bytes | module + settings integration, empty and CRLF files, occupied paths and namespace | extension additions must not overwrite existing source |
| M01E | upstream descendant check, actual prospective replay, change classifications, dependency blocking and group rollback | actual local transport, expected-head refusal, conflict rollback, independent groups | semantic compatibility and actual official fetch pending |
| M01F | reviewed checkpoint generation, explicit ownership removal, cumulative patches, standalone catalog export, full and named profile replay | hotfix, upstream reconciliation, module extension, structural/case-only renames, removed path refusals, repeat export, source removal | semantic reconciliation explicitly reviewed; no autonomous source conflict guessing |
| M01G | named and built-in profiles, includes/excludes, transitive closure, committed profile reads | exact profile trees, invalid dependency exclusion, inactive features, named structural dependency refusal | arbitrary combinations qualified at actual replay, not exhaustively enumerated |
| M01H | recovered exporter wired to candidate context and CLI | standalone build-ready source tree export, crash recovery, concurrency, no overwrite, byte/mode checks | live AuroraStore build, Termux filesystem and publication runner pending |

## Remaining technical verification

Reconstruction tests are not the previous historical 128-test suite. Actual upstream clone fails DNS in this environment; source master identity was checked via the GitHub connector. No exact upstream lock file, real application build or hosted CI result is fabricated. The application/extension target contract is intentionally narrow; later features requiring additional root paths, external Gitlinks, LFS inputs, or other file modes require explicit safe support. M01H automatic production PYZ publication runner is not implemented in this checkpoint. M01 must not be called COMPLETE or READY_FOR_DELIVERY until applicable outstanding requirements are resolved. The next turn should restore this archive, validate its file inventory, rerun the suite, and continue the same WIP rather than reinitialize it from M01AB.
