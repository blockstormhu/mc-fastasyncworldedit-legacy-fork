<p align="center">
  <picture><img src="https://raw.githubusercontent.com/blockstormhu/.github/main/profile/assets/hero.svg" width="100%" alt="BlockStorm"></picture>
</p>

<h1 align="center">FastAsyncWorldEdit Legacy</h1>

<p align="center">
  Fast, asynchronous WorldEdit for Paper 1.8.8 servers.
</p>

<p align="center">
  <a href="https://openjdk.org/"><img src="https://raw.githubusercontent.com/blockstormhu/.github/main/profile/assets/badges/java.svg" height="24" alt="Java"></a>
  <a href="https://papermc.io/software/paper"><img src="https://raw.githubusercontent.com/blockstormhu/.github/main/profile/assets/badges/paper.svg" height="24" alt="Paper"></a>
  <a href="https://gradle.org/"><img src="https://raw.githubusercontent.com/blockstormhu/.github/main/profile/assets/badges/gradle.svg" height="24" alt="Gradle"></a>
</p>

FastAsyncWorldEdit (FAWE) sits on top of WorldEdit 6 and runs edits off the main thread, so large `//set`, `//paste` and
brush operations don't freeze the server. It is for server admins and builders. This is the legacy codebase, not the
modern FAWE, and it does not support newer Minecraft versions.

> BlockStorm's fork of [RefineDevelopment/FastAsyncWorldEdit-Legacy](https://github.com/RefineDevelopment/FastAsyncWorldEdit-Legacy).

## Features

| Feature | What it does |
| --- | --- |
| Asynchronous editing | Chunk-based block placement for WorldEdit commands |
| History and clipboard | Stored on disk, with `//frb` rollback and an inspect tool |
| Limits | Per-group limits (`fawe.limit.<group>`) and a memory guard that cancels oversized edits |
| Region restrictions | Optional, for WorldGuard, PlotSquared, PlotMe, Residence, GriefPrevention and ASkyBlock |
| Lighting | Lighting fixes, including a hook for the Carbon lighting engine |
| Tick limiter | For falling blocks, physics and item spawns |

## What this fork changes

This fork modifies the original project (first on 2026-11-15, last on 2026-12-28). The changes are on `master`:

- **Removed code:** the unused schematic sync and statistics network code (`SchemSync`, `Metrics`).
- **Bug fix:** `//fixlighting` relights every chunk on Carbon.
- **Two jars:** the normal one is 4 MB and downloads the compression library zstd-jni once; `-bundled` (11 MB) has it inside,
  as before.
- **Build:** releases are started by hand, pull requests are built, actions are pinned and updated by Dependabot.

[The full difference from upstream](https://github.com/RefineDevelopment/FastAsyncWorldEdit-Legacy/compare/master...blockstormhu:mc-fastasyncworldedit-legacy-fork:master).

## Requirements

| What | Notes |
| --- | --- |
| Server | Paper 1.8.8 |
| Java | 8 or newer |
| WorldEdit | 6.1.x |
| Internet | The normal jar downloads zstd-jni (7 MB) from Maven Central at its first start; the `-bundled` jar never does |

At its first start the normal jar downloads its library from Maven Central (`repo1.maven.org`) into
`plugins/FastAsyncWorldEdit/libraries` and checks it against a checksum in the jar, at every start. Maven Central sees the IP
address of your server, the time and which library it downloads. Nothing else is sent, and nothing at all once the file is
there. Servers may share the `libraries` folder, but only if they trust each other and run as the same system user: whoever
can write there can run code in all of them.

## Documentation

| Page | What is in it |
| --- | --- |
| [Wiki](https://github.com/blockstormhu/mc-fastasyncworldedit-legacy-fork/wiki) | Start page |
| [Installation](https://github.com/blockstormhu/mc-fastasyncworldedit-legacy-fork/wiki/Installation) | Requirements, download and building |
| [Commands and Permissions](https://github.com/blockstormhu/mc-fastasyncworldedit-legacy-fork/wiki/Commands-and-Permissions) | FAWE commands and permissions |
| [Configuration](https://github.com/blockstormhu/mc-fastasyncworldedit-legacy-fork/wiki/Configuration) | `config.yml`, limits and languages |
| [Region Restrictions](https://github.com/blockstormhu/mc-fastasyncworldedit-legacy-fork/wiki/Region-Restrictions) | Limiting edits to own regions |
| [Original README](https://github.com/blockstormhu/mc-fastasyncworldedit-legacy-fork/wiki/Original-README) | Upstream's README, unchanged |
| [Releases](https://github.com/blockstormhu/mc-fastasyncworldedit-legacy-fork/releases) | Built jars of this fork |
| [AGENTS.md](AGENTS.md) | Branch, build and rules for working on the fork |

## License

GNU GPL v3.0, see [LICENSE](LICENSE).

<sub>FastAsyncWorldEdit was created by Jesse Boyd (Empire92) and the FAWE contributors. Legacy 1.8 work by
[RefineDevelopment](https://github.com/RefineDevelopment) and earlier forks. Maintained in this fork by BlockStorm.</sub>
