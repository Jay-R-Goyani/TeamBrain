"""The engineering story (M5/M6): the conventions the extractor relies on, and graph_truth."""

import re

import pytest

from kayzen_gen import dataset
from kayzen_gen.engineering import NIMBUS, TECHNOLOGIES
from kayzen_gen.people import effective_groups

SMALL = dataset.Config(
    seed=7, users=30, objects=200, tenant="globex", company="Globex Test", domain="globex.test"
)


@pytest.fixture(scope="module", params=[dataset.Config(), SMALL], ids=["kayzen", "globex"])
def ds(request) -> dataset.Dataset:
    return dataset.build(request.param)


def story(ds):
    ids = {i for ids in ds.graph_truth["objects"].values() for i in ids}
    return [o for o in ds.objects if o.id in ids]


def by_title(ds, title):
    return next(o for o in story(ds) if o.title == title)


def readers(ds, obj) -> set[str]:
    if obj.acl.get("company"):
        return {p.email for p in ds.people}
    groups = set(obj.acl.get("groups", []))
    return {p.email for p in ds.people if p.email in obj.acl.get("users", []) or effective_groups(p) & groups}


def test_story_is_curated_and_every_project_item_names_its_project(ds):
    objects = story(ds)
    assert len(objects) == 41
    projects = set(ds.graph_truth["projects"])
    for o in objects:
        assert o.metadata["curated"] is True
        if o.title not in ("Auth Service — overview",) and not o.title.startswith("Confidential:"):
            assert o.metadata["project"] in projects, o.title


def test_tickets_follow_the_contract(ds):
    emails = {p.email for p in ds.people}
    tickets = [o for o in story(ds) if o.collection == "tickets"]
    assert len(tickets) == 15
    for t in tickets:
        key = t.metadata["key"]
        assert re.fullmatch(r"[A-Z]+-\d+", key) and t.title.startswith(f"{key}: ")
        assert t.metadata["assignee"] in emails and t.metadata["reporter"] in emails
        assert t.metadata["reporter"] == t.author
        assert t.metadata["status"] and t.metadata["priority"]


def test_owners_speakers_and_deciders_are_real_people(ds):
    names = {p.display_name for p in ds.people}
    for o in story(ds):
        for line in re.findall(
            r"^- [^:\n]+: (.+)$", o.body.split("## Owners", 1)[1] if "## Owners" in o.body else "", re.M
        ):
            assert line in names, (o.title, line)
        for speaker in re.findall(r"^\*\*(.+?)\*\*:", o.body, re.M):
            assert speaker in names, (o.title, speaker)
        if "## Decision" in o.body:
            decided = re.search(r"Decided by: (.+)", o.body).group(1)
            assert all(n in names for n in decided.split(" and "))


def test_everyone_named_on_an_object_can_read_it(ds):
    by_name = {p.display_name: p.email for p in ds.people}
    for o in story(ds):
        named = {o.author}
        named |= {o.metadata[k] for k in ("assignee", "reporter") if k in o.metadata}
        if "## Owners" in o.body:
            named |= {
                by_name[n] for n in re.findall(r"^- [^:\n]+: (.+)$", o.body.split("## Owners", 1)[1], re.M)
            }
        named |= {by_name[n] for n in re.findall(r"^\*\*(.+?)\*\*:", o.body, re.M)}
        if o.title.startswith("Confidential:"):
            # the HR-only hiring plan names people who must not be able to read it: that's the test case
            assert not (named - {o.author}) <= readers(ds, o), o.title
            continue
        assert named <= readers(ds, o), o.title


def test_the_kafka_expert_has_strong_evidence_and_the_thanked_person_none(ds):
    truth = ds.graph_truth
    expert, second = truth["experts"]["Kafka"]["strong"][0], truth["experts"]["Kafka"]["good"][0]
    thanked = truth["experts"]["Kafka"]["not_experts"][0]
    objects = story(ds)
    assigned = lambda email: [o for o in objects if o.metadata.get("assignee") == email]  # noqa: E731
    assert len([o for o in objects if o.author == expert and "Kafka" in o.body + o.title]) >= 3
    assert any("consumer lag" in o.title.lower() for o in assigned(expert))
    assert len(assigned(second)) >= 2
    name = truth["people"]["thanked_only"]["name"]
    # only ever thanked or cc'd: never an author, assignee, owner or speaker
    for o in objects:
        assert o.author != thanked and o.metadata.get("assignee") != thanked
        assert f": {name}" not in o.body and f"**{name}**" not in o.body
    assert sum(name in o.body for o in objects) == 2


