# ToyKV

[![Java 21](https://img.shields.io/badge/Java-21-orange.svg)](https://openjdk.org/projects/jdk/21/)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

A minimalist, toy key-value store in Java 21 with Bitcask-style disk persistence and peer-to-peer replication.

---

## Features

- **Minimal Dependencies**: Built on Java 21 standard library features (`com.sun.net.httpserver`, `java.net.http.HttpClient`, and Records). The only runtime dependencies are SLF4J and Logback for logging, bundled into a single fat JAR.
- **Peer-to-Peer Replication**: Writes (`SET`) automatically replicate across cluster peers.
- **Replication Loop Prevention**: Protects against distributed deadlocks and ping-pong forwarding loops via replication headers (`X-Replicated`).
- **Persistence**: Bitcask-style append-only segment files with an in-memory key directory. Data survives restarts.
- **Simple HTTP Interface**: REST-style `GET`/`PUT`/`DELETE` on `/kv/{key}`, easily queryable with `curl` or any HTTP client.

---

## Architecture & How It Works

### Replication Flow

When a node receives a write request from an external client:

1. It applies the write to its local store.
2. It forwards the request to all configured peers with an `X-Replicated: true` header.
3. Peer nodes apply the write locally but do not propagate it further, avoiding infinite replication loops.

```
 Client
   |
   | (PUT /kv/key)
   v
[Node 8080] ----(PUT with X-Replicated: true)----> [Node 8081]
     |
     +----------(PUT with X-Replicated: true)----> [Node 8082]
```

### Storage

Each node stores its data in `data/<port>/` (relative to the working directory) as numbered segment files (`000001.log`, ...). Every write appends a record to the active segment. An in-memory key directory maps each key to the segment and offset of its latest value, so a read is one disk read. On startup the node replays its segments to rebuild the key directory and discards a partially written record at the end of the last segment.

Compaction (`Bitcask.compact()`) rewrites the live records of all segments into one new segment and deletes the old files. It also writes a hint file (`NNNNNN.hint`) listing each key's location, which lets startup rebuild the key directory for that segment without reading its values. A missing or invalid hint is ignored and the segment is scanned instead. Nothing triggers compaction automatically yet.

Keys do not expire.

---

## Prerequisites

- **Java 21** or later
- **Maven 3.8+**

---

## Building

Build the executable JAR using Maven:

```bash
mvn clean package
```

The build uses the Maven Shade plugin to produce a single executable fat JAR at `target/toykv-1.0-SNAPSHOT.jar`. It bundles all dependencies (SLF4J and Logback) and sets `io.github.ashez2000.toykv.App` as the main class, so it runs with `java -jar`.

---

## Running

### Single Node

```bash
java -jar target/toykv-1.0-SNAPSHOT.jar 8080
```

### Multi-Node Cluster

Each node takes its port as the first argument, followed by URLs of its peer nodes.

#### Option 1: Using `start.sh` (Convenience Script)

Run a 3-node local cluster (`8080`, `8081`, `8082`):

```bash
chmod +x start.sh
./start.sh
```

#### Option 2: Running nodes manually

```bash
# Node 1
java -jar target/toykv-1.0-SNAPSHOT.jar 8080 http://localhost:8081 http://localhost:8082

# Node 2
java -jar target/toykv-1.0-SNAPSHOT.jar 8081 http://localhost:8080 http://localhost:8082

# Node 3
java -jar target/toykv-1.0-SNAPSHOT.jar 8082 http://localhost:8080 http://localhost:8081
```

### Stopping the Cluster

```bash
pkill -f toykv-1.0-SNAPSHOT.jar
```

---

## Command Reference

ToyKV exposes a REST-style HTTP API. The key is in the path and the value is the request body.

| Method   | Path          | Description                                   | Response                          |
| :------- | :------------ | :-------------------------------------------- | :-------------------------------- |
| `GET`    | `/ping`       | Health check                                  | `200 PONG`                        |
| `GET`    | `/kv/{key}`   | Fetch a value                                 | `200 <value>` or `404`            |
| `PUT`    | `/kv/{key}`   | Store the request body and replicate to peers | `201`                             |
| `DELETE` | `/kv/{key}`   | Delete a key and replicate to peers           | `204` or `404` if the key is absent |

---

## Usage Examples

### 1. Ping a node

```bash
curl http://localhost:8080/ping
# Output: PONG
```

### 2. Set a key on Node 8080

```bash
curl -X PUT -d "alice" http://localhost:8080/kv/user
```

### 3. Read the replicated key from Node 8081 or 8082

```bash
curl http://localhost:8081/kv/user
# Output: alice
```

### 4. Delete a key

```bash
curl -X DELETE http://localhost:8080/kv/user
```

---

## License

This project is licensed under the [MIT License](LICENSE).
