"""Command line entry point: python -m kayzen_gen --help"""

from __future__ import annotations

import argparse
import csv
import json
import os
import re
import subprocess
import sys
import urllib.parse
from datetime import datetime
from pathlib import Path

from kayzen_gen import dataset
from kayzen_gen.keycloak import Keycloak, KeycloakError, expected_group_paths, expected_memberships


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
        extra_people=tuple(json.loads(Path(args.people).read_text())) if args.people else (),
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
        f"(total {c['objects']}, {c['curated']} curated, {c['deleted_in_source']} deleted at source)"
    )
    print(f"  workspace admin: {', '.join(dataset.admins(ds)) or 'none'}")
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


# a company's own administrators; TeamBrain only honours it for the tenant in the same token
WORKSPACE_ADMIN_ROLE = "teambrain-workspace-admin"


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
        # before the import, so the tenant attribute is kept
        kc.ensure_tenant_claim()
        # realms imported before the MCP server existed don't have its client yet
        kc.ensure_mcp_client()
        result = kc.partial_import(payload)
        env = read_env_file(Path(args.env_file))
        demo_password = setting("TEAMBRAIN_DEMO_PASSWORD", env)
        local = urllib.parse.urlparse(kc.base).hostname in ("localhost", "127.0.0.1")
        if demo_password and not local:
            print(
                f"error: TEAMBRAIN_DEMO_PASSWORD is for a local Keycloak only; not touching {kc.base}",
                file=sys.stderr,
            )
            return 1
        if demo_password:
            # local development only: lets you sign in to the web app as any Kayzen employee
            for user in payload["users"]:
                kc.set_password(user["id"], demo_password)
            kc.ensure_dev_password_client()
            print(f"Demo password set for {len(payload['users'])} users (TEAMBRAIN_DEMO_PASSWORD)")
        else:
            print("TEAMBRAIN_DEMO_PASSWORD not set: these users have no password (no web sign-in)")
        tenant = json.loads((Path(args.data) / "tenant.json").read_text())
        admin_role = kc.ensure_role(WORKSPACE_ADMIN_ROLE, "Administers their own TeamBrain workspace")
        ids = {u["email"]: u["id"] for u in payload["users"]}
        for email in tenant.get("admins", []):
            kc.grant_role(ids[email], admin_role)
            print(f"Workspace admin of '{tenant['slug']}': {email}")
        admin_secret = setting("TEAMBRAIN_ADMIN_CLIENT_SECRET", env)
        if admin_secret:
            kc.ensure_admin_client("teambrain-admin-cli", admin_secret)
            print("Keycloak client 'teambrain-admin-cli' has the teambrain-admin role (secret from .env)")
        else:
            print("TEAMBRAIN_ADMIN_CLIENT_SECRET not set: skipped the admin API client")
        worker_secret = setting("TEAMBRAIN_WORKER_CLIENT_SECRET", env)
        if worker_secret:
            kc.ensure_worker_client("teambrain-worker", worker_secret)
            print("Keycloak client 'teambrain-worker' has the teambrain-worker role (secret from .env)")
        else:
            print("TEAMBRAIN_WORKER_CLIENT_SECRET not set: skipped the workers' client")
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


def _slug(title: str) -> str:
    return re.sub(r"[^a-z0-9]+", "-", title.lower()).strip("-")[:80]


