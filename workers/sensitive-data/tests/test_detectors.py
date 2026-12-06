"""Every built-in detector: what it must find, and realistic text it must leave alone."""

import uuid

import pytest
import samples as s

from sensitive_data.detectors import builtin_detectors

DETECTORS = builtin_detectors()


def found(text: str) -> dict[str, list[str]]:
    """Detector name -> canonical values found in ``text``."""
    out: dict[str, list[str]] = {}
    for d in DETECTORS:
        for value in d.find(text):
            out.setdefault(d.name, []).append(value)
    return out


TRUE_POSITIVES = [
    ("private_key", f"Here is the old key:\n{s.PRIVATE_KEY}\nrotate it"),
    (
        "private_key",
        "-----BEGIN ENCRYPTED " + "PRIVATE KEY-----\nMIIFHDBOBgkqhkiG9w0BBQ0wQTApBgkqhkiG9w0BBQww",
    ),
    # a long key cut across passages: the header alone, at the end of one
    ("private_key", s.OPENSSH_KEY_HEADER_ONLY),
    ("aws_access_key_id", f"aws_access_key_id = {s.AWS_ACCESS_KEY_ID}"),
    ("aws_access_key_id", f"temporary credentials: {s.AWS_TEMP_ACCESS_KEY_ID}."),
    ("aws_secret_access_key", f"aws_secret_access_key = {s.AWS_SECRET_ACCESS_KEY}"),
    ("aws_secret_access_key", f'"AWS_SECRET_ACCESS_KEY": "{s.AWS_SECRET_ACCESS_KEY}"'),
    ("github_token", f"export GITHUB_TOKEN={s.GITHUB_TOKEN}"),
    ("github_token", f"token: {s.GITHUB_FINE_GRAINED}"),
    ("slack_token", f"SLACK_BOT_TOKEN={s.SLACK_TOKEN}"),
    ("slack_webhook_url", f"Alerts go to {s.SLACK_WEBHOOK} (ops channel)"),
    ("google_api_key", f"maps key {s.GOOGLE_API_KEY} in the frontend"),
    ("jwt", f"Authorization: Bearer {s.JWT}"),
    ("secret_assignment", s.PASSWORD_ASSIGNMENT),
    ("secret_assignment", s.API_KEY_ASSIGNMENT),
    ("secret_assignment", 'config = {"client_secret": "8fJ2-kQ9x_Lm4Zp7"}'),
    ("credit_card", f"Card on file: {s.CARD_VISA}, exp 09/27"),
    ("credit_card", f"pan={s.CARD_VISA_COMPACT}"),
    ("credit_card", f"Mastercard {s.CARD_MASTERCARD}"),
    ("credit_card", f"Amex {s.CARD_AMEX}"),
    ("iban", f"Please pay to {s.IBAN_GB}."),
    ("iban", f"IBAN: {s.IBAN_DE}"),
    ("aadhaar", f"Aadhaar: {s.AADHAAR}"),
    ("aadhaar", f"UID {s.AADHAAR.replace(' ', '-')}"),
    ("indian_pan", f"PAN card {s.PAN} attached"),
    ("us_ssn", f"SSN: {s.SSN}"),
    ("email", f"Contact {s.EMAIL} for access."),
    ("phone", f"Call me on {s.PHONE_INTL} after 6."),
    ("phone", "Berlin office: +49 30 901820"),
    ("phone", f"US desk {s.PHONE_US}"),
]


@pytest.mark.parametrize(("name", "text"), TRUE_POSITIVES)
def test_finds(name, text):
    assert name in found(text), f"{name} missed"


