"""Runs the detectors over a document's indexed passages and sums up what they found.

The result is what core stores: per finding type, how many distinct values, in which passages, and
whether the title has one. Matched values exist only inside :meth:`Scanner.scan` (as digests, for
counting) and are gone when it returns.
"""

from __future__ import annotations

import hashlib
from collections.abc import Iterable, Sequence
from dataclasses import dataclass, field

from .detectors import SEVERITIES, Detector

# core keeps the first 20 passage numbers of a finding
MAX_PASSAGES = 20


@dataclass(frozen=True)
class Passage:
    ordinal: int
    heading: str | None
    content: str


@dataclass(frozen=True)
class Finding:
    type: str
    category: str
    severity: str
    # distinct values: passages overlap, so the same value seen twice may be one occurrence
    count: int
    passages: tuple[int, ...]
    in_title: bool

    def to_json(self) -> dict:
        return {
            "type": self.type,
            "category": self.category,
            "severity": self.severity,
            "count": self.count,
            "passages": list(self.passages),
            "inTitle": self.in_title,
        }


@dataclass
class _Tally:
    category: str
    severity: str
    digests: set[bytes] = field(default_factory=set)
    passages: set[int] = field(default_factory=set)
    in_title: bool = False


class Scanner:
    def __init__(self, detectors: Sequence[Detector]):
        self.detectors = tuple(detectors)

    def scan(self, title: str | None, passages: Iterable[Passage]) -> list[Finding]:
        """Findings, most severe first. A passage's heading is scanned with its text."""
        tallies: dict[str, _Tally] = {}

        def record(detector: Detector, text: str, ordinal: int | None) -> None:
            for value in detector.find(text):
                tally = tallies.setdefault(detector.name, _Tally(detector.category, detector.severity))
                # a digest, not the value: enough to count distinct values
                tally.digests.add(hashlib.sha256(value.encode()).digest())
                if ordinal is None:
                    tally.in_title = True
                else:
                    tally.passages.add(ordinal)

        for detector in self.detectors:
            if title:
                record(detector, title, None)
        for passage in passages:
            text = passage.content if not passage.heading else passage.heading + "\n" + passage.content
            for detector in self.detectors:
                record(detector, text, passage.ordinal)

        findings = [
            Finding(
                name,
                t.category,
                t.severity,
                len(t.digests),
                tuple(sorted(t.passages)[:MAX_PASSAGES]),
                t.in_title,
            )
            for name, t in tallies.items()
        ]
        return sorted(findings, key=lambda f: (SEVERITIES.index(f.severity), -f.count, f.type))
