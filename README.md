# ToyKV

[![Java 25](https://img.shields.io/badge/Java-25-orange.svg)](https://openjdk.org/projects/jdk/25/)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)

A minimalist, toy key-value store in Java 25 with Bitcask-style disk persistence.

---

## Features

- **Minimal Dependencies**: Built on Java 25 standard library features (`com.sun.net.httpserver` and Records). The only runtime dependencies are SLF4J and Logback for logging, bundled into a single fat JAR.
- **Persistence**: Bitcask-style append-only segment files with an in-memory key directory. Data survives restarts.
- **Simple HTTP Interface**: REST-style `GET`/`PUT`/`DELETE` on `/kv/{key}`, easily queryable with `curl` or any HTTP client.

---

## Architecture & How It Works

### Storage

Each node stores its data in `data/<port>/` (relative to the working directory) as numbered segment files (`000001.log`, ...). Every write appends a record to the active segment. An in-memory key directory maps each key to the segment and offset of its latest value, so a read is one disk read. Records carry no timestamp or version. On startup the node replays its segments in id order, so the last record for a key wins, to rebuild the key directory, and discards a partially written record at the end of the last segment.

Compaction (`Bitcask.compact()`) rewrites the live records of all segments into one new segment and deletes the old files. It also writes a hint file (`NNNNNN.hint`) listing each key's location, which lets startup rebuild the key directory for that segment without reading its values. A missing or invalid hint is ignored and the segment is scanned instead. Nothing triggers compaction automatically yet.

---

## Prerequisites

- **Java 25** or later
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

The node takes its port as the only argument.

```bash
java -jar target/toykv-1.0-SNAPSHOT.jar 8080
```


---

## Command Reference

ToyKV exposes a REST-style HTTP API. The key is in the path and the value is the request body.

| Method   | Path          | Description                                   | Response                          |
| :------- | :------------ | :-------------------------------------------- | :-------------------------------- |
| `GET`    | `/ping`       | Health check                                  | `200 PONG`                        |
| `GET`    | `/kv/{key}`   | Fetch a value                                 | `200 <value>` or `404`            |
| `PUT`    | `/kv/{key}`   | Store the request body              | `201`                             |
| `DELETE` | `/kv/{key}`   | Delete a key                                  | `204` or `404` if the key is absent |

---

## Usage Examples

### 1. Ping a node

```bash
curl http://localhost:8080/ping
# Output: PONG
```

### 2. Set a key

```bash
curl -X PUT -d "alice" http://localhost:8080/kv/user
```

### 3. Read the key

```bash
curl http://localhost:8080/kv/user
# Output: alice
```

### 4. Delete a key

```bash
curl -X DELETE http://localhost:8080/kv/user
```

---

## License

This project is licensed under the [MIT License](LICENSE).
