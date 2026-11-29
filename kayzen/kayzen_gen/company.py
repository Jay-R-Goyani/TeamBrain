"""Org structure: teams, extra groups and how headcount is split between teams."""

from __future__ import annotations

from dataclasses import dataclass


@dataclass(frozen=True)
class Team:
    key: str
    name: str
    parent: str | None
    weight: int  # share of headcount
    titles: tuple[str, ...]
    topics: tuple[str, ...]


TEAMS: tuple[Team, ...] = (
    Team(
        "eng",
        "Engineering",
        None,
        3,
        ("Principal Engineer", "Engineering Manager"),
        ("architecture review", "engineering roadmap", "hiring plan", "tech debt budget"),
    ),
    Team(
        "eng-payments",
        "Payments",
        "eng",
        24,
        ("Software Engineer", "Senior Software Engineer", "SRE"),
        (
            "UPI settlement",
            "refund reconciliation",
            "payment gateway timeouts",
            "card tokenisation",
            "chargeback handling",
        ),
    ),
    Team(
        "eng-platform",
        "Platform",
        "eng",
        22,
        ("Platform Engineer", "Senior Platform Engineer", "DevOps Engineer"),
        (
            # not "Kubernetes upgrade": the engineering story keeps Kubernetes as the technology with only a
            # passing mention, so the expert finder's thin-evidence case stays testable
            "cluster upgrade",
            "CI pipeline",
            "observability stack",
            "service mesh rollout",
            "cost optimisation",
        ),
    ),
    Team(
        "eng-data",
        "Data",
        "eng",
        16,
        ("Data Engineer", "Analytics Engineer", "Data Scientist"),
        ("demand forecasting", "inventory data pipeline", "customer segmentation", "dbt models"),
    ),
    Team(
        "security",
        "Security",
        "eng",
        10,
        ("Security Engineer", "Security Analyst"),
        ("access reviews", "vulnerability management", "phishing simulation", "SOC 2 evidence"),
    ),
    Team(
        "product",
        "Product",
        None,
        14,
        ("Product Manager", "Senior Product Manager", "Product Designer"),
        ("checkout redesign", "loyalty programme", "store locator", "mobile app onboarding"),
    ),
    Team(
        "sales",
        "Sales",
        None,
        28,
        ("Account Executive", "Sales Manager", "Key Account Manager"),
        ("Q3 pipeline", "enterprise pricing", "distributor contracts", "festive season targets"),
    ),
    Team(
        "marketing",
        "Marketing",
        None,
        14,
        ("Marketing Manager", "Content Strategist", "Growth Marketer"),
        ("Diwali campaign", "brand guidelines", "social media calendar", "influencer programme"),
    ),
    Team(
        "hr",
        "Human Resources",
        None,
        10,
        ("HR Business Partner", "Talent Acquisition Specialist", "People Operations Specialist"),
        ("onboarding", "performance reviews", "leave policy", "hiring pipeline"),
    ),
    Team(
        "finance",
        "Finance",
        None,
        12,
        ("Financial Analyst", "Accountant", "Finance Manager"),
        ("quarterly close", "vendor payments", "GST filing", "budget planning"),
    ),
    Team(
        "operations",
        "Operations",
        None,
        22,
        ("Operations Manager", "Store Operations Lead", "Supply Chain Analyst"),
        ("warehouse capacity", "last-mile delivery", "store openings", "inventory shrinkage"),
    ),
    Team(
        "support",
        "Customer Support",
        None,
        26,
        ("Support Agent", "Senior Support Agent", "Support Team Lead"),
        ("refund requests", "delivery delays", "app login issues", "loyalty points disputes"),
    ),
)

# Groups that aren't teams. Membership is derived from the org chart.
EXTRA_GROUPS = (
    ("people-managers", "People Managers", "Everyone who manages a team."),
    ("leadership", "Leadership", "CEO and heads of top-level teams."),
)

TEAM_BY_KEY = {t.key: t for t in TEAMS}


def split_headcount(total: int) -> dict[str, int]:
    """Largest-remainder split of `total` people across teams, at least one per team."""
    if total < len(TEAMS):
        raise ValueError(f"need at least {len(TEAMS)} users, one per team")
    weights = sum(t.weight for t in TEAMS)
    exact = {t.key: total * t.weight / weights for t in TEAMS}
    counts = {k: max(1, int(v)) for k, v in exact.items()}
    by_remainder = sorted(TEAMS, key=lambda t: (-(exact[t.key] - int(exact[t.key])), t.key))
    i = 0
    while sum(counts.values()) < total:
        counts[by_remainder[i % len(TEAMS)].key] += 1
        i += 1
    while sum(counts.values()) > total:
        biggest = max(sorted(counts), key=lambda k: counts[k])
        counts[biggest] -= 1
    return counts


def ancestors(team_key: str) -> list[str]:
    """Parent chain of a team, nearest first."""
    out = []
    parent = TEAM_BY_KEY[team_key].parent
    while parent:
        out.append(parent)
        parent = TEAM_BY_KEY[parent].parent
    return out


def group_path(key: str) -> str:
    """Keycloak-style path, e.g. /eng/eng-payments."""
    if key in TEAM_BY_KEY:
        return "/" + "/".join(reversed([key, *ancestors(key)]))
    return "/" + key
