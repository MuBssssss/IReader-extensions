# Five-source quality handoff

## Scope and runtime compatibility

This update covers the English Atsumaru, Chikari, FenrirRealm, We Tried TLS, and WTR-LAB extensions.

- **Kototoro runtime alignment:** `gradle/libs.versions.toml` pins `ireader = "1.5.1"` and `ktor = { strictly = "3.5.0" }` to match Kototoro 2.6.7/2.7.3 (`io.github.ireaderorg:source-api` 1.5.1, Ktor 3.5.0). `source-test-server/build.gradle.kts` is aligned to Ktor server `3.5.0`. `source-api` 1.5.2+ pulls Ktor 3.6.0, whose `TypeInfo` constructor changed and crashes inside Kototoro on POST/request-with-body calls.
- **Direct JSON request bodies:** WTR-LAB's reader POST and FenrirRealm's read-token POST assign `body = TextContent(payload, ContentType.Application.Json)` with `@OptIn(InternalAPI::class)` instead of inlined `setBody(...)`.
- **Android launcher icons:** Each extension now ships `main/res/mipmap-{mdpi,hdpi,xhdpi,xxhdpi,xxxhdpi}/ic_launcher.png` generated from its 96×96 `main/assets/icon.png` (kept intact for `RepoTask`). `buildSrc/src/main/kotlin/extension-setup.gradle.kts` omits the 67-byte placeholder resource dir when a source provides `mipmap-*/ic_launcher.*` and avoids re-adding `main/res` on the flavor source set.

## NSFW classification

Kototoro's IReader bridge maps source-level `nsfw` to `ContentType.HENTAI_NOVEL` for **every** novel from that source, with no per-novel adult classification support. All five extensions therefore set `nsfw = false` and surface explicit site-provided adult indicators as visible `"Adult"` detail tags (not Kototoro's native 18+ classification):

| Source | Per-novel `"Adult"` tag behavior |
| --- | --- |
| Atsumaru | Added from catalog `isAdult` and detail `isAdult` flags. |
| Chikari | Added from catalog `is_nsfw` and detail `is_nsfw` flags. |
| FenrirRealm | Added only when explicit `adult_content`, `is_adult`, `nsfw`, or adult `content_rating` metadata is present. |
| We Tried TLS | Removed the no-op `adult=true` query parameter. |
| WTR-LAB | Preserves the site's explicit `"Adult"` genre tag when present. |

## Source changes

- **Atsumaru:** `Popular` precedes `Latest`. Chapters sort numerically ascending and deduplicate within each translation group (`scanlationMangaId`) without dropping legitimate chapters from other groups.
- **Chikari:** `Popular` precedes `Latest`. Non-spoiler tags merge into detail genres (`is_spoiler` / `spoiler` excluded). Locked chapters are marked with `🔒 ` and throw a clear error before rendering content.
- **FenrirRealm:** Fixed base URL from `https://fenrirrealm.com` to `https://fenrirealm.com`. `Popular` precedes `Latest`. Explicit adult metadata adds `"Adult"`. Read-token POST uses direct `TextContent`. Reading requires browser CAPTCHA verification on the live site; no CAPTCHA bypass or automation is performed, and verification blocks raise a clear error directing the reader to `fenrirealm.com` in a normal browser.
- **We Tried TLS:** Removed no-op `adult=true`. Keeps a single `Catalog` listing because `/query` ignores sort parameters. Paid or login-walled chapter HTML lacking `<article data-reader-article` throws a clear login/unlock error referencing `wetriedtls.com`.
- **WTR-LAB:** `Popular` precedes `Latest`, and `Latest` routes through the novel finder sorted by `update` (removing `/api/home/recent`). Pagination parses string/numeric `count` at 10 rows per page. Stale Next.js `buildId` responses (HTTP 404) refresh once and retry. Chapter timestamps with space separator and short offsets (e.g. `2026-05-14 22:54:21.258+00`) parse properly. Detail genres resolve via the static genre ID table and tags are title-cased. Default translation mode is `Web` (`Web`, `Web+`, `AI`). Unsupported `Command.Auth.Token` / `Command.Auth.SessionCookie` login commands and manual `Cookie` header injection are removed so the host app's cookie jar handles browser sessions naturally.

## Tests, CI gates, and deferred items

- **Unit tests:** Real-class `MockEngine` unit tests live under `sources/en/<source>/src/test/kotlin/ireader/<source>/` and instantiate each actual source class via `Dependencies` backed by `HttpClient(MockEngine)`.
- **PR build workflow (`.github/workflows/build_pull_request.yml`):** Adds `workflow_dispatch`, `permissions: contents: read`, `set -euo pipefail`, transient-network-only retries (3 attempts, 30s/60s waits, no `--refresh-dependencies`), unique individual module counting, `actions/github-script@v7`, and temporary CI signing for manual runs. `buildSrc/buildSrc/settings.gradle.kts` routes `org.jetbrains:annotations`, `com.google.code.gson`, and `org.jetbrains.intellij.deps:trove4j` through the Google Maven Central mirror on CI to avoid HTTP 429 failures.
- **Code quality workflow (`.github/workflows/code_quality.yml`):** Fail-closed (no `continue-on-error`, `set -euo pipefail`) with three required jobs: pinned `detekt` 1.23.8 (SHA256-verified, against `detekt-baseline.xml`) over the five sources, pinned `ktlint` 1.5.0 (SHA256-verified, zero findings required, no baseline, `ktlint_code_style = intellij_idea` in `.editorconfig`) over the five sources and tests, and `novel-source-tests` running `testEnDebugUnitTest` for all five modules with `CI_MODULE_GEN=true` and JUnit XML verification.
- **`extension-setup.gradle.kts` test sourceSet fix:** Removed the duplicate `build/generated/ksp/${flavor}{Debug,Release}/kotlin` entries from `named("test")`, which previously caused `Redeclaration: class Extension` and implicit task dependencies between Debug tests and Release builds.
- **`detekt.yml`:** Fixed invalid rule names (`ComplexMethod` → `CyclomaticComplexMethod`, `ConstantNaming` → `TopLevelPropertyNaming`).
- **Deferred:** `.github/workflows/source-health.yml` is intentionally left untouched and deferred.
- **Device verification pending:** Live verification inside Kototoro 2.7.3 on the LG Q60 happens only after CI builds signed APKs and the user approves pushing/installing.
