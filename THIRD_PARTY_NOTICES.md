# Third-Party Notices & Licenses

`aiotvlauncher` is distributed under the **GNU General Public License v3.0 (GPL-3.0)** (see [LICENSE](./LICENSE)).

This repository includes or adapts code/data from the following third-party open-source projects, whose original licenses and copyright notices are preserved below:

## Embedded / Included Upstream Components

1. **pengchujin/aerial-tv** (`aerial-upstream/`)
   - License: **MIT License**
   - Copyright (c) 2026 pengchujin
   - Original license text: `aerial-upstream/LICENSE`
   - Bundled font: **Inter** — Copyright 2020 The Inter Project Authors, licensed under **SIL Open Font License 1.1** (`aerial-upstream/FONT-LICENSE-OFL.txt`).

2. **jycao2/hongguoTV** (`hongguo-upstream/`)
   - License: **GNU General Public License v3.0 (GPL-3.0)**
   - Original license text: `hongguo-upstream/LICENSE` and `hongguo-upstream/kotlin-tv/LICENSE`.

3. **wingedpanther/openshelf** (`app/src/main/assets/openshelf_catalog.json`)
   - License: **GNU General Public License v3.0 (GPL-3.0)**
   - Open-source TV app catalog metadata.

## Major Open-Source Libraries (Gradle Dependencies)

- **AndroidX / Jetpack Compose / Media3 (ExoPlayer) / Room** — Apache License 2.0
- **OkHttp / Okio** (Square) — Apache License 2.0
- **Coil** — Apache License 2.0
- **Kotlin Standard Library & Coroutines** (JetBrains) — Apache License 2.0
- **ZXing** — Apache License 2.0
- **Jsoup** — MIT License
- **Gson / Jackson** — Apache License 2.0
- **sherpa-onnx** (`k2-fsa/sherpa-onnx`) — Apache License 2.0

## Protocol & Ecosystem Compatibility

The application implements clean-room compatibility loaders and adapters for public community formats/ecosystems (TVBox/FongMi multi-repo JSON, M3U/TXT playlists, Legado book-source JSON, LNReader JS plugins, LX-Music v2 JS scripts, CloudStream/Aniyomi/Mihon extension interfaces, Stremio addons, and MTranServer HTTP translation). No third-party media sources, proprietary scripts, or closed-source binaries are bundled in this open-source distribution.
