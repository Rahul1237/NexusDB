# ADR 0004 — Dependency versions

Status: accepted (Phase 1)

## Context

Maven Central's `latest` tag included pre-releases on 1 Dec 2026: Maven 4.0.0-rc-7, `maven-compiler-plugin` 4.0.0-beta-5, SLF4J 2.1.0-alpha1, and JUnit BOM 6.2.0-M1. jqwik 1.10.2 is the newest jqwik release and targets JUnit Platform 1. Protobuf-java 4.36.2 is published, while `grpc-protobuf` 1.86.0 depends on protobuf-java 3.25.9.

This machine had JDK 21.0.12.1 and no `mvn` on `PATH`.

## Decision

Versions locked in the parent POM:

| Artifact | Version | Why this one |
| --- | --- | --- |
| Maven distribution (wrapper) | 3.10.2 | Newest stable 3.x found. Maven 4 was a release candidate. SHA-256 `7d69999d218e025cf1c14691ba748a09706e47999bd505009403cef9d757c2df` |
| Maven wrapper scripts | 3.3.4 | `only-script` distribution from Maven Central |
| `maven-compiler-plugin` | 3.16.0 | Newest stable. Prerequisite Maven 3.6.3. `--release` 21 |
| `maven-enforcer-plugin` | 3.7.0 | Newest stable |
| `maven-surefire-plugin` | 3.6.1 | Newest stable |
| `maven-jar-plugin` | 3.5.1 | Newest stable. 4.0.0 was a beta |
| `maven-dependency-plugin` | 3.11.0 | Newest stable |
| JaCoCo | 0.8.16 | Newest release. 0.8.17 was a snapshot. Needs Maven 3.9.9 or newer |
| JUnit BOM | 5.14.4 | Matches jqwik. JUnit 6 is not used |
| jqwik | 1.10.2 | Newest release. Managed, not yet depended on |
| gRPC BOM | 1.86.0 | Release of 24 Nov 2026. Managed, not yet depended on |
| protobuf-java | 3.25.9 | The version `grpc-protobuf` 1.86.0 depends on |
| SLF4J API | 2.0.20 | Newest stable. 2.1.0 was an alpha. Managed, not yet depended on |
| JMH | 1.37 | Newest coordinate found on Maven Central |
| Testcontainers BOM | 2.0.5 | Imported so the version is fixed. No module depends on it yet |

GitHub Actions, observed on 1 Dec 2026: `actions/checkout` v7 (patch v7.0.1) and `actions/setup-java` v6 (patch v6.3.0). The workflow uses the major tags `@v7` and `@v6`. `setup-java` v4 is documented as deprecated. The workflow sets `java-version: "21"`.

The enforcer requires JDK 21 or newer and Maven 3.9.9 or newer, and bans PostgreSQL, SQLite, RocksDB, Jedis, Lettuce, H2, Derby, MapDB, LevelDB, and LMDB as dependencies.

## Deferred

`io.prometheus:prometheus-metrics-core` 1.10.0 is not on the classpath. On 1 Dec 2026 the Maven Central page for that artifact listed CVE-2026-102554. The dependency is reconsidered in the operations phase after a fresh advisory check.

## Consequences

Property-based tests stay on jqwik and therefore on JUnit 5 until a jqwik release supports JUnit Platform 6 and this ADR is revised. Protobuf is upgraded together with gRPC, not alone.
