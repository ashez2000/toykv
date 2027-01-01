# Making ToyKV Distributed
Goal: run ToyKV on several equal nodes that each hold all the data. Any node accepts reads and writes and copies writes to its peers (peer-to-peer replication).
Today ToyKV is a single node. `App` takes a port, opens a `Store` in `data/<port>`, and serves `GET`, `PUT` and `DELETE` on `/kv/{key}` through `KvHandler`. Nothing is replicated.
Stack: the JDK only (`com.sun.net.httpserver`, `java.net.http.HttpClient`), like the rest of the project.
Design in short:
- **No leader, full replication.** Every node stores every key. The peer set is static and read from a config file. Every node starts with the same list.
- **Writes are local first.** The node that receives a write stamps it with a version, applies it to its own store, and answers the client. It then pushes the write to every peer in the background.
- **Reads are local.** A node answers from its own store. A read can be stale until replication catches up.
- **Last writer wins.** A version is `(timestamp, nodeId)`. A node keeps the higher version and ignores a lower or equal one, so duplicates, retries and reordering are harmless. A delete is a write of a **tombstone**, so it has a version too.
- **Repair fixes what a push missed.** A periodic pass pushes each node's entries to every peer. It brings back a node that was down and covers pushes that failed. There are no replication logs and no version vectors.
- The version lives in the Bitcask record header and keydir, so comparing versions needs no disk read.
Trade-offs to keep in mind:
- Two concurrent writes to one key are resolved by LWW. One is discarded, even if it was acknowledged.
- Versions use wall-clock time, so clock skew between machines can make an older write win. Acceptable for a toy, and stated in the README.
- A write acknowledged by one node can be lost if that node dies before any peer receives it.
- The system is eventually consistent. There are no read-your-writes guarantees across nodes.
Out of scope: leader election, consensus, strong consistency, conflict-preserving types (vector clocks, CRDTs), multi-key operations and dynamic membership.
Work through the tasks in order. Each task leaves the tests green. The suggested commit message follows each task.
## Tasks
- [ ] **1. Add a cluster config**
  - Add `ClusterConfig`, loaded from a properties file passed to `App` (for example `--config cluster.properties`). It holds this node's integer id, and the id and URL of every peer.
  - Reject a peer list that contains this node or repeats an id or URL.
  - Keep the single-node default: with no config, `App` behaves as it does today.
  - Commit: `Add cluster config`
- [ ] **2. Add the version to the record format**
  - Add a `Version(long timestamp, int nodeId)` record in `storage`, `Comparable`: timestamp first, then `nodeId` as the tie-break. Node ids are integers, so the header stays a fixed size.
  - Add `Version version` and a `tombstone` flag to `Entry`, and put them in the `RecordCodec` header: `| crc32 (4) | timestamp (8) | nodeId (4) | keyLen (4) | valLen (4) | flags (1) | key | value |`.
  - Flags keep the existing `deleted` bit, which removes the key from the keydir and lets compaction drop it. Add a `tombstone` bit for a **versioned delete**: a record with an empty value that stays in the keydir and survives compaction, so its version can still win a comparison.
  - Add `version` and `tombstone` to `KeyDirEntry`. Recovery sets them from the record, and compaction copies them through unchanged.
  - Update `HEADER_SIZE`, the CRC range, the codec tests (including the fixed `valLen` offset in the absurd-length test) and the format docs. Existing `put` and `delete` write version `0`. Old data directories become unreadable, so delete them.
  - Commit: `Add version to record format`
- [ ] **3. Add versioned reads and writes to Bitcask**
  - Add `Bitcask.putIfNewer(key, value, version, tombstone)`. Under the write lock it compares `version` with the keydir entry's version, which is in memory. It appends the record only if the new version is greater (or the key is absent), and returns whether it wrote. An equal or lower version is a no-op.
  - Add `Bitcask.getVersioned(key)` returning `Optional<VersionedValue(Version, boolean tombstone, byte[] value)>`. A tombstone is returned, not hidden. Plain `get` returns empty for a tombstone, and `containsKey` and `size` do not count tombstones.
  - Add `Bitcask.keys()`, a snapshot copy of the keys taken under the read lock, tombstones included. Later writes do not change the returned list. The repair pass uses it to walk the store without holding a lock for the whole run.
  - Tests:
    - an older version never overwrites a newer one
    - a tombstone beats an older put, and a put beats an older tombstone
    - exactly one of several concurrent `putIfNewer` calls with the same version wins
    - versions and tombstones survive close and reopen, and survive compaction
    - `keys()` ignores later writes
  - Commit: `Add versioned reads and writes to Bitcask`
