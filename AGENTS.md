# AGENTS.md

BlockStorm's public fork of FastAsyncWorldEdit Legacy, for Paper 1.8.8.

- **Upstream:** [RefineDevelopment/FastAsyncWorldEdit-Legacy](https://github.com/RefineDevelopment/FastAsyncWorldEdit-Legacy).
- **Default branch:** `master`.
- **Build:** `./gradlew build` (CI uses JDK 17, as in `.github/workflows/`).
- **Jars** (`jars/`): `smallJar` is the default and downloads the libraries in `bukkit/libraries.txt` at the first start,
  `shadowJar` makes the `-bundled` one. A new library stops the build until it is in that file; `verifySmallJar` compares
  both jars. `:bukkit:downloadLibraries` tries the real download and needs the internet.
- **`library-loader`** and `buildSrc/src/main/kotlin/LibraryListTasks.kt` are copies from BlockStorm's StormCore. Don't change
  them here only.
- **Syncing from upstream:** a sync must keep this fork's `README.md` and this file; upstream's `README.md` must not
  replace ours.
- **README:** `README.md` is always kept up to date: a change that affects what it says (features, platforms,
  requirements, status, links) updates it in the same commit. It stays short and in the shared BlockStorm design.
  Tutorials, setup guides and references go to the GitHub wiki, not into the README.
- **License:** GPL-3.0. Keep the change list and its dates in the README when the code changes.
