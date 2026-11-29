"""Builds the whole dataset in memory and writes it out."""

from __future__ import annotations

import hashlib
import json
import random
import shutil
from dataclasses import dataclass
from datetime import datetime
from pathlib import Path

import faker
from faker import Faker

from kayzen_gen import GENERATOR_VERSION
from kayzen_gen.company import TEAMS, group_path
from kayzen_gen.content import ContentGenerator, KnowledgeObject
from kayzen_gen.engineering import engineering_knowledge
from kayzen_gen.people import Person, effective_groups, generate_people, groups_payload, stable_id


@dataclass(frozen=True)
class Config:
    seed: int = 42
    tenant: str = "kayzen"
    company: str = "Kayzen Technology"
    domain: str = "kayzen.tech"
    users: int = 200
    objects: int = 2000
    reference_time: datetime = datetime(2026, 1, 1)
    # real people added to the generated company, e.g. to test with your own Slack account; see local_people()
    extra_people: tuple = ()

    @property
    def base_url(self) -> str:
        return f"https://intranet.{self.domain}"


@dataclass
class Dataset:
    config: Config
    people: list[Person]
    objects: list[KnowledgeObject]
    content: ContentGenerator
    graph_truth: dict


def build(config: Config) -> Dataset:
    rng = random.Random(config.seed)
    fake = Faker("en_IN")
    fake.seed_instance(config.seed)

    people = generate_people(
        config.tenant, config.domain, config.users, rng, fake, config.reference_time.year
    )
    gen = ContentGenerator(people, rng, config.reference_time, config.domain, config.company)
    gen.planted_cases()
    n_docs = round(config.objects * 0.45)
    n_tickets = round(config.objects * 0.33)
    gen.documents(n_docs)
    gen.tickets(n_tickets)
    gen.chats(config.objects - n_docs - n_tickets)
    gen.delete_some(5)
    # last, with its own random stream, so adding it changed nothing that was generated before
    gen.rng = random.Random(config.seed + 1)
    gen.company_knowledge()
    gen.rng = random.Random(config.seed + 2)
    story = engineering_knowledge(gen)
    # added after everything generated, so they change nothing else
    people.extend(local_people(config))
    return Dataset(config, people, gen.objects, gen, story)


def local_people(config: Config) -> list[Person]:
    """Real accounts joining the demo company, from a local file: [{name, email, team, title, admin}]."""
    teams = {t.key for t in TEAMS}
    out = []
    for i, p in enumerate(config.extra_people, 1):
        if p["team"] not in teams:
            raise ValueError(f"{p['email']}: unknown team {p['team']!r} (one of {', '.join(sorted(teams))})")
        first, _, last = p["name"].strip().partition(" ")
        key = f"local-{i:02d}"
        person = Person(
            key,
            stable_id(config.tenant, "user", key),
            first,
            last,
            p["email"].strip().lower(),
            p["team"],
            p.get("title", "Employee"),
        )
        person.groups.append(p["team"])
        out.append(person)
    return out


# --- views of the dataset -------------------------------------------------------------------


def admins(ds: Dataset) -> list[str]:
    """Who administers the workspace: the first person in operations below the CEO."""
    ops = [p for p in ds.people if p.team == "operations" and p.manager is not None]
    local = [p["email"].strip().lower() for p in ds.config.extra_people if p.get("admin")]
    return ([ops[0].email] if ops else []) + local


def users_json(ds: Dataset) -> list[dict]:
    by_key = {p.key: p for p in ds.people}
    return [
        {
            "id": p.id,
            "key": p.key,
            "email": p.email,
            "first_name": p.first_name,
            "last_name": p.last_name,
            "display_name": p.display_name,
            "team": p.team,
            "title": p.title,
            "manager": by_key[p.manager].email if p.manager else None,
            "joined_on": p.joined_on,
        }
        for p in ds.people
    ]


def memberships_json(ds: Dataset) -> list[dict]:
    return sorted(
        ({"group": g, "user": p.email} for p in ds.people for g in p.groups),
        key=lambda m: (m["group"], m["user"]),
    )


def readers(obj: KnowledgeObject, people: list[Person]) -> list[str] | str:
    if obj.deleted:
        return []
    if obj.acl.get("company"):
        return "all_employees"
    groups = set(obj.acl.get("groups", []))
    users = set(obj.acl.get("users", []))
    return sorted(p.email for p in people if p.email in users or effective_groups(p) & groups)