- [ ] **4. Use versions in Store**
  - Add `Store.getVersioned(key)`, `Store.putIfNewer(key, value, version, tombstone)` and `Store.entries()`. `entries()` walks `Bitcask.keys()` and returns each key with its `VersionedValue`, tombstones included. A key that is gone mid-walk is skipped.
  - Add a per-node monotonic timestamp source: `max(System.currentTimeMillis(), last + 1)`.
  - Define the wire encoding of an entry for peer calls: `| timestamp (8) | nodeId (4) | tombstone (1) | value |`, with a round-trip test.
  - Commit: `Expose versions in Store`
- [ ] **5. Add the internal replication endpoint**
  - `PUT /internal/kv/{key}` takes an encoded entry, calls `Store.putIfNewer`, and returns `200` whether or not it wrote. Tombstones are accepted like any other entry.
  - Add a small `PeerClient` around `HttpClient` with a short timeout (for example 500 ms) and a `send(peer, key, entry)` method.
  - Test the endpoint with an in-process node, including an older version being ignored.
  - Commit: `Add internal replication endpoint`
- [ ] **6. Push writes to peers**
  - Add `Replicator.push(key, entry)`. It sends the entry to every peer in parallel on virtual threads and does not wait for the result. A failed send is logged and dropped. The repair pass fixes it later.
  - Test with a fake `PeerClient`: every peer gets the entry, and one failing peer does not affect the others or the caller.
  - Commit: `Push writes to peers`
- [ ] **7. Wire writes and reads into the handler**
  - `PUT` and `DELETE`: take a version from the timestamp source, call `Store.putIfNewer` (a tombstone for delete), answer the client, then call `Replicator.push`. `DELETE` answers `204` if a live value existed locally, else `404`, as today.
  - `GET` reads the local store and returns `404` for a missing key or a tombstone.
  - With no cluster config there are no peers, so nothing is pushed and the single-node behavior is unchanged.
  - Add `GET /status` returning the node id, the peers, and the local key count.
  - Commit: `Replicate client writes to peers`
- [ ] **8. Add a periodic repair pass**
  - Every minute (configurable), and once at startup, each node walks `Store.entries()` and pushes every entry to every peer with the internal `PUT`. A peer that already has the same or a newer version ignores it.
  - This brings back a node that was down: the other nodes push their entries to it on their next pass. It also re-sends any push that failed.
  - Run the pass on a virtual thread, and send peers one entry at a time with a small pause or a bounded number of concurrent sends, so it does not flood them.
  - Test: stop a node, write 100 keys on another, start the stopped node, run a pass, and check that the node has all 100 keys and a deleted key stays deleted.
  - Commit: `Add periodic repair pass`
- [ ] **9. Test the cluster**
  - Start three nodes in process. Check:
    - a write through any node becomes readable on all three
    - a delete through any node removes the key on all three
    - two nodes write the same key at about the same time, and all nodes end with the same value, the one with the higher version
    - a put on one node and a delete of the same key on another end identical on all nodes
    - a node that was stopped during writes has them after the next repair pass
    - an unreachable peer does not make writes on the other nodes fail or slow down
    - random writes from many threads on all nodes end with identical stores. Compare the final `key -> value` maps.
  - Commit: `Add peer-to-peer replication tests`
- [ ] **10. Update the scripts, load test and README**
  - Update `start.sh` to start several nodes from config files. Update `loadtest/kv.js` to spread requests across the nodes.
  - Describe the model in the README: every node holds all data, local reads, asynchronous push, LWW and clock skew, repair, the limits below, and how to add a node (add it to every config, restart the nodes, and the repair pass fills it).
  - Commit: `Document peer-to-peer replication in README`
## Known limits
- LWW drops one of two concurrent writes, even one that was acknowledged.
- Clock skew can make an older write win. Versions follow wall-clock time.
- A write can be lost if the node that took it dies before any peer got it.
- Reads are eventually consistent and can be stale.
- Every node stores all data, so the data set is limited by the smallest node.
- Tombstones are never removed, so deleted keys still take space.
- The repair pass pushes every entry to every peer, so it gets slow on large data sets and the traffic grows with the number of peers.
- Pushes are not retried. A peer that missed one waits for the next repair pass.
- Old data directories are unreadable after the record format change in task 2, so delete them.
- The peer list is static. Changing it is a manual restart.
- There are no operations across keys.
- HTTP without authentication or TLS.
## Later ideas
- Retry queue for failed pushes, or hinted handoff.
- Merkle-tree or digest-based anti-entropy, so repair only sends what differs.
- Vector clocks with sibling values, or CRDTs, to keep concurrent writes.
- Tombstone garbage collection once every peer has acknowledged the delete.
- Gossip for dynamic membership and failure detection.
