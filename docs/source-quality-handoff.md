# Five-source quality handoff

## Scope and implementation

This change covers the English Atsumaru, Chikari, FenrirRealm, We Tried TLS, and WTR-LAB extensions. Each now has a 96×96 PNG at `sources/en/<source>/main/assets/icon.png`; all five extension version codes are `2` so Kototoro can see the updated packages and icon URLs. The repository's `RepoTask` extracts these assets into the versioned `repov2/icon` files referenced by `icon = DEFAULT_ICON`.

The NSFW metadata remains `true` for all five, now with an explanation next to each flag. This is a **source-level potential-adult-content indicator**, not a claim that every title is explicit; Kototoro maps it to its adult-novel content type.

| Source | Evidence for keeping `nsfw = true` |
| --- | --- |
| Atsumaru | The upstream Typesense client supports an adult-only index filter; this catalog searches novels without excluding adult entries. The related Keiyoushi extension is also classified `MIXED`. |
| Chikari | Its catalog exposes Ecchi and Mature genres; the related Keiyoushi extension is classified `MIXED`. |
| FenrirRealm | Its upstream genre list includes Adult, Ecchi, and Smut. |
| We Tried TLS | Its catalog requests explicitly send `adult=true`. |
| WTR-LAB | Its upstream genre list includes Adult and Smut. |

These are documented catalog capabilities/classifications, rather than assumptions that every title is explicit. The related-source references are corroborating evidence; the current local APIs still need runtime verification.

Catalog changes:

- **Atsumaru:** adds title, combined author/artist creator search (Typesense `authors` field), and Typesense-supported sort options. Detail parsing now separates artists from authors and includes tags with genres. The site's genre/tag IDs are supplied dynamically by `/api/explore/availableFilters`; the source API's `getFilters()` is synchronous, so static genre IDs were intentionally not guessed.
- **Chikari:** adds the site's 30 genre choices, including include/exclude selections passed as repeated `genre` / `genre_exclude` parameters.
- **FenrirRealm:** adds the site's 35 genre IDs. Catalog parsing accepts common top-level and nested response envelopes and entry wrappers; when an unfiltered v2 catalog/search result is empty or unusable, it retries `/api/series/filter` (including the site's shorter-term search fallback) before returning an empty page. This is the targeted fix for the source appearing empty.
- **We Tried TLS:** retains title and status filtering. The current upstream client documents that the `/query` API ignores tag and sort parameters, so no nonfunctional tag/sort controls were added.
- **WTR-LAB:** adds all 40 site genres plus 40 commonly useful tags. Include/exclude selections map to `gi`/`ge` and `ti`/`te`; the `Genre Match` and `Tag Match` controls map to `gc`/`tc`. The site's tag taxonomy has 829 entries, so the checkbox group is intentionally curated rather than unwieldy.

## API and asset references

These upstream GitHub sources were used to validate field names, filter IDs, and existing API conventions (they are references, not runtime dependencies):

- [LNReader plugin sources at `a01cc129`](https://github.com/lnreader/lnreader-plugins/tree/a01cc1294cd51377d105aa1ec859a481ed392e2b/plugins/english) — Chikari, FenrirRealm, We Tried TLS, and WTR-LAB.
- [LNReader source icons at `a01cc129`](https://github.com/lnreader/lnreader-plugins/tree/a01cc1294cd51377d105aa1ec859a481ed392e2b/public/static/src/en) — the five `icon.png` assets copied into this repository.
- [Atsumaru filter/API implementation at `6352961`](https://github.com/keiyoushi/extensions-source/tree/63529618ed3ade0065a03adca950abb17e1c51f6/src/en/atsumaru) — Typesense fields, adult filter, sort values, and dynamic filter-data endpoint.
- [Keiyoushi Atsumaru metadata](https://github.com/keiyoushi/extensions-source/blob/63529618ed3ade0065a03adca950abb17e1c51f6/src/en/atsumaru/build.gradle.kts) and [Chikari metadata](https://github.com/keiyoushi/extensions-source/blob/63529618ed3ade0065a03adca950abb17e1c51f6/src/en/chikari/build.gradle.kts) — both declare `ContentWarning.MIXED`, corroborating that those catalogs may contain adult-oriented works.
- [Kototoro favicon fetcher at `7573a53`](https://github.com/Kototoro-app/Kototoro/blob/7573a53f4f025dd1f175c5aae89f7f4350b19d84/app/src/main/kotlin/org/skepsun/kototoro/core/parser/favicon/FaviconFetcher.kt) — verifies that IReader icons are loaded from the repository's icon URL before falling back to the APK launcher icon.

## Validation and follow-up

- `git diff --check` passes.
- WTR-LAB's 40 genre IDs and 40 curated tag IDs were checked against the referenced upstream filter lists; Chikari's genre slugs were also checked against its upstream plugin.
- This environment has no Java runtime, Gradle installation, or Android SDK, so no local APK build was possible. Run the branch's PR build and Code Quality workflows, then install the fresh artifacts in Kototoro and verify the five icons, filters, and FenrirRealm results against the live site.
- If FenrirRealm still shows no titles, capture the actual `/api/new/v2/series` response from the app/WebView and adjust the tolerant parser to its observed envelope rather than assuming another shape. Also verify the API's legacy filter endpoint remains available.
- If the site's dynamic filter data becomes available through a future asynchronous filter API, wire Atsumaru's genres/tags from `/api/explore/availableFilters` instead of hard-coding IDs.
