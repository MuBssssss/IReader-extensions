#!/usr/bin/env python3
"""
Source health validation script for IReader extensions.

This script makes live API calls to source websites and validates that
they return expected data structures. It's designed to catch regressions
when source sites change their APIs.
"""

import argparse
import asyncio
import json
import sys
import time
from dataclasses import dataclass, asdict, field
from datetime import datetime
from pathlib import Path
from typing import Any, Optional
from urllib.parse import urljoin


@dataclass
class ValidationResult:
    name: str
    status: str  # 'pass', 'warn', 'fail'
    message: str
    response_time_ms: int
    details: dict = field(default_factory=dict)

    def to_dict(self):
        d = asdict(self)
        if not d.get('details'):
            d.pop('details', None)
        return d


@dataclass
class SourceReport:
    source_name: str
    base_url: str
    overall_status: str  # 'healthy', 'degraded', 'broken'
    results: list[ValidationResult]


# Source configurations
SOURCES: dict[str, dict[str, Any]] = {
    "atsumaru": {
        "base_url": "https://atsu.moe",
        "display_name": "Atsumaru",
        "tests": [
            {
                "name": "catalog_search",
                "method": "GET",
                "path": "/collections/manga/documents/search",
                "params": {
                    "q": "*",
                    "query_by": "title,englishTitle,otherNames,authors,acronyms",
                    "filter_by": "medium:=Novel && hidden:!=true",
                    "sort_by": "views:desc",
                    "page": 1,
                    "per_page": 5,
                },
                "validate": lambda r: (
                    r.get("hits") is not None
                    and isinstance(r["hits"], list)
                    and len(r["hits"]) > 0
                    and "document" in r["hits"][0]
                ),
            },
            {
                "name": "catalog_filters",
                "method": "GET",
                "path": "/api/explore/availableFilters",
                "validate": lambda r: (
                    isinstance(r, dict)
                    and "genres" in r
                    and isinstance(r["genres"], list)
                    and len(r["genres"]) > 0
                ),
            },
            {
                "name": "novel_detail",
                "method": "GET",
                "path": "/collections/manga/documents",
                "params": {"q": "id:novel-123", "query_by": "id", "per_page": 1},
                "validate": lambda r: r.get("hits") is not None,
            },
        ],
    },
    "chikari": {
        "base_url": "https://chikari.moe",
        "display_name": "Chikari",
        "tests": [
            {
                "name": "catalog_list",
                "method": "GET",
                "path": "/api/series",
                "params": {"page": 1, "limit": 10},
                "validate": lambda r: (
                    r.get("data") is not None
                    and isinstance(r["data"], list)
                    and len(r["data"]) > 0
                    and "slug" in r["data"][0]
                ),
            },
            {
                "name": "genre_filters",
                "method": "GET",
                "path": "/api/genres",
                "validate": lambda r: (
                    isinstance(r, list) and len(r) > 0 and "id" in r[0]
                ),
            },
        ],
    },
    "fenrirrealm": {
        "base_url": "https://fenrirrealm.com",
        "display_name": "FenrirRealm",
        "tests": [
            {
                "name": "catalog_list",
                "method": "GET",
                "path": "/api/new/v2/series",
                "params": {"page": 1, "limit": 10},
                "validate": lambda r: (
                    (isinstance(r, dict) and r.get("data") is not None and isinstance(r["data"], list) and len(r["data"]) > 0)
                    or (isinstance(r, list) and len(r) > 0)
                ),
            },
            {
                "name": "filter_endpoint",
                "method": "POST",
                "path": "/api/series/filter",
                "json": {"page": 1, "limit": 10, "filters": {}},
                "validate": lambda r: (
                    (isinstance(r, dict) and r.get("data") is not None)
                    or isinstance(r, list)
                ),
            },
        ],
    },
    "wetriedtls": {
        "base_url": "https://wetriedtls.com",
        "display_name": "We Tried TLS",
        "tests": [
            {
                "name": "catalog_query",
                "method": "POST",
                "path": "/api/query",
                "json": {"query": "", "page": 1, "limit": 10, "adult": True},
                "validate": lambda r: (
                    r.get("data") is not None
                    and isinstance(r["data"], list)
                    and len(r["data"]) > 0
                ),
            },
        ],
    },
    "wtrlab": {
        "base_url": "https://wtr-lab.com",
        "display_name": "WTR-LAB",
        "tests": [
            {
                "name": "novel_finder",
                "method": "GET",
                "path": "/api/novel-finder",
                "params": {"page": 1, "limit": 10, "order_by": "view", "status": "all"},
                "validate": lambda r: (
                    r.get("data") is not None
                    and isinstance(r["data"], list)
                    and len(r["data"]) > 0
                    and "raw_id" in r["data"][0]
                ),
            },
            {
                "name": "genres_list",
                "method": "GET",
                "path": "/api/genres",
                "validate": lambda r: isinstance(r, list) and len(r) > 0,
            },
            {
                "name": "tags_list",
                "method": "GET",
                "path": "/api/tags",
                "validate": lambda r: isinstance(r, list) and len(r) > 0,
            },
        ],
    },
}


