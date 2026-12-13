# Testing Guide

This document explains how to test IReader source extensions locally and in CI.

## Local Unit Tests

Run all unit tests (JVM tests in `src/test/`):

```bash
./gradlew test
```

Run tests for a specific source module:

```bash
./gradlew :extensions:individual:en:atsumaru:test
./gradlew :extensions:individual:en:chikari:test
./gradlew :extensions:individual:en:fenrirrealm:test
./gradlew :extensions:individual:en:wetriedtls:test
./gradlew :extensions:individual:en:wtrlab:test
```

Run tests with verbose output:

```bash
./gradlew test --info
```

## Source Health Validation (Live API Tests)

The `scripts/source-health/validate.py` script makes live HTTP requests to source APIs and validates responses.

### Prerequisites

```bash
pip install -r scripts/source-health/requirements.txt
```

### Run all sources

```bash
python scripts/source-health/validate.py --all --verbose
```

### Run a specific source

```bash
python scripts/source-health/validate.py --source atsumaru --verbose
```

### Output JSON report

```bash
python scripts/source-health/validate.py --all --output health-report.json
```

### Exit codes

- `0`: All sources healthy
- `1`: At least one source broken
- `2`: At least one source degraded (no broken)

## Code Quality Checks

### Detekt (static analysis)

```bash
./gradlew detekt
```

Reports at `build/reports/detekt/`

### Ktlint (formatting)

```bash
./gradlew ktlintCheck
```

Auto-fix formatting:

```bash
./gradlew ktlintFormat
```

Reports at `build/reports/ktlint/`

## CI Workflows

### PR Build Check (`.github/workflows/build_pull_request.yml`)

Runs on every PR:
1. Validates Gradle wrapper
2. Discovers modules
3. Builds extensions in chunks (30 modules per chunk)
4. Signs APKs (uses release key if secrets configured, otherwise generates CI key)
5. Verifies APK signatures with `apksigner`
6. **Runs unit tests**
7. Uploads APK artifacts and test reports

### Code Quality (`.github/workflows/code_quality.yml`)

Runs on PRs with Kotlin changes:
1. **Detekt** - strict mode (fails on issues)
2. **Ktlint** - strict mode (fails on formatting issues)

Both upload reports as artifacts and annotate failures in the PR.

### Source Health Check (`.github/workflows/source-health.yml`)

Runs weekly (Sunday 00:00 UTC) and on manual trigger:
1. Validates all source APIs live
2. Creates GitHub issue for broken sources
3. Optionally runs AI repair suggestions (requires `GEMINI_API_KEY` secret)

Manual trigger with specific source:
```bash
gh workflow run source-health.yml -f source=atsumaru
```

## Test Server

Start the local test server for manual testing:

```bash
./gradlew testServer
```

This starts a server at `http://localhost:8080` that serves the extension catalog.

Build all sources and start test server:

```bash
./gradlew fullTestServer
```

## Adding New Tests

### Unit Tests

Add test files in `sources/en/<source>/src/test/kotlin/ireader/<source>/<Source>Test.kt`

Tests should:
- Use `kotlin.test` (multiplatform test framework)
- Test pure Kotlin logic (parsing, URL building, data transformations)
- Not require Android framework (run on JVM)
- Mock external dependencies (HTTP responses, etc.)

### Source Health Tests

Add new test cases to `scripts/source-health/validate.py` in the `SOURCES` dictionary.

Each test needs:
- `name`: unique identifier
- `method`: HTTP method (GET/POST)
- `path`: API endpoint path
- `params`/`json`: request parameters/body
- `validate`: lambda function that returns `True` for valid responses

## Troubleshooting

### Tests not discovered

Ensure the module is included in the build. Run with `CI_MODULE_GEN=true`:

```bash
CI_MODULE_GEN=true ./gradlew test
```

### Detekt/Ktlint failures

Run auto-fix first:
```bash
./gradlew ktlintFormat
```

Then check detekt:
```bash
./gradlew detekt
```

### Source health validation fails

Check if the source website is accessible:
```bash
curl -v https://atsu.moe/collections/manga/documents/search?q=*
```

Some sources may block automated requests. The validation script uses a descriptive User-Agent.

## CI Secrets

For full functionality, configure these repository secrets:

- `SIGNING_KEY` - Base64 encoded JKS keystore for release signing
- `ALIAS` - Key alias in keystore
- `KEY_STORE_PASSWORD` - Keystore password
- `KEY_PASSWORD` - Key password
- `GEMINI_API_KEY` - Google Gemini API key for AI repair suggestions (free at https://makersuite.google.com/app/apikey)

Without signing secrets, CI generates a temporary key for test APKs.
