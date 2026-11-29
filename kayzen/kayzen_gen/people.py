"""Employees, reporting lines and group memberships."""

from __future__ import annotations

import random
import re
import unicodedata
import uuid
from dataclasses import dataclass, field

from faker import Faker

from kayzen_gen.company import EXTRA_GROUPS, TEAMS, ancestors, split_headcount

# Namespace for deterministic ids. Changing it changes every id in the dataset.
ID_NAMESPACE = uuid.UUID("6f1d2c1e-7a54-4c3e-9b8e-2f6a1a7d9e01")


def stable_id(tenant: str, kind: str, key: str) -> str:
    return str(uuid.uuid5(ID_NAMESPACE, f"{tenant}:{kind}:{key}"))


@dataclass
class Person:
    key: str
    id: str
    first_name: str
    last_name: str
    email: str
    team: str
    title: str
    manager: str | None = None  # person key
    joined_on: str = ""
    groups: list[str] = field(default_factory=list)  # direct memberships

    @property
    def display_name(self) -> str:
        return f"{self.first_name} {self.last_name}"


def _ascii(s: str) -> str:
    s = unicodedata.normalize("NFKD", s).encode("ascii", "ignore").decode()
    return re.sub(r"[^a-z]", "", s.lower())


def generate_people(
    tenant: str, domain: str, total: int, rng: random.Random, fake: Faker, reference_year: int
) -> list[Person]:
    counts = split_headcount(total)
    used_emails: set[str] = set()
    people: list[Person] = []

    def new_person(team: str, title: str) -> Person:
        first, last = fake.first_name(), fake.last_name()
        local = f"{_ascii(first)}.{_ascii(last)}".strip(".") or "employee"
        email, n = f"{local}@{domain}", 2
        while email in used_emails:
            email, n = f"{local}{n}@{domain}", n + 1
        used_emails.add(email)
        key = f"emp-{len(people) + 1:04d}"
        year = rng.randint(reference_year - 9, reference_year - 1)
        joined = f"{year}-{rng.randint(1, 12):02d}-{rng.randint(1, 28):02d}"
        p = Person(key, stable_id(tenant, "user", key), first, last, email, team, title, joined_on=joined)
        people.append(p)
        return p

    # The CEO sits in Operations so every person belongs to exactly one team.
    ceo = new_person("operations", "Chief Executive Officer")
    counts["operations"] -= 1

    leads: dict[str, Person] = {}
    for team in TEAMS:  # parents come before children in TEAMS
        n = counts[team.key]
        if n == 0:
            continue
        lead_title = "Chief Technology Officer" if team.key == "eng" else f"Head of {team.name}"
        lead = new_person(team.key, lead_title)
        parent_lead = leads.get(team.parent) if team.parent else None
        lead.manager = (parent_lead or ceo).key
        leads[team.key] = lead
        for _ in range(n - 1):
            member = new_person(team.key, rng.choice(team.titles))
            member.manager = lead.key

    managers = {p.manager for p in people if p.manager}
    for p in people:
        p.groups.append(p.team)
        if p.key in managers:
            p.groups.append("people-managers")
    ceo.groups.append("leadership")
    for team in TEAMS:
        if team.parent is None and team.key in leads:
            leads[team.key].groups.append("leadership")
    return people


def groups_payload(tenant: str) -> list[dict]:
    out = []
    for t in TEAMS:
        out.append(
            {
                "id": stable_id(tenant, "group", t.key),
                "key": t.key,
                "name": t.name,
                "parent": t.parent,
                "kind": "team",
            }
        )
    for key, name, description in EXTRA_GROUPS:
        out.append(
            {
                "id": stable_id(tenant, "group", key),
                "key": key,
                "name": name,
                "parent": None,
                "kind": "group",
                "description": description,
            }
        )
    return out


def effective_groups(person: Person) -> set[str]:
    """Direct groups plus every ancestor of a team the person is in."""
    out = set(person.groups)
    for g in person.groups:
        if g in {t.key for t in TEAMS}:
            out.update(ancestors(g))
    return out