def test_kubernetes_is_only_mentioned_once_in_passing(ds):
    mentions = [o for o in story(ds) if "Kubernetes" in o.body]
    assert len(mentions) == 1 and mentions[0].collection == "chats"
    assert ds.graph_truth["experts"]["Kubernetes"]["strong"] == []


def test_technologies_named_for_each_project_appear_in_its_pages(ds):
    for project, facts in ds.graph_truth["projects"].items():
        text = " ".join(o.body for o in story(ds) if o.metadata.get("project") == project)
        for tech in facts["technologies"]:
            assert tech in TECHNOLOGIES and tech in text, (project, tech)


def test_outdated_design_note_and_the_decision_that_replaced_it(ds):
    conflict = ds.graph_truth["conflicts"][0]
    old = next(o for o in ds.objects if o.id == conflict["outdated"]["document"])
    new = next(o for o in ds.objects if o.id == conflict["current"]["document"])
    assert "RabbitMQ" in old.body and old.updated_at < new.updated_at
    assert "Adopt Kafka for asynchronous event processing" in new.body


def test_the_ambiguous_mention_is_a_bare_first_name(ds):
    amb = ds.graph_truth["ambiguous_mentions"][0]
    thread = next(o for o in ds.objects if o.id == amb["document"])
    assert re.search(rf"\b{amb['mention']} said\b", thread.body)
    assert all(p.first_name == amb["mention"] for p in ds.people if p.email in amb["candidates"])


def test_kayzen_has_a_genuinely_ambiguous_first_name():
    amb = dataset.build(dataset.Config()).graph_truth["ambiguous_mentions"][0]
    assert len(amb["candidates"]) >= 2


def test_project_nimbus_is_leadership_only(ds):
    restricted = ds.graph_truth["restricted"]
    nimbus = [o for o in ds.objects if o.metadata.get("project") == NIMBUS]
    assert sorted(o.id for o in nimbus) == restricted["objects"]
    for o in nimbus:
        assert o.acl == {"groups": ["leadership"]}
        assert readers(ds, o) == set(restricted["readers"])
    # nothing anyone else can read even names it
    others = [o for o in ds.objects if o.metadata.get("project") != NIMBUS]
    assert not [o for o in others if "Nimbus" in o.title + o.body]


def test_story_text_uses_the_company_name(ds):
    name = ds.config.company
    assert name in by_title(ds, "Project Atlas — Event Pipeline Architecture").body
    other = "Globex" if name.startswith("Kayzen") else "Kayzen"
    assert not [o for o in story(ds) if other in o.title + o.body]


def test_adding_the_story_changed_nothing_generated_before_it():
    ds = dataset.build(dataset.Config())
    first_story_id = min(i for ids in ds.graph_truth["objects"].values() for i in ids)
    assert first_story_id not in {"doc-00001", "tkt-00001", "chat-00001"}
    assert [o.id for o in ds.objects if not o.metadata.get("curated")][:2] == ["doc-00001", "doc-00002"]


def test_export_writes_drive_slack_and_jira_files(tmp_path):
    from kayzen_gen.cli import main

    data, out = tmp_path / "data", tmp_path / "export"
    assert main(["generate", "--out", str(data)]) == 0
    assert main(["export", "--data", str(data), "--out", str(out)]) == 0
    atlas = (out / "slack" / "project-atlas.md").read_text()
    assert "DEMO DATA" in atlas and "- **" in atlas
    assert (
        (out / "drive" / "kafka-consumer-lag-incident-rca.md").read_text().startswith("# Kafka consumer lag")
    )
    issues = (out / "jira" / "issues.csv").read_text()
    assert "ATLAS-19" in issues and "@kayzen.tech" in issues
    # refuses to write into a folder that already has files
    assert main(["export", "--data", str(data), "--out", str(out)]) == 1


def test_local_people_join_without_changing_anything_generated():
    from kayzen_gen import dataset

    base = dataset.build(dataset.Config(users=60, objects=300))
    extra = (
        {"name": "Asha Rao", "email": "Asha@Example.com", "team": "eng", "title": "Engineer", "admin": True},
    )
    ds = dataset.build(dataset.Config(users=60, objects=300, extra_people=extra))
    assert [o.id for o in ds.objects] == [o.id for o in base.objects]
    assert [p.email for p in ds.people[:-1]] == [p.email for p in base.people]
    asha = ds.people[-1]
    assert (asha.display_name, asha.email, asha.groups) == ("Asha Rao", "asha@example.com", ["eng"])
    assert "asha@example.com" in dataset.admins(ds)
