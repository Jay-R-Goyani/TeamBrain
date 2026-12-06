"""The consumer loop against a fake Kafka and a mocked core."""

import json
import logging

import httpx
import pytest
import samples as s
from conftest import (
    TENANT,
    TOPIC,
    doc_id,
    event,
    not_indexed,
    report_route,
    stored,
    text_response,
    text_route,
)

from sensitive_data import SCANNER
from sensitive_data.config import RetrySettings
from sensitive_data.consumer import ChangeEvent
from sensitive_data.core_api import FatalError
from sensitive_data.logs import JsonFormatter


def payload(route, call: int = -1) -> dict:
    return json.loads(route.calls[call].request.content)


def test_scans_reports_and_then_commits(processor, kafka, core):
    doc = doc_id()
    kafka.send(event(doc, version=5))
    text = text_route(core, doc).mock(
        return_value=text_response(7, [f"key {s.AWS_ACCESS_KEY_ID}", f"card {s.CARD_VISA}"])
    )
    report = report_route(core, doc).mock(return_value=stored())

    processor.step()

    assert text.calls.last.request.url.params["tenantId"] == TENANT
    assert text.calls.last.request.url.params["version"] == "5"
    assert text.calls.last.request.headers["Authorization"] == "Bearer t-1"
    body = payload(report)
    # the version of the text that was scanned, which may be newer than the event's
    assert (body["tenantId"], body["sourceVersion"], body["scanner"]) == (TENANT, 7, SCANNER)
    assert [(f["type"], f["count"], f["passages"]) for f in body["findings"]] == [
        ("aws_access_key_id", 1, [0]),
        ("credit_card", 1, [1]),
    ]
    assert kafka.commits == [{(TOPIC, 0): 1}]


def test_a_clean_document_is_reported_too(processor, kafka, core):
    doc = doc_id()
    kafka.send(event(doc))
    text_route(core, doc).mock(return_value=text_response(1, ["Nothing sensitive."]))
    report = report_route(core, doc).mock(return_value=stored())
    processor.step()
    assert payload(report)["findings"] == []
    assert kafka.committed() == 1


def test_waits_for_indexing_without_holding_up_the_partition(processor, kafka, core, clock):
    waiting, ready = doc_id(), doc_id()
    kafka.send(event(waiting))
    kafka.send(event(ready))
    text_route(core, waiting).mock(side_effect=[not_indexed(), text_response(1, ["fine"])])
    text_route(core, ready).mock(return_value=text_response(1, ["fine"]))
    report_waiting = report_route(core, waiting).mock(return_value=stored())
    report_ready = report_route(core, ready).mock(return_value=stored())

    processor.step()  # 409: waits
    processor.step()  # the next document goes ahead
    assert report_ready.called and not report_waiting.called
    # ...but the committed position can't pass the document that is still waiting
    assert kafka.commits == []

    clock.advance(9)
    processor.step()
    assert not report_waiting.called  # Retry-After: 10
    clock.advance(1)
    processor.step()
    assert report_waiting.called
    assert kafka.committed() == 2


def test_backoff_grows_and_is_capped(processor, kafka, core, clock, retry):
    doc = doc_id()
    kafka.send(event(doc))
    text = text_route(core, doc).mock(return_value=httpx.Response(409))
    processor.step()
    due = []
    for _ in range(6):
        job = processor.waiting[(TENANT, doc)]
        due.append(job.due - clock.now)
        clock.advance(job.due - clock.now)
        processor.step()
    assert due == [5, 10, 20, 40, 60, 60]
    assert text.call_count == 7


def test_a_failed_report_is_not_committed_until_it_succeeds(processor, kafka, core, clock):
    doc = doc_id()
    kafka.send(event(doc))
    text_route(core, doc).mock(return_value=text_response(1, [s.EMAIL]))
    report = report_route(core, doc).mock(side_effect=[httpx.Response(503), stored()])
    processor.step()
    assert report.call_count == 1 and kafka.commits == []
    clock.advance(5)
    processor.step()
    assert report.call_count == 2
    assert kafka.committed() == 1


def test_core_unreachable_is_retried_without_giving_up(processor, kafka, core, clock):
    doc = doc_id()
    kafka.send(event(doc))
    text = text_route(core, doc).mock(side_effect=httpx.ConnectError("refused"))
    processor.step()
    for _ in range(100):  # far beyond the not-indexed limit
        clock.advance(60)
        processor.step()
    assert (TENANT, doc) in processor.waiting and kafka.commits == []
    text.mock(side_effect=None, return_value=text_response(1, ["ok"]))
    report_route(core, doc).mock(return_value=stored())
    clock.advance(60)
    processor.step()
    assert kafka.committed() == 1


def test_a_stale_report_is_acknowledged(processor, kafka, core):
    doc = doc_id()
    kafka.send(event(doc, version=3))
    text_route(core, doc).mock(return_value=text_response(3, ["ok"]))
    report_route(core, doc).mock(return_value=httpx.Response(200, json={"outcome": "stale"}))
    processor.step()
    assert kafka.committed() == 1


