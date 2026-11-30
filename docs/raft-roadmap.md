# Making ToyKV Distributed with Raft

Today `KvHandler.replicate()` forwards each write to every peer with `X-Replicated: true`. It doesn't wait for a majority, doesn't retry, has no leader, and lets replicas diverge when a node is down. Raft replaces it.

This roadmap builds a minimal, correct Raft (leader election + log replication + persistence) with JSON-free plain HTTP RPCs, using the same JDK-only approach as the rest of the project (`com.sun.net.httpserver`, `java.net.http.HttpClient`).

## Scope

In scope:
- Leader election
- Log replication and commit
- Persistent state (term, vote, log)
- A replicated state machine on top of `Store`
- Client writes and reads that go through the leader

Out of scope (read about them later, in the paper's sections 6 and 7):
- Cluster membership changes
- Log compaction and snapshots
- Pre-vote and leader leases
- Client session deduplication

## Reading first

1. The Raft paper, "In Search of an Understandable Consensus Algorithm" (extended version). Read sections 5 and 8, and keep **Figure 2** open while you code. Figure 2 is the specification. Every rule in it exists for a reason.
2. The Raft visualization at https://raft.github.io, to watch elections and replication.
3. The MIT 6.824 Raft lab notes and the "students' guide to Raft" for common mistakes.

## Core ideas in one page

- Each node is a **follower**, **candidate** or **leader**.
- Time is split into **terms**. A term has at most one leader. Any message with a higher term makes the receiver adopt that term and become a follower.
- A follower that hears nothing from a leader for a randomized **election timeout** becomes a candidate, increments its term, votes for itself and asks for votes.
- A candidate that gets votes from a **majority** becomes leader and sends **heartbeats**.
- The leader appends client commands to its **log** and replicates them with `AppendEntries`.
- An entry is **committed** once it is stored on a majority. Committed entries are **applied** to the state machine (`Store`) in log order.

## Design for ToyKV

### Node identity and config

`App` currently takes `port peer1 peer2`. Keep that, and use the node's own URL as its id. Cluster size is `peers.length + 1`, and a majority is `size / 2 + 1`. Every node must be started with the full, same peer set.

### Package layout

```
io.github.ashez2000.toykv.raft
  RaftNode.java        state machine of roles, timers, RPC logic
  LogEntry.java        record LogEntry(long term, byte[] command)  (index = position in log)
  RaftLog.java         persistent log (file backed)
  RaftState.java       persistent currentTerm + votedFor
  RaftRpc.java         HTTP server side handlers + client side senders
  Command.java        record Command(op, key, value) with encode/decode
```

### RPC endpoints (internal, on the same HTTP server)

| Method | Path                  | Purpose                          |
| :----- | :-------------------- | :------------------------------- |
| `POST` | `/raft/request-vote`  | `RequestVote` RPC                |
| `POST` | `/raft/append-entries`| `AppendEntries` RPC (also heartbeat) |

Use a simple text/line format for the body to avoid a JSON dependency, for example `key=value` lines, or `DataOutputStream` binary. Entries are length-prefixed. Pick one and write an encode/decode pair with a round-trip test.

### Client API changes

| Request | Behavior |
| :------ | :------- |
| `PUT /kv/{key}`, `DELETE /kv/{key}` on the leader | Append to the log, wait until applied, then respond (`201`, or `204`/`404` for delete) |
| `PUT`/`DELETE` on a follower | `307 Temporary Redirect` with `Location: <leaderUrl>/kv/{key}`, or `503` if no leader is known |
| `GET /kv/{key}` | Served by the leader only (see Step 9) |
| `GET /raft/status` | Debug: role, term, leader, commitIndex, lastApplied, log length |

Remove `replicate()` and the `X-Replicated` header from `KvHandler` once Raft owns replication.

### Concurrency model

Keep it simple and correct:

- One `ReentrantLock` (or `synchronized`) guards **all** Raft state: role, term, votedFor, log, commitIndex, nextIndex, matchIndex.
- **Never hold that lock during an HTTP call.** Copy what you need, release the lock, send, then re-take the lock to process the response. Always re-check that the term and role haven't changed since you sent the request.
- Use one scheduler thread for the election timer and the heartbeat timer. Use virtual threads (already in use in `App`) for outgoing RPCs.
- Apply committed entries in a single dedicated applier thread, so the state machine sees entries strictly in order.

## Step-by-step plan

### Step 1: Persistence primitives

Raft is only correct if these survive a crash and are written **before** replying to an RPC:

- `currentTerm` and `votedFor`
- the log

Implement:

- `RaftState`: write `term` and `votedFor` to `data/<port>/raft-state` using write-to-temp, `fsync`, then atomic rename (`Files.move(..., ATOMIC_MOVE)`).
- `RaftLog`: an append-only file of length-prefixed entries `| term (8) | cmdLen (4) | cmd |`, plus an in-memory `List<LogEntry>`.
  - Needs `append(entry)`, `get(index)`, `lastIndex()`, `lastTerm()`, `truncateFrom(index)` and `sync()`.
  - Use a CRC per record like your Bitcask codec, and drop a torn record at the tail on startup.
  - Use **1-based** indexes with a dummy entry at index 0 (`term 0`). This removes most off-by-one special cases.
- Tests: write, close, reopen, read back. Truncate then reopen.

Do this first. Persistence bugs are the hardest to find later.

### Step 2: Node skeleton and roles

`RaftNode` fields:

```
// persistent
long currentTerm; String votedFor; RaftLog log;
// volatile
long commitIndex = 0, lastApplied = 0;
Role role = FOLLOWER; String leaderId;
// leader only, reinitialized on every election win
Map<String,Long> nextIndex, matchIndex;
```

Add a helper `stepDown(long newTerm)`: set `currentTerm = newTerm`, clear `votedFor`, persist, become follower. Call it whenever **any** request or response carries a higher term.

### Step 3: Election timer and RequestVote

Follower and candidate:
- Pick a random timeout in a range (for example 300-600 ms). Re-randomize on every reset.
- Reset the timer **only** when you receive a valid `AppendEntries` from the current leader or **grant** a vote. Do not reset it on rejected votes or stale messages.

On timeout, become candidate:
1. `currentTerm++`, `votedFor = self`, persist.
2. Reset the election timer.
3. Send `RequestVote(term, candidateId, lastLogIndex, lastLogTerm)` to all peers in parallel.
4. Count votes. On a majority (counting yourself) **and** still a candidate in the same term, become leader.

`RequestVote` handler, following Figure 2:
1. If `req.term < currentTerm`, reject.
2. If `req.term > currentTerm`, `stepDown(req.term)`.
3. Grant only if `votedFor` is null or equals the candidate **and** the candidate's log is at least as up to date as yours: higher `lastLogTerm`, or equal `lastLogTerm` with `lastLogIndex >=` yours.
4. Persist `votedFor` **before** replying.

Milestone: start 3 nodes and see exactly one leader elected. Kill the leader, and see a new one elected in a higher term. Use `/raft/status` to check.

### Step 4: Heartbeats

On becoming leader:
- Set `nextIndex[peer] = log.lastIndex() + 1` and `matchIndex[peer] = 0` for each peer.
- Immediately send an empty `AppendEntries` to everyone, then repeat every ~100 ms. The heartbeat interval must be well under the minimum election timeout.

`AppendEntries(term, leaderId, prevLogIndex, prevLogTerm, entries[], leaderCommit)` handler, skeleton for now:
1. If `req.term < currentTerm`, reply `success=false` with the current term.
2. Otherwise `stepDown` if the term is higher, or if you are a candidate in the same term. Record `leaderId` and reset the election timer.

Milestone: with heartbeats running, no new elections occur. Stop the leader, and a follower takes over.

### Step 5: Log replication

Leader, per peer, in a loop triggered by heartbeats and by new client commands:
- Send entries from `nextIndex[peer]` onward, with `prevLogIndex = nextIndex - 1` and the term at that index.
- On success: `matchIndex[peer] = prevLogIndex + entries.size()`, `nextIndex[peer] = matchIndex[peer] + 1`.
- On failure (log mismatch): decrement `nextIndex[peer]` and retry. For speed, the follower can return a hint such as its last log index. The plain decrement is enough for a toy.

Follower `AppendEntries` handler, the full version:
1. Reject if `req.term < currentTerm`.
2. Reject if the log has no entry at `prevLogIndex`, or the entry's term differs from `prevLogTerm`.
3. For each incoming entry: if an existing entry at that index has a **different term**, truncate the log from there, then append the rest. If it matches, skip it. **Do not truncate when entries already match**, because a delayed duplicate RPC would otherwise delete valid entries.
4. Persist (`fsync`) before replying `success`.
5. If `leaderCommit > commitIndex`, set `commitIndex = min(leaderCommit, index of last new entry)`.

### Step 6: Commit rule (the subtle one)

The leader advances `commitIndex` to the largest `N` such that:
- `N > commitIndex`
- a majority of `matchIndex[i] >= N` (counting the leader's own log)
- **`log[N].term == currentTerm`**

The last condition is required for safety. A leader must never count replicas to commit an entry from an **older term** directly. That entry becomes committed indirectly when a current-term entry after it commits. See Figure 8 of the paper.

To make this work soon after an election, have a new leader append a **no-op entry** in its own term right away. Without it, old entries can't commit until a client write arrives.

Add a test for the Figure 8 scenario if you can, or at least walk through it by hand.

### Step 7: Apply to the state machine

Define `Command` with `PUT(key, value)` and `DELETE(key)` and a binary encoding. A no-op is an empty command.

Applier thread:
- Wait until `commitIndex > lastApplied`.
- For each index in `(lastApplied, commitIndex]`, decode the command and call `store.set` or `store.del`, then bump `lastApplied`.
- Complete a `CompletableFuture<ApplyResult>` that the client request is waiting on, keyed by log index. The result carries the `del` boolean so `DELETE` can still return `204` or `404`.

Restart behavior: `lastApplied` and `commitIndex` are not persisted, so after a restart a node re-applies the log from index 1 once it learns the commit index. `put` and `delete` are idempotent, so this is safe. Keep the apply path free of side effects other than the store.

### Step 8: Wire client writes

In `KvHandler`:

1. If this node isn't the leader, respond with a redirect or `503` as described above.
2. Otherwise `raft.propose(command)`:
   - Take the lock, append `LogEntry(currentTerm, command)`, `fsync`, remember `index`.
   - Register a future for `index`, then trigger replication to peers right away.
   - Wait for the future with a timeout (for example 2-5 s). On timeout, respond `503` and tell the client the outcome is **unknown**. The entry may still commit.
3. If leadership is lost while waiting (the node stepped down or the entry at `index` was overwritten), complete the future exceptionally and respond `503`, so the client retries on the new leader.

Check on apply that the entry's term still matches the one you proposed, to detect overwrite.

### Step 9: Reads

Pick one and document it:

- **Simple, linearizable:** route `GET` through the log as a command and answer after it applies. Correct, and slow.
- **Leader read with a heartbeat check:** the leader records `commitIndex` as the `readIndex`, confirms leadership by getting a majority heartbeat response afterward, waits for `lastApplied >= readIndex`, then reads the store. This is the ReadIndex approach from section 8 of the paper.
- **Stale local read:** any node answers from its store. It is easy and fast but can return old data. Fine as an explicit opt-in (for example `?stale=true`).

Start with the first option, then try the second.

### Step 10: Turn off the old replication

- Delete `replicate()`, `REPLICATED_HEADER`, and the `http` client from `KvHandler`.
- `KvHandler` takes a `RaftNode` and no longer calls `store.set`/`store.del` directly. Only the applier thread does.
- Update `start.sh` and the README to describe the new cluster behavior (leader, redirects, `curl -L` to follow them).

## Testing

In-process tests, with a small test harness that starts N `RaftNode`s on different ports:

- Exactly one leader is elected, and a leader exists in a bounded time.
- At most one leader per term, checked by polling `/raft/status` on all nodes.
- Kill the leader. A new leader emerges and committed data is still readable.
- A write acknowledged to a client survives a leader crash.
- A minority partition (simulate by making a node's RPC sender drop messages) can't commit. After healing, its uncommitted entries are overwritten and it converges.
- Restart every node and check that the data and the term persist.
- Concurrent writes from many threads produce identical logs on all nodes. Compare the log files or the final stores.

Add a pluggable "transport" interface (`send(peer, rpc)`) so tests can drop, delay or reorder messages without real sockets. This one abstraction gives you most of your failure testing.

Also run it by hand with `start.sh`, `kill -9` on nodes, and `curl -L`.

## Debugging tips

- Log every state change with `node, term, role` and every RPC with term and indexes. Most bugs show up in two nodes' logs side by side.
- The usual bugs: holding the lock during an RPC (deadlock), acting on a stale response after the term changed, not resetting `votedFor` on a new term, an off-by-one in `prevLogIndex`, truncating on a matching entry, resetting the election timer on a rejected vote, and committing an old-term entry by counting replicas.

## Suggested order

1. Read the paper (sections 5, 8) and Figure 2
2. Persistence: `RaftState` and `RaftLog` with tests
3. Roles, terms and `RequestVote` (election works, no log yet)
4. Heartbeats (leader is stable)
5. `AppendEntries` with log matching and replication
6. Commit rule and the no-op entry
7. Applier thread feeding `Store`
8. Client write path with leader redirect
9. Reads
10. Remove the old peer replication and update the docs
11. Failure tests with the pluggable transport

You'll have a correct replicated store after step 8.

## Known limits of this design

- No snapshots, so the log grows without bound and a new or very slow node replays everything.
- A static cluster. Adding or removing nodes needs membership changes (joint consensus or single-server changes).
- A client that retries after a timeout can apply the same write twice. Fixing that needs client ids and sequence numbers, with deduplication in the state machine.
- The command parser and the `Store` still treat values as UTF-8 strings.
- HTTP with one request per RPC is slow and has no authentication. That's fine for learning.

I can implement any of these steps in the repo, starting with `RaftState` and `RaftLog`, if you'd like.
