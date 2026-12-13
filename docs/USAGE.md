# CHOAM Usage

See `choam <command> --help` for per-command usage. Repository orientation is in `AGENTS.md`; this file is the usage quick reference.

## Quick Reference

```bash
# Status & discovery
choam status                          # Dashboard: drives, repos, machines, catalog
choam drives                          # List configured drives + mount status
choam drives scan                     # Detect new drives via UUID

# Search (requires catalog-sync first)
choam search "Aliens"                 # FTS5 search across all machines
choam search --ext mkv,mp4 --min-size 1073741824  # Filter by type+size
choam search --cid QmABC123           # Exact CID lookup

# Sync & transfer
choam push media --to server           # Upload to remote
choam pull media --from server         # Download from remote
choam sync media desktop→laptop       # Bidirectional sync

# Catalog management
choam catalog-sync                    # Download + merge remote registries
choam catalog-sync --from server       # Sync from one machine
choam catalog-update --drive ext-4tb   # Incremental reindex
choam rebuild-index                   # Rebuild FTS5 from unified registry

# Content operations
choam diff server laptop               # Compare two machines by CID
choam move film --from server --to laptop  # Verified relocation
choam verify --machine server          # Check registered files still exist

# Replication planning
choam plan                            # Gap analysis vs replication policy
choam request-copy film --to laptop     # Queue a migration
choam fulfill                         # Execute pending migrations

# Content lifecycle
choam junk mark QmABC123              # Mark for deletion (reversible)
choam junk list                       # Show marked content
choam junk unjunk QmABC123            # Unmark (safe again)
choam junk purge                      # PERMANENTLY delete marked content

# Maintenance
choam catalog-purge                   # Remove macOS junk from registry
choam history                         # View sync history
choam config                          # Show/validate config
```

### Repository MOVE exclusions

Live repository MOVE saves supported exclusions when it admits the queue
entry. The same rules apply on retry and when checking which files may be
removed. Patterns can use literal names, `*` and `?` within a component,
a leading slash for root anchoring, and a trailing slash for directories.
Bracket classes, escaped patterns, and recursive `**` are refused before
admission. Excluded files and directories stay on the source.

Run queue processing with a version that supports scoped MOVE claims.
The SQLite queue refuses an older worker's claim on a filtered entry,
which may defer entries behind it until the worker is upgraded.

MOVE requires an existing trusted SSH host key for its selected route.
The connection checks, transfer, verification, and cleanup replay do
not enroll new host keys.

Run `choam move <repository> --from <source> --to <destination> --plan`
on the source machine. The JSON output separates eligible logical bytes,
bytes already verified at the destination, missing bytes, and conflicts.
Reported destination capacity comes from the nearest existing directory.
The projected free space subtracts missing logical bytes when no conflicts
are present. Filesystem allocation, snapshots, hard links, concurrent changes,
and physical drive independence require separate evidence. The plan does
not queue a transfer or authorize cleanup. Source capture is limited to
100,000 entries and a five-minute deadline.

Add `--plan-catalog <private-mapping.json>` for historical copy evidence
in the MOVE plan. The JSON mapping contains `index` (absolute path
to the local offline index), `sourcePhysicalDevice` (the UUID for the
physical device holding the source filesystem), and `physicalDevices` (up
to 256 entries with `origin`, `root`, and `physicalDevice` UUIDs). Use the
same physical device UUID for all roots on that device.

The plan counts catalog matches on mapped devices other than the supplied
source device. Searches check at most 1,024 distinct digest and size pairs
and 256 locations per pair, in up to five seconds of the overall planning
budget between database operations. Incomplete lookups are counted separately.
Results depend on the mapping and published digests. They do not establish
accessibility, current content integrity, or permission to reclaim space.

`choam reclaim-plan --from <source> --to <destination> --target-bytes <bytes> <repository> …`
uses the same read-only checks to rank up to eight selected repositories
within a shared five-minute budget. It ranks a fully verified destination
ahead of proposals requiring transfer, then uses candidate allocation to
order proposals in each group. Allocation candidates exclude files with
retained hard links or unknown link counts. Snapshots and shared extents can
reduce the space actually freed. Candidate byte counts are per repository
and must not be added across overlapping proposals.
Schema 2 reclamation reports give empty source selections and zero
candidate allocation their own review outcomes. An empty selection
has no minimum independently verified copy count.

The MOVE report includes observation times, route, excluded entry
counts and examples. An excluded subtree counts as one entry. A failed source
or destination check returns a reason in its proposal. The ranked report never
queues a transfer or authorizes cleanup.

