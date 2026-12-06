import re
from pathlib import Path

import pytest
import samples as s

from sensitive_data.detectors import DetectorConfigError, RegexDetector, builtin_detectors, load_detectors
from sensitive_data.scanner import MAX_PASSAGES, Passage, Scanner

SCANNER = Scanner(builtin_detectors())


def by_type(findings):
    return {f.type: f for f in findings}


def test_counts_distinct_values_and_records_where_they_are():
    passages = [
        Passage(0, None, f"Keys: {s.AWS_ACCESS_KEY_ID} and {s.AWS_TEMP_ACCESS_KEY_ID}"),
        # the overlap of the next passage repeats the end of this one: same value, counted once
        Passage(1, "Setup", f"... {s.AWS_TEMP_ACCESS_KEY_ID}. Mail {s.EMAIL}"),
        Passage(2, None, "Nothing here."),
    ]
    findings = by_type(SCANNER.scan("Runbook", passages))
    assert set(findings) == {"aws_access_key_id", "email"}
    aws = findings["aws_access_key_id"]
    assert (aws.count, aws.passages, aws.in_title) == (2, (0, 1), False)
    assert (aws.category, aws.severity) == ("secret", "high")
    assert findings["email"].passages == (1,)


def test_title_and_headings_are_scanned_too():
    passages = [Passage(0, f"Card {s.CARD_VISA}", "Body.")]
    findings = by_type(SCANNER.scan(f"Aadhaar {s.AADHAAR} scan", passages))
    assert findings["aadhaar"].in_title and findings["aadhaar"].passages == ()
    assert findings["credit_card"].passages == (0,)


def test_most_severe_first_then_most_found():
    passages = [Passage(0, None, f"{s.EMAIL} {s.PAN} {s.SSN} {s.PRIVATE_KEY} other@kayzen.tech")]
    assert [f.type for f in SCANNER.scan(None, passages)] == ["private_key", "us_ssn", "indian_pan", "email"]


def test_passage_numbers_are_capped():
    passages = [Passage(i, None, f"contact {s.EMAIL}") for i in range(50)]
    email = SCANNER.scan(None, passages)[0]
    assert email.passages == tuple(range(MAX_PASSAGES))
    assert email.count == 1


def test_a_clean_document_has_no_findings():
    assert SCANNER.scan("Quarterly planning", [Passage(0, "Goals", "Ship the search revamp by June.")]) == []


def test_findings_never_carry_the_values():
    findings = SCANNER.scan(s.GITHUB_TOKEN, [Passage(0, None, f"{s.CARD_VISA} {s.SLACK_TOKEN}")])
    dumped = repr(findings) + repr([f.to_json() for f in findings])
    for value in (s.GITHUB_TOKEN, s.CARD_VISA, s.CARD_VISA_COMPACT, s.SLACK_TOKEN):
        assert value not in dumped
    assert findings[0].to_json().keys() == {"type", "category", "severity", "count", "passages", "inTitle"}


# --- choosing and adding detectors ----------------------------------------------------------


def test_a_subset_of_the_built_in_detectors():
    detectors = load_detectors(enabled=["email", "phone"])
    assert {d.name for d in detectors} == {"email", "phone"}
    with pytest.raises(DetectorConfigError, match="unknown detectors: nope"):
        load_detectors(enabled=["email", "nope"])


def employee_ids():
    """A plugin factory (referenced as tests.test_scanner:employee_ids)."""
    return [RegexDetector("employee_id", "pii", "low", re.compile(r"\bKZ-\d{6}\b"))]


def test_plugins_add_detectors(monkeypatch):
    monkeypatch.syspath_prepend(str(Path(__file__).parent))
    detectors = load_detectors(plugins=["test_scanner:employee_ids"])
    assert detectors[-1].name == "employee_id"
    findings = Scanner(detectors).scan(None, [Passage(0, None, f"Badge KZ-004211, mail {s.EMAIL}")])
    assert {f.type for f in findings} == {"employee_id", "email"}


@pytest.mark.parametrize(
    ("spec", "message"),
    [
        ("no_colon", "must look like"),
        ("missing.module:factory", "can't load plugin"),
        ("test_scanner:does_not_exist", "can't load plugin"),
        ("test_scanner:bad_detectors", "bad name, category or severity"),
        ("test_scanner:not_detectors", "is not a detector"),
        ("test_scanner:conflicting", "disagree"),
    ],
)
def test_bad_plugins_are_refused(monkeypatch, spec, message):
    monkeypatch.syspath_prepend(str(Path(__file__).parent))
    with pytest.raises(DetectorConfigError, match=message):
        load_detectors(plugins=[spec])


def bad_detectors():
    return [RegexDetector("Bad Name", "pii", "low", re.compile("x"))]


def not_detectors():
    return ["email"]


def conflicting():
    return [RegexDetector("email", "pii", "high", re.compile("x"))]
