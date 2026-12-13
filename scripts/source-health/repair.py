#!/usr/bin/env python3
"""
AI-powered repair suggestions for broken IReader sources.

This script analyzes failed source health checks and uses an LLM
to suggest fixes for the source code.
"""

import argparse
import json
import os
import sys
from pathlib import Path
from typing import Any, Optional


def load_health_report(path: str) -> dict:
    """Load the health report JSON."""
    with open(path) as f:
        return json.load(f)


def find_source_file(source_name: str) -> Optional[Path]:
    """Find the Kotlin source file for a given source."""
    # Map display names to directory names
    name_map = {
        "Atsumaru": "atsumaru",
        "Chikari": "chikari",
        "FenrirRealm": "fenrirrealm",
        "We Tried TLS": "wetriedtls",
        "WTR-LAB": "wtrlab",
    }
    dir_name = name_map.get(source_name)
    if not dir_name:
        return None

    # Check both sources/ and sources-v5-batch/
    for base in ["sources/en", "sources-v5-batch/en"]:
        kt_file = Path(base) / dir_name / "main" / "src" / "ireader" / dir_name / f"{dir_name.capitalize()}.kt"
        if kt_file.exists():
            return kt_file

        # Try alternative capitalization
        kt_file = Path(base) / dir_name / "main" / "src" / "ireader" / dir_name / f"{dir_name}.kt"
        if kt_file.exists():
            return kt_file

    return None


def generate_repair_prompt(source_name: str, source_report: dict, source_code: str) -> str:
    """Generate a prompt for the LLM to suggest repairs."""
    failed_tests = [r for r in source_report["results"] if r["status"] == "fail"]

    prompt = f"""You are an expert Android/Kotlin developer working on the IReader novel reader app.
A source extension ({source_name}) is failing its health checks. Analyze the failures and suggest fixes.

## Source: {source_name}
## Base URL: {source_report['base_url']}

## Failed Tests:
"""
    for test in failed_tests:
        prompt += f"""
### {test['name']}
- Status: {test['status']}
- Message: {test['message']}
- Response Time: {test['response_time_ms']}ms
- Details: {json.dumps(test.get('details', {}), indent=2)}
"""

    prompt += f"""

## Current Source Code:
```kotlin
{source_code}
```

## Task:
1. Identify what changed in the source website's API that broke the extension
2. Suggest specific code changes to fix the parsing/URL building
3. Provide the exact Kotlin code modifications needed

Focus on:
- Changes to API endpoints, request/response formats
- Selector/CSS path changes if using HTML parsing
- Authentication/token handling changes
- Pagination or filter parameter changes

Return your response as a JSON object with:
- "analysis": string (what broke)
- "fixes": array of {{"file": string, "description": string, "code_change": string}}
- "testing_notes": string (how to verify the fix)
"""

    return prompt


async def get_ai_suggestions(prompt: str, api_key: str) -> str:
    """Get repair suggestions from Gemini API."""
    import aiohttp

    url = "https://generativelanguage.googleapis.com/v1beta/models/gemini-1.5-flash:generateContent"
    headers = {"Content-Type": "application/json"}
    params = {"key": api_key}

    payload = {
        "contents": [{"parts": [{"text": prompt}]}],
        "generationConfig": {
            "temperature": 0.2,
            "maxOutputTokens": 4096,
        },
    }

    async with aiohttp.ClientSession() as session:
        async with session.post(url, headers=headers, params=params, json=payload) as resp:
            if resp.status != 200:
                text = await resp.text()
                raise Exception(f"API error {resp.status}: {text}")

            data = await resp.json()
            return data["candidates"][0]["content"]["parts"][0]["text"]


def main():
    parser = argparse.ArgumentParser(description="Get AI repair suggestions for broken sources")
    parser.add_argument("--source", required=True, help="Source name (e.g., 'Atsumaru')")
    parser.add_argument("--report", default="health-report.json", help="Path to health report JSON")
    parser.add_argument("--verbose", "-v", action="store_true")
    args = parser.parse_args()

    api_key = os.environ.get("GEMINI_API_KEY")
    if not api_key:
        print("ERROR: GEMINI_API_KEY environment variable not set", file=sys.stderr)
        print("Get a free key at https://makersuite.google.com/app/apikey", file=sys.stderr)
        sys.exit(1)

    # Load health report
    report_data = load_health_report(args.report)
    source_report = None
    for s in report_data["sources"]:
        if s["source_name"] == args.source:
            source_report = s
            break

    if not source_report:
        print(f"ERROR: Source '{args.source}' not found in report", file=sys.stderr)
        sys.exit(1)

    if source_report["overall_status"] == "healthy":
        print(f"Source '{args.source}' is healthy - no repairs needed!", file=sys.stderr)
        sys.exit(0)

    # Find and read source code
    source_file = find_source_file(args.source)
    if not source_file:
        print(f"ERROR: Could not find source file for '{args.source}'", file=sys.stderr)
        sys.exit(1)

    source_code = source_file.read_text()
    if args.verbose:
        print(f"Found source: {source_file} ({len(source_code)} chars)", file=sys.stderr)

    # Generate prompt and get AI suggestions
    prompt = generate_repair_prompt(args.source, source_report, source_code)

    if args.verbose:
        print("Sending request to Gemini...", file=sys.stderr)

    import asyncio
    try:
        response = asyncio.run(get_ai_suggestions(prompt, api_key))
        print(response)
    except Exception as e:
        print(f"ERROR: {e}", file=sys.stderr)
        sys.exit(1)


if __name__ == "__main__":
    main()