FALSE_POSITIVES = [
    # identifiers that merely look random
    ("uuid", f"Document {uuid.UUID('7f1c2a4e-9b3d-4e5f-8a6b-1c2d3e4f5a6b')} was reindexed"),
    (
        "uuid as an id",
        "request_id=7f1c2a4e-9b3d-4e5f-8a6b-1c2d3e4f5a6b, trace_id=4bf92f3577b34da6a3ce929d0e0e47",
    ),
    ("git sha", "Fixed in commit 3f9a1c2b7e8d4f6a0b5c9e1d2f3a4b5c6d7e8f90"),
    ("sha256", "sha256: 9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"),
    # AWS's own documentation keys
    ("aws doc example", f"aws_access_key_id = {s.AWS_DOC_EXAMPLE_KEY_ID}"),
    ("aws doc secret", "aws_secret_access_key = wJalrXUtnFEMI/K7MDENG/bPxRfiCY" + "EXAMPLEKEY"),
    # numbers: order ids, tracking numbers, test cards, prices, dates
    ("order id failing luhn", "Order 4539148803436468 shipped"),
    ("order id with unknown prefix", "Order 9234567890123452 shipped"),
    ("payment test card", "Use 4111 1111 1111 1111 in the sandbox"),
    ("stripe test card", "Stripe test card 4242424242424242"),
    ("big decimal", "pi is 3.1415926535897932384"),
    ("oddly grouped digits", "4 5 3 9 1 4 8 8 0 3 4 3 6 4 6 7"),
    ("timestamp", "1700000000123 ms since epoch"),
    ("12 digits failing verhoeff", "Invoice 4918 3726 5018"),
    ("aadhaar-like starting with 1", "Ref 1234 5678 9012"),
    ("invalid iban checksum", "GB82 WEST 1234 5698 7654 33"),
    ("ssn area 000", "000-12-3456"),
    ("ssn area 9xx", "912-34-5678"),
    ("ssn sample", "078-05-1120"),
    ("ssn-like date", "Released 2024-05-1120? no: 2024-05-11"),
    ("version numbers", "Upgraded to 10.4.23 and 2.17.1"),
    ("ipv4", "Listens on 192.168.100.200"),
    ("phone without country code", "Call 98765 43210"),
    ("fictional phone", "(415) 555-0123"),
    ("phone: all same digits", "+1 111 111 1111"),
    # emails on documentation domains
    ("example email", "Write to jane.doe@example.com or ops@kayzen.test"),
    ("pan-like word", "ABCDE1234F is not a PAN holder type"),
    # keyword assignments that aren't secrets
    ("placeholder password", "password = <your-password>"),
    ("templated password", "password: ${DB_PASSWORD}"),
    ("masked password", "password: ********"),
    ("short password", "password=hunter2"),
    ("word value", "secret: TopSecretProject"),
    ("code reference", 'api_key = os.environ["API_KEY"]'),
    ("change-me", "TEAMBRAIN_ADMIN_CLIENT_SECRET=change-me-admin-client"),
    ("low entropy", "password = aaaaaaaa11"),
    ("prose", "The password policy requires 12 characters; the secret: rotation every 90 days."),
    # tokens without their structure
    ("jwt-shaped junk", "eyJhbGciOiJIUzI1.eyJzdWIiOiIxMjM0.notbase64atall"),
    ("not a slack token", "xoxb is the prefix of Slack bot tokens"),
    ("google-ish word", "AIza is how Google API keys start"),
    ("pem without key", "-----BEGIN PUBLIC KEY-----\nMIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEA"),
    ("certificate", "-----BEGIN CERTIFICATE-----\nMIIDdzCCAl+gAwIBAgIEAgAAuTANBgkqhkiG9w0BAQUFADBa"),
]


@pytest.mark.parametrize(("case", "text"), FALSE_POSITIVES)
def test_leaves_alone(case, text):
    assert found(text) == {}, case


def test_values_are_canonical_so_one_card_written_two_ways_counts_once():
    values = found(f"{s.CARD_VISA} and again {s.CARD_VISA_COMPACT}")["credit_card"]
    assert set(values) == {s.CARD_VISA_COMPACT}


def test_every_detector_has_a_valid_name_category_and_severity():
    for d in DETECTORS:
        assert d.category in ("secret", "pii")
        assert d.severity in ("high", "medium", "low")
        assert d.pattern.pattern, d.name


def test_entropy_threshold_is_configurable():
    strict = {d.name: d for d in builtin_detectors(entropy_threshold=4.5)}["secret_assignment"]
    assert list(strict.find(s.PASSWORD_ASSIGNMENT)) == []
    lenient = {d.name: d for d in builtin_detectors(entropy_threshold=2.0)}["secret_assignment"]
    assert list(lenient.find("password = abcabc1212")) == ["abcabc1212"]
    default = {d.name: d for d in builtin_detectors()}["secret_assignment"]
    assert list(default.find("password = abcabc1212")) == []


def test_large_unstructured_input_stays_fast():
    import time

    text = ("0123456789 " * 20_000) + ("a@" * 20_000) + ("-----BEGIN " * 5_000) + ("+1 " * 20_000)
    started = time.perf_counter()
    found(text)
    assert time.perf_counter() - started < 5