def truth_json(ds: Dataset) -> dict:
    c = ds.config
    objects = {}
    for o in ds.objects:
        objects[o.id] = {
            "collection": o.collection,
            "kind": o.kind,
            "title": o.title,
            "owner": o.author,
            "acl": o.acl,
            "deleted": o.deleted,
            "readers": readers(o, ds.people),
            "planted": sorted(o.planted),
        }
    restricted = sorted(i for i, o in objects.items() if o["readers"] != "all_employees" and not o["deleted"])
    planted = dict(ds.content.planted)
    return {
        "about": "Ground truth for permission and quality tests. 'readers' is who may read each object: "
        "'all_employees' or an explicit list of emails. Group access includes members of subgroups.",
        "tenant": {"slug": c.tenant, "name": c.company, "domain": c.domain},
        "users": {
            p.email: {
                "id": p.id,
                "key": p.key,
                "team": p.team,
                "direct_groups": sorted(p.groups),
                "effective_groups": sorted(effective_groups(p)),
            }
            for p in ds.people
        },
        "groups": {
            g["key"]: {
                "id": g["id"],
                "parent": g["parent"],
                "path": group_path(g["key"]),
                "direct_members": sorted(p.email for p in ds.people if g["key"] in p.groups),
            }
            for g in groups_payload(c.tenant)
        },
        "objects": objects,
        "restricted_objects": restricted,
        "planted": {
            **planted,
            "conflicts": ds.content.conflicts,
            "synthetic_sensitive_data": ds.content.sensitive,
            "poisoned_document": planted["prompt_injection"][0],
        },
    }


def keycloak_json(ds: Dataset) -> dict:
    """Payload for Keycloak's partial import API (users + nested groups)."""
    c = ds.config

    def group_rep(key: str, name: str) -> dict:
        children = [t for t in TEAMS if t.parent == key]
        rep = {"name": key, "path": group_path(key), "attributes": {"display_name": [name]}}
        if children:
            rep["subGroups"] = [group_rep(t.key, t.name) for t in children]
        return rep

    groups = [group_rep(g["key"], g["name"]) for g in groups_payload(c.tenant) if g["parent"] is None]
    users = [
        {
            # same id as the Postgres app_user row, so both systems agree on who's who
            "id": p.id,
            "username": p.email,
            "email": p.email,
            "firstName": p.first_name,
            "lastName": p.last_name,
            "enabled": True,
            "emailVerified": True,
            # "tenant" becomes the token claim the core API trusts (declared admin-only in Keycloak)
            "attributes": {
                "employee_key": [p.key],
                "team": [p.team],
                "title": [p.title],
                "tenant": [c.tenant],
            },
            "groups": sorted(group_path(g) for g in p.groups),
        }
        for p in ds.people
    ]
    return {"ifResourceExists": "OVERWRITE", "groups": groups, "users": users}


# --- writing ---------------------------------------------------------------------------------


def _dump(path: Path, data) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(data, indent=2, sort_keys=True, ensure_ascii=False) + "\n", encoding="utf-8")


def _dump_lines(path: Path, rows: list[dict]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", encoding="utf-8") as f:
        for row in rows:
            f.write(json.dumps(row, sort_keys=True, ensure_ascii=False) + "\n")


def write(ds: Dataset, out: Path, overwrite: bool = False) -> dict:
    if out.exists() and any(out.iterdir()):
        if not overwrite:
            raise FileExistsError(f"{out} is not empty; pass --overwrite to replace it")
        if not (out / "manifest.json").exists():
            raise FileExistsError(
                f"{out} doesn't look like generator output (no manifest.json); refusing to delete it"
            )
        shutil.rmtree(out)
    out.mkdir(parents=True, exist_ok=True)

    c = ds.config
    _dump(
        out / "tenant.json", {"slug": c.tenant, "name": c.company, "domain": c.domain, "admins": admins(ds)}
    )
    _dump(out / "users.json", users_json(ds))
    _dump(out / "groups.json", groups_payload(c.tenant))
    _dump(out / "memberships.json", memberships_json(ds))
    for collection in ("documents", "tickets", "chats"):
        _dump_lines(
            out / "objects" / f"{collection}.jsonl",
            [o.to_json(c.base_url) for o in ds.objects if o.collection == collection],
        )
    _dump(out / "keycloak" / "partial-import.json", keycloak_json(ds))
    _dump(out / "truth.json", truth_json(ds))
    _dump(out / "graph_truth.json", ds.graph_truth)

    files = sorted(p for p in out.rglob("*") if p.is_file())
    manifest = {
        "generator_version": GENERATOR_VERSION,
        "faker_version": faker.VERSION,
        "seed": c.seed,
        "tenant": c.tenant,
        "reference_time": c.reference_time.strftime("%Y-%m-%dT%H:%M:%SZ"),
        "counts": counts(ds),
        "files": {str(p.relative_to(out)): hashlib.sha256(p.read_bytes()).hexdigest() for p in files},
    }
    _dump(out / "manifest.json", manifest)
    return manifest


def counts(ds: Dataset) -> dict:
    out = {
        "users": len(ds.people),
        "teams": len(TEAMS),
        "groups": len(groups_payload(ds.config.tenant)),
        "memberships": sum(len(p.groups) for p in ds.people),
    }
    for collection in ("documents", "tickets", "chats"):
        out[collection] = sum(1 for o in ds.objects if o.collection == collection)
    out["objects"] = len(ds.objects)
    out["curated"] = sum(1 for o in ds.objects if o.metadata.get("curated"))
    out["deleted_in_source"] = sum(1 for o in ds.objects if o.deleted)
    return out


def group_id(tenant: str, key: str) -> str:
    return stable_id(tenant, "group", key)
