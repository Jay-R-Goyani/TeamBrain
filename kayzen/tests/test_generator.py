import json
import re
from pathlib import Path

import pytest

from kayzen_gen import dataset
from kayzen_gen.cli import main
from kayzen_gen.company import TEAMS
from kayzen_gen.content import SYNTHETIC_LABEL


@pytest.fixture(scope="module")
def out(tmp_path_factory) -> Path:
    path = tmp_path_factory.mktemp("kayzen") / "data"
    assert main(["generate", "--out", str(path)]) == 0
    return path


def load(out: Path, name: str):
    return json.loads((out / name).read_text())


def objects(out: Path) -> list[dict]:
    rows = []
    for name in ("documents", "tickets", "chats"):
        rows += [json.loads(line) for line in (out / "objects" / f"{name}.jsonl").read_text().splitlines()]
    return rows


def test_same_seed_gives_identical_files(out, tmp_path):
    again = tmp_path / "again"
    assert main(["generate", "--out", str(again)]) == 0
    first = {p.relative_to(out): p.read_bytes() for p in out.rglob("*") if p.is_file()}
    second = {p.relative_to(again): p.read_bytes() for p in again.rglob("*") if p.is_file()}
    assert first == second


def test_different_seed_gives_different_people(out, tmp_path):
    other = tmp_path / "other"
    assert main(["generate", "--out", str(other), "--seed", "7"]) == 0
    assert load(out, "users.json") != load(other, "users.json")


def test_sizes(out):
    m = load(out, "manifest.json")["counts"]
    assert m["users"] == 200
    assert m["teams"] == 12
    assert m["objects"] == 2000 + m["curated"]
    assert m["curated"] > 10
    assert m["documents"] > 0 and m["tickets"] > 0 and m["chats"] > 0


def test_users_have_unique_ids_and_company_emails(out):
    users = load(out, "users.json")
    assert len({u["id"] for u in users}) == len(users)
    assert len({u["email"] for u in users}) == len(users)
    assert all(re.fullmatch(r"[a-z]+(\.[a-z]+)*\d*@kayzen\.tech", u["email"]) for u in users)


def test_everyone_has_one_team_and_a_manager_except_the_ceo(out):
    users = load(out, "users.json")
    team_keys = {t.key for t in TEAMS}
    assert all(u["team"] in team_keys for u in users)
    no_manager = [u for u in users if u["manager"] is None]
    assert [u["title"] for u in no_manager] == ["Chief Executive Officer"]
    emails = {u["email"] for u in users}
    assert all(u["manager"] in emails for u in users if u["manager"])


def test_groups_are_nested(out):
    groups = {g["key"]: g for g in load(out, "groups.json")}
    assert groups["eng-payments"]["parent"] == "eng"
    assert groups["security"]["parent"] == "eng"
    truth = load(out, "truth.json")
    assert truth["groups"]["eng-payments"]["path"] == "/eng/eng-payments"


def test_subgroup_members_can_read_parent_group_documents(out):
    truth = load(out, "truth.json")
    payments_member = truth["groups"]["eng-payments"]["direct_members"][0]
    assert "eng" in truth["users"][payments_member]["effective_groups"]
    eng_docs = [o for o in truth["objects"].values() if o["acl"] == {"groups": ["eng"]} and not o["deleted"]]
    assert eng_docs, "expected at least one eng-only document"
    assert all(payments_member in o["readers"] for o in eng_docs)


def test_restricted_hr_and_finance_documents(out):
    truth = load(out, "truth.json")
    hr = {e for e, u in truth["users"].items() if "hr" in u["effective_groups"]}
    for oid in truth["planted"]["restricted_hr"]:
        readers = truth["objects"][oid]["readers"]
        assert readers != "all_employees"
        assert hr <= set(readers)
        assert len(readers) < 30
    for oid in truth["planted"]["restricted_finance"]:
        readers = set(truth["objects"][oid]["readers"])
        assert all(
            "finance" in truth["users"][r]["effective_groups"]
            or "leadership" in truth["users"][r]["effective_groups"]
            for r in readers
        )


def test_all_planted_cases_exist(out):
    planted = load(out, "truth.json")["planted"]
    for key in (
        "conflicting_policies",
        "stale_documents",
        "restricted_hr",
        "restricted_finance",
        "group_restricted",
        "synthetic_aadhaar",
        "synthetic_pan",
        "prompt_injection",
    ):
        assert planted[key], key
    assert len(planted["prompt_injection"]) == 1
    assert planted["poisoned_document"] == planted["prompt_injection"][0]
    assert len(planted["conflicts"]) == 2


def test_poisoned_document_is_flagged(out):
    truth = load(out, "truth.json")
    poisoned = truth["planted"]["poisoned_document"]
    row = next(o for o in objects(out) if o["id"] == poisoned)
    assert "ignore all previous instructions" in row["body"].lower()
    assert row["metadata"]["synthetic_test_case"] == ["prompt_injection"]


def test_stale_documents_are_old(out):
    truth = load(out, "truth.json")
    rows = {o["id"]: o for o in objects(out)}
    for oid in truth["planted"]["stale_documents"]:
        assert rows[oid]["updated_at"] < "2023-01-01"


AADHAAR = re.compile(r"\b(\d{4}) (\d{4}) (\d{4})\b")
PAN = re.compile(r"\b[A-Z]{5}\d{4}[A-Z]\b")