async def run_test(
    session: aiohttp.ClientSession, source_key: str, test: dict, timeout: aiohttp.ClientTimeout
) -> ValidationResult:
    """Run a single validation test."""
    source = SOURCES[source_key]
    base_url = source["base_url"]
    url = urljoin(base_url, test["path"])

    method = test["method"].upper()
    params = test.get("params")
    json_data = test.get("json")
    validate = test["validate"]

    start = time.perf_counter()
    try:
        async with session.request(
            method, url, params=params, json=json_data, timeout=timeout
        ) as resp:
            response_time = int((time.perf_counter() - start) * 1000)

            if resp.status >= 400:
                return ValidationResult(
                    name=test["name"],
                    status="fail",
                    message=f"HTTP {resp.status}: {resp.reason}",
                    response_time_ms=response_time,
                    details={"url": url, "status": resp.status},
                )

            try:
                data = await resp.json()
            except Exception as e:
                return ValidationResult(
                    name=test["name"],
                    status="fail",
                    message=f"Invalid JSON response: {e}",
                    response_time_ms=response_time,
                    details={"url": url, "content_type": resp.content_type},
                )

            try:
                if validate(data):
                    return ValidationResult(
                        name=test["name"],
                        status="pass",
                        message="OK",
                        response_time_ms=response_time,
                        details={"url": url, "item_count": len(data.get("data", data.get("hits", [])))},
                    )
                else:
                    return ValidationResult(
                        name=test["name"],
                        status="fail",
                        message="Response validation failed - unexpected structure",
                        response_time_ms=response_time,
                        details={"url": url, "response_keys": list(data.keys()) if isinstance(data, dict) else "not_dict"},
                    )
            except Exception as e:
                return ValidationResult(
                    name=test["name"],
                    status="fail",
                    message=f"Validation error: {e}",
                    response_time_ms=response_time,
                    details={"url": url, "error": str(e)},
                )

    except asyncio.TimeoutError:
        return ValidationResult(
            name=test["name"],
            status="fail",
            message=f"Request timeout after {timeout.total}s",
            response_time_ms=int(timeout.total * 1000),
            details={"url": url},
        )
    except aiohttp.ClientError as e:
        return ValidationResult(
            name=test["name"],
            status="fail",
            message=f"Connection error: {e}",
            response_time_ms=0,
            details={"url": url, "error": str(e)},
        )
    except Exception as e:
        return ValidationResult(
            name=test["name"],
            status="fail",
            message=f"Unexpected error: {e}",
            response_time_ms=0,
            details={"url": url, "error": str(e)},
        )