def test_gives_up_on_a_document_that_never_gets_indexed(processor, kafka, core, clock, caplog):
    doc = doc_id()
    kafka.send(event(doc))
    text = text_route(core, doc).mock(return_value=httpx.Response(409))
    processor.step()
    while kafka.committed() is None:
        clock.advance(60)
        processor.step()
        assert text.call_count < 50
    assert (TENANT, doc) not in processor.waiting
    assert "gave up waiting for indexing" in caplog.text


@pytest.mark.parametrize(("status", "reason"), [(404, "gone"), (422, "no_text")])
def test_nothing_to_scan(processor, kafka, core, status, reason, caplog):
    doc = doc_id()
    kafka.send(event(doc))
    text_route(core, doc).mock(return_value=httpx.Response(status))
    report = report_route(core, doc)
    caplog.set_level(logging.INFO)
    processor.step()
    assert not report.called
    assert kafka.committed() == 1
    assert [r.fields["reason"] for r in caplog.records if r.getMessage() == "nothing to scan"] == [reason]


def test_permission_changes_need_no_scan(processor, kafka, core):
    doc = doc_id()
    kafka.send(event(doc, change="PERMISSIONS"))
    text = text_route(core, doc)
    processor.step()
    assert not text.called
    assert kafka.committed() == 1


def test_a_deletion_cancels_a_waiting_scan(processor, kafka, core, clock):
    doc = doc_id()
    kafka.send(event(doc, version=1))
    kafka.send(event(doc, version=2, change="DELETED"))
    text = text_route(core, doc).mock(return_value=not_indexed())
    processor.step()
    processor.step()
    assert processor.waiting == {}
    assert kafka.committed() == 2
    clock.advance(600)
    processor.step()
    assert text.call_count == 1


def test_a_newer_change_replaces_a_waiting_one(processor, kafka, core):
    doc = doc_id()
    kafka.send(event(doc, version=1))
    kafka.send(event(doc, version=2, change="UPDATED"))
    text = text_route(core, doc).mock(side_effect=[not_indexed(), text_response(2, ["ok"])])
    report = report_route(core, doc).mock(return_value=stored())
    processor.step()
    processor.step()
    assert [c.request.url.params["version"] for c in text.calls] == ["1", "2"]
    assert payload(report)["sourceVersion"] == 2
    assert processor.waiting == {}
    assert kafka.committed() == 2


def test_messages_that_arent_events_are_skipped(processor, kafka, core, caplog):
    kafka.send(b"not json")
    kafka.send({"tenantId": "not-a-uuid", "documentId": doc_id(), "sourceVersion": 1, "change": "CREATED"})
    kafka.send(event(doc_id(), change="RENAMED"))
    for _ in range(3):
        processor.step()
    assert kafka.committed() == 3
    assert caplog.text.count("isn't a DocumentChanged event") == 3


def test_partitions_commit_independently(processor, kafka, core):
    a, b = doc_id(), doc_id()
    kafka.send(event(a), partition=0)
    kafka.send(event(b), partition=2)
    text_route(core, a).mock(return_value=not_indexed())
    text_route(core, b).mock(return_value=text_response(1, ["ok"]))
    report_route(core, b).mock(return_value=stored())
    processor.step()
    processor.step()
    assert kafka.committed(2) == 1
    assert kafka.committed(0) is None


def test_too_many_waiting_documents_pause_fetching(kafka, core, clock):
    from conftest import API, TOKEN_URL

    from sensitive_data.consumer import Processor
    from sensitive_data.core_api import CoreApi, TokenSource
    from sensitive_data.detectors import builtin_detectors
    from sensitive_data.scanner import Scanner

    http = httpx.Client()
    tokens = TokenSource(http, TOKEN_URL, "teambrain-worker", "secret", clock=clock)
    retry = RetrySettings(initial_seconds=5, max_seconds=60, not_indexed_max_wait_seconds=600, max_pending=2)
    processor = Processor(kafka, CoreApi(http, API, tokens), Scanner(builtin_detectors()), retry, clock=clock)
    docs = [doc_id() for _ in range(3)]
    for d in docs:
        kafka.send(event(d))
        text_route(core, d).mock(side_effect=[not_indexed(), text_response(1, ["ok"])])
        report_route(core, d).mock(return_value=stored())

    processor.step()
    processor.step()
    assert processor.paused and kafka.paused == set(kafka.partitions)
    processor.step()  # paused: the third document isn't fetched
    assert len(kafka.queue) == 1

    clock.advance(10)
    processor.step()  # the waiting ones finish, fetching resumes
    assert not processor.paused and kafka.paused == set()
    processor.step()
    clock.advance(10)
    processor.step()
    assert kafka.committed() == 3
    http.close()