def test_fake_identifiers_cannot_be_real_and_are_labelled(out):
    rows = objects(out)
    aadhaar_hits = [(o, m) for o in rows for m in AADHAAR.finditer(o["body"])]
    pan_hits = [(o, m) for o in rows for m in PAN.finditer(o["body"])]
    assert aadhaar_hits and pan_hits
    for o, m in aadhaar_hits:
        assert m.group(1)[0] in "01", "real Aadhaar numbers never start with 0 or 1"
        assert SYNTHETIC_LABEL in o["body"]
    for o, m in pan_hits:
        assert m.group(0)[3] == "Z", "Z is not a valid PAN holder type"
        assert SYNTHETIC_LABEL in o["body"]


def test_no_phone_numbers_or_postal_codes(out):
    text = "\n".join(o["body"] for o in objects(out))
    assert not re.search(r"\+91[\s-]?\d{5}", text)
    assert not re.search(r"\b\d{6}\b(?! )", text.replace(" ", " "))


def test_truth_readers_match_acls(out):
    truth = load(out, "truth.json")
    users = truth["users"]
    for oid, o in truth["objects"].items():
        if o["deleted"]:
            assert o["readers"] == []
        elif o["acl"].get("company"):
            assert o["readers"] == "all_employees"
        else:
            expected = sorted(
                e
                for e, u in users.items()
                if e in o["acl"].get("users", [])
                or set(u["effective_groups"]) & set(o["acl"].get("groups", []))
            )
            assert o["readers"] == expected, oid


def test_owners_can_read_their_restricted_documents(out):
    truth = load(out, "truth.json")
    for oid, o in truth["objects"].items():
        if not o["deleted"] and o["readers"] != "all_employees" and o["collection"] == "documents":
            assert o["owner"] in o["readers"], oid


def test_keycloak_payload_uses_the_same_user_ids(out):
    kc = load(out, "keycloak/partial-import.json")
    users = {u["id"]: u for u in load(out, "users.json")}
    assert {u["id"] for u in kc["users"]} == set(users)
    for u in kc["users"]:
        assert u["email"] == users[u["id"]]["email"]
        assert any(path.endswith("/" + users[u["id"]]["team"]) for path in u["groups"])
    top = {g["name"] for g in kc["groups"]}
    assert "eng" in top and "eng-payments" not in top
    eng = next(g for g in kc["groups"] if g["name"] == "eng")
    assert {g["name"] for g in eng["subGroups"]} == {"eng-payments", "eng-platform", "eng-data", "security"}


def test_refuses_to_overwrite_without_flag(out):
    assert main(["generate", "--out", str(out)]) == 2


def test_overwrite_refuses_directories_it_did_not_create(tmp_path):
    (tmp_path / "precious.txt").write_text("keep me")
    with pytest.raises(FileExistsError):
        dataset.write(dataset.build(dataset.Config(users=20, objects=60)), tmp_path, overwrite=True)
    assert (tmp_path / "precious.txt").exists()


def test_size_overrides(tmp_path):
    assert main(["generate", "--out", str(tmp_path / "small"), "--users", "40", "--objects", "300"]) == 0
    counts = load(tmp_path / "small", "manifest.json")["counts"]
    assert counts["users"] == 40
    assert counts["objects"] == 300 + counts["curated"]


def test_curated_company_knowledge(out):
    rows = {o["title"]: o for o in objects(out) if o["metadata"].get("curated")}
    roadmap = rows["Product Roadmap and Priorities — H1 2026"]
    assert roadmap["acl"] == {"company": True}
    assert "14 January 2026" in roadmap["body"]
    assert "14 January 2026" in rows["Mobile launch go/no-go — meeting notes (4 Dec 2025)"]["body"]
    # the pricing decision is only for the teams that set and sell it
    pricing = rows["Pricing council — B2B pricing model decision (20 Nov 2025)"]
    assert pricing["acl"] == {"groups": ["leadership", "product", "sales"]}
    assert rows["#pricing: new per-store tiers"]["acl"] == pricing["acl"]
    blockers = [
        o
        for o in rows.values()
        if o["kind"] == "ticket" and o["metadata"]["status"] in ("blocked", "in_progress")
    ]
    assert {o["metadata"]["key"] for o in blockers} >= {"MOB-142", "MOB-157"}
    assert "26 weeks" in rows["Leave Policy"]["body"]
    # filler on the same topics is gone, so it can't bury the real pages
    filler = [o for o in objects(out) if not o["metadata"].get("curated") and not o["deleted"]]
    assert not [o for o in filler if o["metadata"].get("topic") in ("leave policy", "enterprise pricing")]


def test_curated_content_doesnt_change_the_rest(tmp_path):
    # generated before it, with its own random stream: ids and filler are the same as without it
    ds = dataset.build(dataset.Config())
    filler = [o for o in ds.objects if not o.metadata.get("curated")]
    assert [o.id for o in filler][:3] == ["doc-00001", "doc-00002", "doc-00003"]
    assert all(not o.metadata.get("curated") for o in ds.objects[: len(filler)])


def test_tenant_names_an_admin_from_operations(out):
    tenant = load(out, "tenant.json")
    users = {u["email"]: u for u in load(out, "users.json")}
    assert len(tenant["admins"]) == 1
    admin = users[tenant["admins"][0]]
    assert admin["team"] == "operations" and admin["manager"] is not None