Both planning commands accept `--plan-devices <private-mapping.json>`. Schema 5
MOVE output reports an independently verified destination only when the
captured source and freshly verified destination are bound to different
operator-assigned physical device UUIDs. The mapping JSON has `schema: 1`
and a `repositories` object keyed by repository name. Each value has
`destinationMachine` (the enrolled Darkmesh UUID) plus `source` and
`destination` objects with `path` (canonical mounted root), `device` and
`inode` (decimal strings from that root), and `physicalDevice` (UUID).
Give volumes on the same physical device the same UUID.

The source validates its local root and the destination checks its enrolled
machine and root over trusted SSH. Matching destination files must be on
the mapped filesystem before and after hashing. Missing mappings leave
physical independence unknown. The count covers only the checked destination,
so a zero lower bound does not establish that other copies are absent.
Ranked plans prioritize proposals with verified copies on a mapped independent
device. The plan provides no authority to remove data.

Registry reconciliation can prove a `sha256:<digest>` location and the
canonical base32 raw CIDv1 derived from the same full-file SHA-256.
When a UnixFS CIDv1 conflicts with those identities, CHOAM can run the
local Kubo hash-only importer and record an exact alias for the guarded file.
Catalog-enabled cleanup retains the source if the importer cannot establish
the existing identity.

`choam move-cleanup <attempt-id> --apply-registry` can reconcile an
interrupted authorization after independently verifying the destination
again and checking that the source is absent in its recorded parent.
CHOAM records that observed absence separately from a confirmed unlink.
Replay never removes a source file.

Before removing a verified source, CHOAM stages it in a private
`.choam-move-<attempt-id>` directory beside the original. It rechecks the
staged file's identity and digest before unlinking it. A retained staged
file appears in `choam move-cleanup <attempt-id>`. Full source-row
reconciliation requires both original and staged source absence. When a
recorded cleanup failed, replay can record the freshly verified destination
while retaining the source registry row.

`choam move-cleanup <attempt-id> --restore-staged` restores the original
name using a hard link on the same filesystem. It refuses a different file
at that name, a changed parent directory, and non-regular staged files.
The staged link is retained for inspection and does not duplicate file bytes.

For stable catalog correlation, an operator can map CHOAM destination profile
names to their enrolled Sietch origin UUIDs in the private JSON object
`~/.choam/observation-identities.json`. Use canonical lowercase UUID values
and the same enrolled machine IDs used by Darkmesh. New cleanup receipts
carry the origin binding. `choam offline-catalog reconcile` matches those
receipts by origin after a profile rename, and uses the supplied machine
name for legacy receipts. This mapping records an operator assertion and
does not change transfer or cleanup authorization.

### Offline catalog maintenance

When a verified paged replacement changes more than 8,192 paths in a
search-enabled index, CHOAM indexes it in batches of at most 512 rows.
The published root and its scan receipt change together after staging
finishes. Subsequent maintenance removes retired rows in the same
bounded batches. The active revision remains searchable throughout
staging and cleanup.

A withdrawal snapshot hides an indexed root at commit when the
index already uses revision slots or the root exceeds 8,192 rows.
Maintenance pulls and repeated local withdrawal commands reclaim
the hidden rows in batches. A committed withdrawal therefore means
the root is gone from catalog results, while local cache cleanup may
still be pending.

This path upgrades the local SQLite schema. A writer that predates
revision-based activation needs a separate compatible index. Preserve
the existing index and rebuild a compatible copy from published
catalogs if rolling back the writer.

`choam offline-catalog maintain /absolute/path/to/maintenance.json` runs the
same bounded operation for manual and scheduled refreshes. Store this
configuration privately alongside the local catalog index.

For a Server Monitor job configured with `requiresCompletionReceipt`, pass
`--completion-receipt`. The cycle writes the matching
`SERVER_MONITOR_JOB_RUN_ID` receipt to stdout after releasing the maintenance
lock if all launched work is known to have finished. A local scan can return
a permission error alongside the receipt. An unsuccessful peer pull or a
timed-out stage leaves admission held for inspection. A receipt can cover a
bounded cycle that leaves catalog pages for a later run.

```json
{
  "format": 1,
  "sietchExecutable": "/absolute/path/to/sietch-cli",
  "indexPath": "/absolute/path/to/search.sqlite",
  "sshConfigPath": "/absolute/path/to/peer-ssh.conf",
  "enrollmentPaths": ["/absolute/path/to/enrollment.json"],
  "peers": [
    {
      "host": "storage-peer",
      "origin": "11111111-1111-4111-8111-111111111111",
      "root": "22222222-2222-4222-8222-222222222222"
    }
  ],
  "scanSeconds": 60,
  "maxEntries": 10000,
  "maxHashBytes": 1610612736,
  "totalSeconds": 110,
  "publishSeconds": 8
}
```

