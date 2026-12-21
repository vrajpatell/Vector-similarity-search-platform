# Operations: durability, backup, recovery

## Data directory

| path | contents |
|---|---|
| `{data}/indices/{index}/settings.json` | index settings |
| `{data}/indices/{index}/snapshot.bin` | last snapshot of live documents (CRC32C trailer) |
| `{data}/indices/{index}/translog.wal` | operations since that snapshot |
| `{data}/node.lock` | held by the running server; a second process cannot open the directory |
| `{data}/replaced/` | an index moved aside during a replacement that was interrupted (normally empty) |

Set the directory with `--data` / `VSE_DATA` and put it on persistent storage. With Docker, mount
a volume at `/data`. The server checks free space every second and refuses new documents below
`--disk-min-free-mb` (default 512 MiB) with `507 insufficient_storage_exception`. `/_stats`
reports `node.disk`, and `/_health` turns `yellow`.

## What an acknowledged write means

| durability | acknowledged once | survives process crash (SIGKILL, OOM) | survives power loss / kernel crash |
|---|---|---|---|
| `request` (default) | the WAL record is fsynced (group commit) | yes | yes |
| `async` | the WAL record is written to the OS | yes | all but the last ~1 s of writes |

A bulk request is acknowledged as a whole after one fsync, with per-item results. Within one
request, items are applied in order: an index followed by a delete of the same id ends deleted.
Across concurrent requests, the order in which records reach the WAL decides, and replay
reproduces the same result (sequence numbers). Snapshots, force merges, backups and restores
never drop an acknowledged write.

## Recovery behaviour

| situation found at startup | what happens |
|---|---|
| WAL ends in a torn or corrupt record (crash mid-write) | the tail is truncated; those writes were never acknowledged under `request` |
| WAL damaged **with intact records after the damage** | index unavailable (`503`); files untouched; restore from backup, or start with `-Dvse.wal.truncateCorrupted=true` to accept losing the records after the damage |
| `snapshot.bin` fails its checksum or cannot be decoded | index unavailable (`503`); files untouched; other indices keep serving |
| leftover `snapshot.bin.tmp` | deleted; the previous snapshot and the WAL are complete |
| leftover `*.staging-*` index or `replaced/` directory | kept and logged; inspect, then delete or restore by hand |
| `node.lock` held by another process | startup fails |

An unavailable index is listed under `node.unavailable_indices` in `/_stats`, and `/_health`
answers `503` with status `red` while any index is unavailable.

## Backups

Start the server with `--backup-dir /backups` (`VSE_BACKUP_DIR`). All backup routes need the
`manage` permission.

```bash
# back up some or all indices (each index is copied at one instant)
curl -X PUT  localhost:9400/_backup/nightly-2026-12-21 -H 'Content-Type: application/json' -d '{"indices": ["products"]}'
curl         localhost:9400/_backup                            # list
curl         localhost:9400/_backup/nightly-2026-12-21         # verify every checksum, return the manifest
curl -X POST localhost:9400/_backup/nightly-2026-12-21/_restore -H 'Content-Type: application/json' \
     -d '{"index": "products", "as": "products-restored"}'     # restores as a NEW index
```

How a backup is written:

- Each index is copied at a single instant: its live documents are collected under the index's
  write lock, which is released before any I/O.
- Indices are copied one after another, not at one shared instant.
- Files go into `.tmp-*` and are fsynced. The manifest, with a SHA-256 of every file, is written
  last. The directory is then atomically renamed into place.
- A crash leaves either no backup or a complete one, plus possibly a `.tmp-*` directory that is
  safe to delete.
- Backups are plain files. Copy them off the machine (object storage, another disk) to protect
  against losing the disk.

Restore verifies every SHA-256 and every snapshot CRC before it touches anything. It builds the
index through staging and refuses to overwrite an existing index (`400
resource_already_exists_exception`). To replace a live index, restore under a new name, check it,
then switch clients over or delete and re-restore.

### Offline restore into an isolated directory

With the server stopped, or into a different directory while it runs:

```bash
java -cp vse.jar io.vse.engine.BackupTool verify  /backups/nightly-2026-12-21
java -cp vse.jar io.vse.engine.BackupTool restore /backups/nightly-2026-12-21 products \
     --data /srv/vse-restore --as products
java -jar vse.jar --data /srv/vse-restore --port 9401     # inspect before switching over
```

The tool takes the directory's lock, so it cannot write into a directory a running server owns.

## Testing these claims

| claim | test |
|---|---|
| acknowledged writes survive SIGKILL, including mid-flush and mid-force-merge | `CrashRecoveryTest` |
| interrupted snapshot, crash between rename and WAL truncation | `StorageReliabilityTest` |
| corrupted snapshot / mid-log WAL corruption isolate the index and keep the files | `StorageReliabilityTest` |
| bounded decoding of corrupt lengths | `StorageReliabilityTest.corruptLengthsFailFastInsteadOfAllocating` |
| concurrent same-id writes, repeated ids in bulk, recovery after force merge | `StorageReliabilityTest`, `SearchIndexTest` |
| backup → isolated restore, tamper detection, point-in-time consistency | `StorageReliabilityTest` |
| low disk blocks documents but not reads or deletes; data-directory lock | `StorageReliabilityTest` |
