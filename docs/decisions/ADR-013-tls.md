# ADR-013 — TLS by Mbed TLS, carried with the compiler

**Status**: Accepted.
**Date**: 2026-12-27

## Context

`std.net` was not encrypted. A server can stand behind a proxy that is, but a client cannot: an
identity provider, a database in the cloud and every service on the internet speak TLS only. A
language whose programs are single files that run on macOS and Linux, and are to run on Windows,
needs one TLS that is the same on all three and asks the machine for nothing.

## Decision

**Mbed TLS 4.1 (the long-term branch, supported to March 2029) is in the repository as it was
released**, under `compiler/src/main/resources/nv/runtime/mbedtls/`: `library/`, `include/` and the
parts of `tf-psa-crypto/` that are compiled, with its `LICENSE` (Apache 2.0 or GPL 2, the user's
choice; Nordvest takes Apache 2.0). Two files beside it are ours, `nv_mbedtls_config.h` and
`nv_crypto_config.h`, which the library reads after its own configuration: no DTLS, no sockets and
no files of its own, no keys on disk, and mutexes, since tasks are threads. `mbedtls.files` lists
what is there, and `TlsRuntimeTest` holds the list to the directory.

- **One file names the library**: `nv_tls.c`. A connection that is encrypted carries the functions
  that read and write through it (`NvTlsOps` in `nv_runtime.h`), so `nv_lib.c` names nothing of TLS.
- **Built on first use, linked on use.** `Toolchain.tlsLibrary` compiles the library and `nv_tls.c`
  into one archive in the per-user cache the first time a program that encrypts is linked (some
  seconds, once per compiler build), and `Toolchain.link` adds it only when the program's code names
  a function `nv_tls_…`. A program that does not encrypt is as it was; one that does grows by some
  600 KB.
- **The bytes go through the runtime's sockets**, so time limits, the collector's signal and
  closing from another task are as for a plain connection.
- **Whom a client trusts.** The program carries the certificate authorities of the JDK that
  compiled it (`Toolchain.tlsRoots`, from `cacerts`), and adds those in the system's file where it
  keeps one. A file named by `SSL_CERT_FILE` is used and no other. The system's file alone was not
  enough: macOS keeps an old one (it lacked the authority of example.com in December 2026) and
  Windows none; the JDK's list is the same on every machine the compiler runs on.
- **A certificate of one's own making** is accepted in two ways, and in no third: `trust:` adds
  authorities (a file of PEM, or the text), and the certificate must still be for the name and in
  date; `pin:` accepts the one certificate with that SHA-256, and asks nothing else of it. The error
  of a refused certificate says its SHA-256, so that it can be pinned. There is no switch that
  accepts whatever is shown.

## Declined

- **BearSSL**: smaller and easier to carry, but no TLS 1.3 and one release since 2018.
- **The system's TLS** (Secure Transport, OpenSSL, SChannel): three implementations to write and
  keep alike, one of them deprecated, one needing headers that are not installed.
- **The system's keychain for authorities** on macOS: right in principle (it is what the user
  manages), and it needs the Security framework in the platform layer. It can be added to
  `system_roots` later without changing anything else.
- **Building the library with every runtime**: it would add its compile time to the first build of
  every program, and most programs do not encrypt.

## Consequences

- The repository holds some 280 files (7 MB) that are not ours. They are not edited: a new release
  of the branch is copied over them (the commands are in `CLAUDE.md`), and the two configuration
  files are where anything of ours goes.
- A program that encrypts contains Mbed TLS, whose licence asks that its notice go with what is
  given out. `nv pkg licenses` does not say so yet (`docs/roadmap.md`).
- The authorities a program trusts are those of the day it was compiled. One that runs for years
  without being rebuilt names a current file in `SSL_CERT_FILE`.
- An encrypted connection is used by one task at a time: Mbed TLS does not let one task read while
  another writes.
- Windows (ADR-011): the library is written for it, and our configuration leaves its mutexes to be
  supplied there (`MBEDTLS_THREADING_ALT` over `nv_plat_mutex_…`), which is not written.