def cmd_export(args) -> int:
    """Writes the curated content as files a person can recreate in real Google Drive, Slack and
    Jira: one Markdown file per document, one posting script per Slack channel, one CSV of issues."""
    data, out = Path(args.data), Path(args.out)
    tenant = json.loads((data / "tenant.json").read_text())
    rows = []
    for collection in ("documents", "tickets", "chats"):
        lines = (data / "objects" / f"{collection}.jsonl").read_text().splitlines()
        rows += [json.loads(line) for line in lines]
    curated = [r for r in rows if r["metadata"].get("curated") and not r["deleted"]]
    if out.exists() and any(out.iterdir()):
        print(f"error: {out} is not empty", file=sys.stderr)
        return 1
    banner = f"DEMO DATA: generated for the fictional company {tenant['name']}. Not real people or events."

    docs = [r for r in curated if r["kind"] != "ticket" and r["kind"] != "chat_thread"]
    for r in docs:
        path = out / "drive" / f"{_slug(r['title'])}.md"
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text(f"# {r['title']}\n\n_{banner}_\n\n{r['body']}", encoding="utf-8")

    channels: dict[str, list[dict]] = {}
    for r in (r for r in curated if r["kind"] == "chat_thread"):
        channel = r["metadata"].get("channel") or r["title"].split(":")[0].lstrip("#")
        channels.setdefault(channel, []).append(r)
    for channel, threads in channels.items():
        path = out / "slack" / f"{channel}.md"
        path.parent.mkdir(parents=True, exist_ok=True)
        parts = [f"# #{channel}\n\n_{banner}_\n"]
        for r in threads:
            parts.append(f"\n## {r['title']}\n")
            for speaker, text in re.findall(r"^\*\*(.+?)\*\*: (.*)$", r["body"], re.M):
                parts.append(f"- **{speaker}**: {text}")
        path.write_text("\n".join(parts) + "\n", encoding="utf-8")

    tickets = [r for r in curated if r["kind"] == "ticket"]
    if tickets:
        path = out / "jira" / "issues.csv"
        path.parent.mkdir(parents=True, exist_ok=True)
        with path.open("w", newline="", encoding="utf-8") as f:
            w = csv.writer(f)
            w.writerow(
                [
                    "Issue key",
                    "Summary",
                    "Description",
                    "Assignee",
                    "Reporter",
                    "Status",
                    "Priority",
                    "Project",
                ]
            )
            for r in tickets:
                m = r["metadata"]
                summary = r["title"].split(": ", 1)[-1]
                w.writerow(
                    [
                        m.get("key", ""),
                        summary,
                        r["body"],
                        m.get("assignee", ""),
                        m.get("reporter", r["author"]),
                        m.get("status", ""),
                        m.get("priority", ""),
                        m.get("project", ""),
                    ]
                )
    print(f"Wrote {len(docs)} documents, {len(channels)} Slack channels and {len(tickets)} issues to {out}")
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        prog="python -m kayzen_gen",
        description="Synthetic Kayzen Technology data for TeamBrain. All data is fictional.",
    )
    sub = parser.add_subparsers(dest="command", required=True)

    g = sub.add_parser("generate", help="generate the dataset (deterministic for a given seed)")
    g.add_argument("--out", required=True, help="output directory, e.g. generated/kayzen-technology")
    g.add_argument("--seed", type=int, default=42, help="random seed (default 42)")
    g.add_argument("--users", type=int, default=200, help="number of employees (default 200)")
    g.add_argument(
        "--objects",
        type=int,
        default=2000,
        help="generated documents + tickets + chats, roughly 45/33/22%% (default 2000); "
        "a small set of curated company pages, tickets and threads comes on top",
    )
    g.add_argument("--tenant", default="kayzen", help="tenant slug (default kayzen)")
    g.add_argument("--company", default="Kayzen Technology", help="company name")
    g.add_argument("--domain", default="kayzen.tech", help="email domain (default kayzen.tech)")
    g.add_argument(
        "--people",
        help="JSON file of real people to add, e.g. to test with your own Slack account "
        '([{"name", "email", "team", "title", "admin"}]; see README)',
    )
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

    e = sub.add_parser(
        "export", help="write the curated content as files to recreate in Drive, Slack and Jira"
    )
    e.add_argument("--data", required=True, help="generated dataset directory")
    e.add_argument("--out", required=True, help="empty output directory")
    e.set_defaults(func=cmd_export)

    args = parser.parse_args(argv)
    return args.func(args)
