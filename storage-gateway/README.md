# Storage gateway preview

A local single-object adapter for a trusted source and private, pre-existing hot cache directory.
Use a separate healthy destination with space for the whole object plus headroom. Keep the
manifest and cache writable only by their owner. Never point the cache at an untrusted tree.
No system service, scheduled activity, public listener or automated deletion.

```sh
choam gateway index --source /archive/example.bin --manifest example.map
choam gateway promote --source /archive/example.bin --manifest example.map --cache /fast/private --registry registry.db
choam gateway serve --source /archive/example.bin --manifest example.map --cache /fast/private --registry registry.db
```

Index reads the entire file. Do that once on healthy ingest. Never index a failing disk just to
enable playback. The trusted text map contains CHOAM-RANGE-1, byte length, whole SHA-256 and one
SHA-256 per 4 MiB block on separate lines. Maximum one million blocks per nonempty file.
Compare the whole hash with independent catalog evidence before trusting the map.

Set CHOAM_GATEWAY_TOKEN to a random secret of at least 32 characters for serve. Supply it
in the Authorization Bearer header. Use a private local client. The server binds IPv4 loopback
on an ephemeral port unless --port is given. HEAD returns metadata without recall. GET accepts
one byte range, including open and suffix forms. A successful first block starts one background
promotion per session. Requests share a fair source lock. Cached reads bypass that lock.
A stalled filesystem call can still tie up a worker. Missing data after a fault yields 503 or
a truncated response if headers already went out. Retry from the last verified offset.
Restart explicitly with the same manifest and a healthy equivalent source to continue.
A corrupted cached block requires operator review. Never overwrite it silently.

The cache is a set of verified blocks, not a normal standalone media file. Promotion rechecks
the complete digest. No backup receipt, replication guarantee or storage power action follows.
The caller must ensure the source is safe to access and remains correctly mounted.
Missing registry policy defaults to the drive class (--drive-tier, default WARM) and IMPORTANT
protection. Explicit HOT pins the cache. PRECIOUS and --pin prevent expiration. A stronger
local protection floor persists. Other requests renew a 30-day review date. Expiry only
permits review. Policy is loaded at session start. Reopen after editing it.