def test_rebalance_commits_finished_work_and_hands_over_waiting_documents(processor, kafka, core):
    done, waiting = doc_id(), doc_id()
    kafka.send(event(done))
    kafka.send(event(waiting))
    text_route(core, done).mock(return_value=text_response(1, ["ok"]))
    report_route(core, done).mock(return_value=stored())
    text_route(core, waiting).mock(return_value=not_indexed())
    processor.step()
    kafka.commits.clear()
    processor.step()
    processor.on_revoke([(TOPIC, 0)])
    # the waiting document's offset stays uncommitted: its next owner reads it again
    assert kafka.commits == [] and processor.waiting == {}
    assert kafka.committed() is None


def test_refused_credentials_stop_the_worker_without_committing(processor, kafka, core):
    doc = doc_id()
    kafka.send(event(doc))
    text_route(core, doc).mock(return_value=httpx.Response(403))
    with pytest.raises(FatalError):
        processor.step()
    processor.shutdown()
    assert kafka.commits == []


def test_an_expired_token_is_renewed_once(processor, kafka, core):
    doc = doc_id()
    kafka.send(event(doc))
    token = core.routes[0]
    token.mock(
        side_effect=[
            httpx.Response(200, json={"access_token": "t-1", "expires_in": 300}),
            httpx.Response(200, json={"access_token": "t-2", "expires_in": 300}),
        ]
    )
    text = text_route(core, doc).mock(side_effect=[httpx.Response(401), text_response(1, ["ok"])])
    report_route(core, doc).mock(return_value=stored())
    processor.step()
    assert [c.request.headers["Authorization"] for c in text.calls] == ["Bearer t-1", "Bearer t-2"]
    assert kafka.committed() == 1


def test_no_matched_value_reaches_the_logs_or_the_report(processor, kafka, core, caplog):
    values = [
        s.AWS_ACCESS_KEY_ID,
        s.AWS_SECRET_ACCESS_KEY,
        s.GITHUB_TOKEN,
        s.SLACK_TOKEN,
        s.SLACK_WEBHOOK,
        s.GOOGLE_API_KEY,
        s.JWT,
        s.PRIVATE_KEY.splitlines()[1],
        "Tq7#mZ2v!Lp9xK",
        s.CARD_VISA,
        s.CARD_VISA_COMPACT,
        s.IBAN_GB,
        s.IBAN_DE,
        s.AADHAAR,
        s.PAN,
        s.SSN,
        s.EMAIL,
        s.PHONE_INTL,
        s.PHONE_US,
    ]
    passages = [
        f"aws_access_key_id = {s.AWS_ACCESS_KEY_ID}\naws_secret_access_key = {s.AWS_SECRET_ACCESS_KEY}",
        f"{s.GITHUB_TOKEN} {s.SLACK_TOKEN} {s.SLACK_WEBHOOK} {s.GOOGLE_API_KEY} Bearer {s.JWT}",
        f"{s.PRIVATE_KEY}\n{s.PASSWORD_ASSIGNMENT}",
        f"Card {s.CARD_VISA}, IBAN {s.IBAN_GB} or {s.IBAN_DE}, Aadhaar {s.AADHAAR}, PAN {s.PAN}, SSN {s.SSN}",
        f"Reach me at {s.EMAIL}, {s.PHONE_INTL} or {s.PHONE_US}.",
    ]
    doc = doc_id()
    kafka.send(event(doc))
    text_route(core, doc).mock(return_value=text_response(1, passages, title=f"Card {s.CARD_VISA_COMPACT}"))
    report = report_route(core, doc).mock(return_value=stored())
    caplog.set_level(logging.DEBUG)

    processor.step()

    body = report.calls.last.request.content.decode()
    findings = {f["type"] for f in json.loads(body)["findings"]}
    assert findings >= {
        "aws_access_key_id",
        "aws_secret_access_key",
        "github_token",
        "slack_token",
        "slack_webhook_url",
        "google_api_key",
        "jwt",
        "private_key",
        "secret_assignment",
        "credit_card",
        "iban",
        "aadhaar",
        "indian_pan",
        "us_ssn",
        "email",
        "phone",
    }
    formatted = "\n".join(JsonFormatter().format(r) for r in caplog.records)
    assert '"msg": "scanned"' in formatted
    for value in values:
        for haystack in (body, formatted, caplog.text):
            assert value not in haystack
            assert value.replace(" ", "") not in haystack


def test_change_events_parse_what_core_publishes():
    doc = doc_id()
    parsed = ChangeEvent.parse(json.dumps(event(doc, version=4, change="UPDATED")).encode())
    assert (parsed.tenant_id, parsed.document_id, parsed.version, parsed.change) == (
        TENANT,
        doc,
        4,
        "UPDATED",
    )
    for bad in (b"", b"[]", b"{}", json.dumps({**event(doc), "sourceVersion": -1}).encode()):
        with pytest.raises(ValueError):
            ChangeEvent.parse(bad)
