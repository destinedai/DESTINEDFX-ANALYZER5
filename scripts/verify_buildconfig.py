#!/usr/bin/env python3
"""Verify generated BuildConfig.java for the two debug APK contracts.

Modes:
  bootstrap -- locked Codespaces bootstrap: endpoints locked, host discovery
               on, both origins are the __CONFIGURATION_REQUIRED__
               placeholder (no embedded real host), client-ID field present
               and equal to CODESPACES_GITHUB_CLIENT_ID when that is set.
  standard  -- standard debug: endpoints not locked, discovery off, both
               origins are the public Render fallback origin (the login
               contract; a placeholder here would ship a broken-login APK).

Every check runs and prints ``CHECK <name> PASS`` or ``CHECK <name> FAIL``
before the script exits non-zero if any check failed, so a CI failure
self-identifies without log hunting. Relevant BuildConfig lines are printed
with host/secret values redacted; no secret value is ever printed.
"""

import argparse
import os
import re
import sys

PLACEHOLDER = "__CONFIGURATION_REQUIRED__"
# Public fallback origin hardcoded in app/build.gradle.kts for every
# non-bootstrap build. Not a secret; still redacted in printed lines.
STANDARD_FALLBACK_ORIGIN = "https://destinedfx-managed-bridge.onrender.com"

FIELD_RE = re.compile(
    r"public\s+static\s+final\s+(boolean|String)\s+([A-Z0-9_]+)\s*=\s*(\"[^\"]*\"|true|false)\s*;"
)

RELEVANT_FIELDS = (
    "DESTINEDFX_ENDPOINTS_LOCKED",
    "DESTINEDFX_CODESPACES_HOST_DISCOVERY",
    "MT5_MANAGED_SERVICE_URL",
    "MANAGEMENT_API_ORIGIN",
    "CODESPACES_GITHUB_CLIENT_ID",
)


def parse_fields(text):
    fields = {}
    for _kind, name, raw in FIELD_RE.findall(text):
        fields[name] = raw[1:-1] if raw.startswith('"') else raw
    return fields


def redacted_line(name, value):
    if value is None:
        return f"  {name} = <missing>"
    if value in ("true", "false"):
        return f"  {name} = {value}"
    if value == PLACEHOLDER:
        return f'  {name} = "{PLACEHOLDER}"'
    if value == "":
        return f'  {name} = ""'
    # Any real host or client ID: never print the value.
    return f'  {name} = "<redacted>"'


def build_checks(mode, fields):
    if mode == "bootstrap":
        expected_client_id = os.environ.get("CODESPACES_GITHUB_CLIENT_ID", "")
        checks = [
            ("endpoints_locked_true",
             fields.get("DESTINEDFX_ENDPOINTS_LOCKED") == "true"),
            ("codespaces_host_discovery_true",
             fields.get("DESTINEDFX_CODESPACES_HOST_DISCOVERY") == "true"),
            ("mt5_managed_service_url_placeholder",
             fields.get("MT5_MANAGED_SERVICE_URL") == PLACEHOLDER),
            ("management_api_origin_placeholder",
             fields.get("MANAGEMENT_API_ORIGIN") == PLACEHOLDER),
            ("codespaces_github_client_id_field_present",
             "CODESPACES_GITHUB_CLIENT_ID" in fields),
        ]
        if expected_client_id:
            checks.append(
                ("codespaces_github_client_id_matches_env",
                 fields.get("CODESPACES_GITHUB_CLIENT_ID") == expected_client_id)
            )
        return checks
    return [
        ("endpoints_locked_false",
         fields.get("DESTINEDFX_ENDPOINTS_LOCKED") == "false"),
        ("codespaces_host_discovery_false",
         fields.get("DESTINEDFX_CODESPACES_HOST_DISCOVERY") == "false"),
        ("mt5_managed_service_url_standard_fallback",
         fields.get("MT5_MANAGED_SERVICE_URL") == STANDARD_FALLBACK_ORIGIN),
        ("management_api_origin_standard_fallback",
         fields.get("MANAGEMENT_API_ORIGIN") == STANDARD_FALLBACK_ORIGIN),
    ]


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mode", choices=("bootstrap", "standard"), required=True)
    parser.add_argument("--config", required=True, help="path to generated BuildConfig.java")
    args = parser.parse_args(argv)

    print(f"BUILDCONFIG_CHECKS mode={args.mode}")
    fields = {}
    config_present = bool(args.config) and os.path.isfile(args.config)
    print(f"CHECK config_present {'PASS' if config_present else 'FAIL'}")
    if config_present:
        with open(args.config, encoding="utf-8", errors="replace") as handle:
            fields = parse_fields(handle.read())

    checks = build_checks(args.mode, fields)
    failed = 0 if config_present else 1
    for name, ok in checks:
        print(f"CHECK {name} {'PASS' if ok else 'FAIL'}")
        if not ok:
            failed += 1

    print("BUILDCONFIG_RELEVANT_LINES_REDACTED")
    for name in RELEVANT_FIELDS:
        print(redacted_line(name, fields.get(name)))

    if failed:
        print(f"BUILDCONFIG_CHECKS_FAILED count={failed}")
        return 1
    print("BUILD_CONFIG_FLAGS_VERIFIED")
    return 0


if __name__ == "__main__":
    sys.exit(main())
