"""Command line entry point: python -m acme_gen --help"""

from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
from datetime import datetime
from pathlib import Path

from acme_gen import dataset
from acme_gen.keycloak import Keycloak, KeycloakError, expected_group_paths, expected_memberships


def read_env_file(path: Path) -> dict[str, str]:
    env = {}
    if path.exists():
        for line in path.read_text().splitlines():
            line = line.strip()
            if line and not line.startswith("#") and "=" in line:
                k, v = line.split("=", 1)
                env[k.strip()] = v.strip().strip('"').strip("'")
    return env


def setting(name: str, env_file: dict[str, str], default: str | None = None) -> str | None:
    return os.environ.get(name) or env_file.get(name) or default


def cmd_generate(args) -> int:
    config = dataset.Config(
        seed=args.seed,
        tenant=args.tenant,
        company=args.company,
        domain=args.domain,
        users=args.users,
        objects=args.objects,
        reference_time=datetime.strptime(args.reference_time, "%Y-%m-%d"),
    )
    ds = dataset.build(config)
    try:
        manifest = dataset.write(ds, Path(args.out), overwrite=args.overwrite)
    except FileExistsError as e:
        print(f"error: {e}", file=sys.stderr)
        return 2
    c = manifest["counts"]
    print(f"Wrote {args.out} (seed {config.seed})")
    print(f"  users {c['users']}, teams {c['teams']}, groups {c['groups']}, memberships {c['memberships']}")
    print(
        f"  documents {c['documents']}, tickets {c['tickets']}, chats {c['chats']} "
        f"(total {c['objects']}, {c['deleted_in_source']} deleted at source)"
    )
    return 0


def _keycloak(args) -> Keycloak:
    env = read_env_file(Path(args.env_file))
    port = setting("KEYCLOAK_HOST_PORT", env, "18080")
    url = args.url or f"http://localhost:{port}"
    user = setting("KC_BOOTSTRAP_ADMIN_USERNAME", env)
    password = setting("KC_BOOTSTRAP_ADMIN_PASSWORD", env)
    if not user or not password:
        raise KeycloakError(
            "KC_BOOTSTRAP_ADMIN_USERNAME / KC_BOOTSTRAP_ADMIN_PASSWORD not set (see .env.example)"
        )
    return Keycloak(url, args.realm, user, password)


def cmd_keycloak_sync(args) -> int:
    payload = json.loads((Path(args.data) / "keycloak" / "partial-import.json").read_text())
    try:
        kc = _keycloak(args)
        if not kc.realm_exists():
            print(
                f"error: realm '{args.realm}' doesn't exist; it is imported when the keycloak container "
                "starts (make infra-up)",
                file=sys.stderr,
            )
            return 1
        result = kc.partial_import(payload)
        env = read_env_file(Path(args.env_file))
        admin_secret = setting("TEAMBRAIN_ADMIN_CLIENT_SECRET", env)
        if admin_secret:
            kc.ensure_admin_client("teambrain-admin-cli", admin_secret)
            print("Keycloak client 'teambrain-admin-cli' has the teambrain-admin role (secret from .env)")
        else:
            print("TEAMBRAIN_ADMIN_CLIENT_SECRET not set: skipped the admin API client")
    except KeycloakError as e:
        print(f"error: {e}", file=sys.stderr)
        return 1
    print(
        f"Keycloak realm '{args.realm}': {result.get('added', 0)} added, {result.get('overwritten', 0)} "
        f"overwritten, {result.get('skipped', 0)} skipped"
    )
    return 0


def _postgres_identities(tenant: str, compose: list[str]) -> tuple[dict[str, list[str]], list[str]]:
    """Users' direct group paths and all group paths, straight from the database."""
    query = f"""
        WITH RECURSIVE g AS (
            SELECT id, group_key, parent_group_id, '/' || group_key AS path FROM user_group
            WHERE parent_group_id IS NULL AND tenant_id = (SELECT id FROM tenant WHERE slug = '{tenant}')
            UNION ALL
            SELECT c.id, c.group_key, c.parent_group_id, g.path || '/' || c.group_key
            FROM user_group c JOIN g ON c.parent_group_id = g.id)
        SELECT 'U', u.id::text, coalesce(string_agg(g.path, ',' ORDER BY g.path), '') FROM app_user u
          LEFT JOIN group_member m ON m.member_user_id = u.id LEFT JOIN g ON g.id = m.group_id
          WHERE u.tenant_id = (SELECT id FROM tenant WHERE slug = '{tenant}') GROUP BY u.id
        UNION ALL SELECT 'G', path, '' FROM g"""
    out = subprocess.run(
        [
            *compose,
            "exec",
            "-T",
            "postgres",
            "sh",
            "-c",
            'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -At -F "|" -v ON_ERROR_STOP=1',
        ],
        input=query,
        capture_output=True,
        text=True,
        check=True,
    ).stdout
    users, groups = {}, []
    for line in out.splitlines():
        kind, a, b = line.split("|")
        if kind == "U":
            users[a] = sorted(filter(None, b.split(",")))
        else:
            groups.append(a)
    return users, sorted(groups)