The SSH alias must have a trusted host key. The sender offers a compact delta
from the preceding revision when smaller than the snapshot. A receiver that
misses a revision recovers from the latest scoped snapshot. The local SQLite
transaction applies each delta and its cursor together. Scan and exchange
failures preserve the last committed observations.
An incomplete paged pull saves verified pages and exits with status 75.
Its revision becomes active only after all manifest pages verify.
Publishing can read a matching committed Sietch row index directly. Older
observations and observations without a matching row index still use the
bounded local JSON ingestion path. For identifiable UTF-8 observations,
rows and the next record position are committed together in a private
SQLite stage beside the observation. A deadline can defer ingestion
without requiring a repeat of the completed prefix. Changed observation
identity resets the stage. An incomplete stage cannot be published.

Each cycle rotates its starting item across local scans and peer pulls.
The cursor is stored beside the index under the maintenance lock. A local
scan reserves time to publish within the cycle deadline. Set
`publishSeconds` between 1 and 120 and below `totalSeconds` to accommodate
larger catalog publications.

Set `continuationScanSeconds` to allow a longer scan after Sietch returns
exit 75 with saved work. The allowance applies when that root next comes up
in the normal rotation. It must be at least `scanSeconds`, and together with
`publishSeconds` and 12 seconds for process exit must fit within
`totalSeconds`. Later in a cycle, a continuation starts only if its full
configured window still fits. Otherwise the root keeps its saved work and
its place in the rotation. A successful scan clears the allowance. A
temporary failure, including an access denial, preserves an existing
continuation so the same window is available after recovery.
If a completed scan's publication is interrupted, maintenance tries publishing
the installed catalog on that root's next turn before running another scan.

For a root that needs a longer final live pass, set
`extendedContinuationSeconds` above `continuationScanSeconds` and at most
3600. It applies only after an ordinary continuation has run out of time
and that local root is first in the regular rotation. That cycle runs only
that root's scan and publication. Other
roots and peers keep their turns, and their normal time limits still apply.
Set the Infrastructure Agent job timeout above the extended allowance plus
`publishSeconds` plus 14 seconds, with room for scheduler startup. The
entry and hash budgets still apply.
Each time-limited ordinary continuation allows one extended attempt. An
interrupted extended attempt returns the root to ordinary continuation on
its next turn.

Set `activationRetrySeconds` to allow a longer local-only retry for a fully
prepared peer catalog. It must be between 34 and `totalSeconds`, and includes
two seconds reserved for process exit. Ordinary peer pulls keep their
34-second limit. When the longer window does not fit later in a cycle, the
prepared work waits for the root's next turn.
After a scheduled local-only attempt defers, the next pull rechecks
the peer for a newer manifest or withdrawal. A manual
`pull --prepared-only` can continue staged work through multiple
offline attempts without opening an SSH connection.

`choam offline-catalog reconcile <index> <origin> <root> <machine> <root-path>`
compares local MOVE cleanup attempts with one explicitly mapped published
catalog root. It reads at most 100 journal rows per invocation. Pass
`--after <cursor>` when the JSON report sets `more`. The cursor advances
over unrelated rows too, so a page with no findings can still have more work.
Start at the beginning after compacting or replacing the journal database.
The report includes the catalog entry's content verification timestamp and
its order relative to the MOVE verification record. A recent catalog
observation can reuse a digest verified before the MOVE.
The report also supports an explicit local metadata probe. Use
`--local-root-identity <device:inode>` with a trusted Unix device and inode
record for the enrolled root. The root must resolve to the supplied path
and match that identity before inspecting up to one local path per finding.
If the root changes during the probe, path observations are discarded.
These are filesystem metadata observations. A matching size does not confirm
current file content or readability. Probes perform no remote calls.

Use `--storage-observations <absolute-cache-path>` together with
`--destination-mount <absolute-mount-path>`. It reads a local Server Monitor
storage cache and finds the exact mount under the same enrolled UUID as the
catalog origin. It records the observation's time and its order relative to
each MOVE verification record. An absent mount was absent from the cached
listing. This does not establish present availability or the identity of the
physical device behind a mount path. With neither optional check configured,
reconciliation only reads the journal and catalog.

Schema 6 includes recommended read-only checks and counts for the current
page. For example, an absent destination catalog entry calls for comparing
the destination and catalog, and an unresolved cleanup calls for inspecting
the exact attempt ID. `--max-observation-age-seconds` flags evidence older
than the supplied threshold (default one day). Revision, exchange, content
verification and mount times are evaluated separately. The age of an
immutable catalog revision does not establish how recently the drive was
scanned.