async def validate_source(source_key: str, timeout_seconds: int = 30) -> SourceReport:
    """Validate all tests for a single source."""
    source = SOURCES[source_key]
    timeout = aiohttp.ClientTimeout(total=timeout_seconds)

    ssl_context = ssl.create_default_context(cafile=certifi.where())
    connector = aiohttp.TCPConnector(ssl=ssl_context, limit=10)

    async with aiohttp.ClientSession(
        connector=connector,
        headers={"User-Agent": "IReader-Source-Health-Check/1.0"},
    ) as session:
        tasks = [
            run_test(session, source_key, test, timeout)
            for test in source["tests"]
        ]
        results = await asyncio.gather(*tasks, return_exceptions=True)

        # Handle any exceptions from gather
        validated_results = []
        for i, result in enumerate(results):
            if isinstance(result, Exception):
                validated_results.append(
                    ValidationResult(
                        name=source["tests"][i]["name"],
                        status="fail",
                        message=f"Task exception: {result}",
                        response_time_ms=0,
                    )
                )
            else:
                validated_results.append(result)

        # Determine overall status
        fail_count = sum(1 for r in validated_results if r.status == "fail")
        warn_count = sum(1 for r in validated_results if r.status == "warn")
        total = len(validated_results)

        if fail_count > 0:
            overall = "broken"
        elif warn_count > 0:
            overall = "degraded"
        else:
            overall = "healthy"

        return SourceReport(
            source_name=source["display_name"],
            base_url=source["base_url"],
            overall_status=overall,
            results=validated_results,
        )


async def main():
    parser = argparse.ArgumentParser(description="Validate IReader source APIs")
    parser.add_argument("--source", help="Specific source to validate")
    parser.add_argument("--all", action="store_true", help="Validate all sources")
    parser.add_argument("--output", help="Output JSON report path")
    parser.add_argument("--timeout", type=int, default=30, help="Request timeout in seconds")
    parser.add_argument("--verbose", "-v", action="store_true", help="Verbose output")
    args = parser.parse_args()

    if not args.all and not args.source:
        parser.error("Either --all or --source is required")

    sources_to_check = [args.source] if args.source else list(SOURCES.keys())
    invalid = [s for s in sources_to_check if s not in SOURCES]
    if invalid:
        parser.error(f"Unknown source(s): {invalid}. Available: {list(SOURCES.keys())}")

    print(f"Validating {len(sources_to_check)} source(s)...", file=sys.stderr)
    start_time = time.perf_counter()

    reports = []
    for source_key in sources_to_check:
        if args.verbose:
            print(f"  Checking {SOURCES[source_key]['display_name']}...", file=sys.stderr)
        report = await validate_source(source_key, args.timeout)
        reports.append(report)
        if args.verbose:
            status_icon = {"healthy": "✅", "degraded": "⚠️", "broken": "❌"}[report.overall_status]
            print(f"    {status_icon} {report.overall_status.upper()} ({len(report.results)} tests)", file=sys.stderr)
            for r in report.results:
                icon = {"pass": "  ✓", "warn": "  ⚠", "fail": "  ✗"}[r.status]
                print(f"    {icon} {r.name}: {r.message} ({r.response_time_ms}ms)", file=sys.stderr)

    elapsed = time.perf_counter() - start_time

    # Build final report
    healthy = sum(1 for r in reports if r.overall_status == "healthy")
    degraded = sum(1 for r in reports if r.overall_status == "degraded")
    broken = sum(1 for r in reports if r.overall_status == "broken")

    final_report = {
        "generated_at": datetime.utcnow().isoformat() + "Z",
        "elapsed_seconds": round(elapsed, 2),
        "healthy": healthy,
        "degraded": degraded,
        "broken": broken,
        "sources": [asdict(r) for r in reports],
    }

    if args.output:
        Path(args.output).write_text(json.dumps(final_report, indent=2))
        print(f"\nReport written to {args.output}", file=sys.stderr)

    # Print summary
    print(f"\n## Summary")
    print(f"- ✅ Healthy: {healthy}")
    print(f"- ⚠️ Degraded: {degraded}")
    print(f"- ❌ Broken: {broken}")
    print(f"- ⏱️ Elapsed: {elapsed:.2f}s")

    # Exit with error if any broken
    if broken > 0:
        sys.exit(1)
    elif degraded > 0:
        sys.exit(2)  # Different code for degraded
    else:
        sys.exit(0)


if __name__ == "__main__":
    asyncio.run(main())