def cmd_verify(args) -> int:
    data = Path(args.data)
    payload = json.loads((data / "keycloak" / "partial-import.json").read_text())
    tenant = json.loads((data / "tenant.json").read_text())["slug"]
    want_members, want_groups = expected_memberships(payload), expected_group_paths(payload)
    problems = []

    compose = ["docker", "compose", "--env-file", args.env_file, "-f", args.compose_file]
    try:
        pg_members, pg_groups = _postgres_identities(tenant, compose)
    except (subprocess.CalledProcessError, FileNotFoundError) as e:
        print(f"error: couldn't query Postgres: {e}", file=sys.stderr)
        return 1
    if pg_groups != want_groups:
        problems.append(f"postgres groups differ: {sorted(set(pg_groups) ^ set(want_groups))}")
    if pg_members != want_members:
        diff = [u for u in set(pg_members) | set(want_members) if pg_members.get(u) != want_members.get(u)]
        problems.append(f"postgres memberships differ for {len(diff)} users")

    try:
        kc = _keycloak(args)
        kc_users = {u["id"]: u for u in kc.users()}
        kc_groups = kc.group_paths()
        missing = [u for u in want_members if u not in kc_users]
        if missing:
            problems.append(f"{len(missing)} users missing from Keycloak")
        if kc_groups != want_groups:
            problems.append(f"keycloak groups differ: {sorted(set(kc_groups) ^ set(want_groups))}")
        wrong = [u for u in want_members if u in kc_users and kc.user_groups(u) != want_members[u]]
        if wrong:
            problems.append(f"keycloak memberships differ for {len(wrong)} users")
    except KeycloakError as e:
        print(f"error: {e}", file=sys.stderr)
        return 1

    print(f"Expected: {len(want_members)} users, {len(want_groups)} groups")
    print(f"Postgres: {len(pg_members)} users, {len(pg_groups)} groups")
    print(f"Keycloak: {len(kc_users)} users, {len(kc_groups)} groups")
    if problems:
        for p in problems:
            print(f"  MISMATCH: {p}")
        return 1
    print("Postgres, Keycloak and the generated data agree (users, groups, nested groups, memberships).")
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        prog="python -m acme_gen",
        description="Synthetic Acme Retail data for TeamBrain. All data is fictional.",
    )
    sub = parser.add_subparsers(dest="command", required=True)

    g = sub.add_parser("generate", help="generate the dataset (deterministic for a given seed)")
    g.add_argument("--out", required=True, help="output directory, e.g. generated/acme-retail")
    g.add_argument("--seed", type=int, default=42, help="random seed (default 42)")
    g.add_argument("--users", type=int, default=200, help="number of employees (default 200)")
    g.add_argument(
        "--objects",
        type=int,
        default=2000,
        help="documents + tickets + chats, roughly 45/33/22%% (default 2000)",
    )
    g.add_argument("--tenant", default="acme", help="tenant slug (default acme)")
    g.add_argument("--company", default="Acme Retail", help="company name")
    g.add_argument("--domain", default="acme.in", help="email domain (default acme.in)")
    g.add_argument(
        "--reference-time",
        default="2026-01-01",
        help="the 'today' all dates are relative to, YYYY-MM-DD (default 2026-01-01)",
    )
    g.add_argument(
        "--overwrite",
        action="store_true",
        help="replace an existing output directory (only if it holds generator output)",
    )
    g.set_defaults(func=cmd_generate)

    for name, func, text in (
        ("keycloak-sync", cmd_keycloak_sync, "create/update users and groups in Keycloak"),
        ("verify", cmd_verify, "check Postgres and Keycloak match the generated data"),
    ):
        p = sub.add_parser(name, help=text)
        p.add_argument("--data", required=True, help="generated dataset directory")
        p.add_argument("--realm", default="teambrain")
        p.add_argument("--url", help="Keycloak base URL (default http://localhost:$KEYCLOAK_HOST_PORT)")
        p.add_argument("--env-file", default="../.env", help="where to read admin credentials/ports from")
        p.add_argument("--compose-file", default="../infra/docker-compose.yml")
        p.set_defaults(func=func)

    args = parser.parse_args(argv)
    return args.func(args)
