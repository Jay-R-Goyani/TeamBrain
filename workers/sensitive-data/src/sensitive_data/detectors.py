"""Detectors: what counts as a secret or personal data, and how sure we are.

A detector has a type (its name, which is what core stores), a category, a severity, a compiled
pattern and an optional check. The check gets the matched text and returns a canonical form (used
only to count distinct values) or None to reject the match: that's where checksums and plausibility
rules cut false positives. Matched values never leave the scanner.

The set is pluggable: anything with ``name``, ``category``, ``severity`` and ``find(text)`` (yielding
canonical values) is a detector, and :func:`load_detectors` adds detectors from ``module:function``
plugin factories next to the built-in ones (see the README for a Microsoft Presidio adapter).
"""

from __future__ import annotations

import base64
import binascii
import importlib
import json
import re
from collections.abc import Callable, Collection, Iterable, Iterator, Sequence
from dataclasses import dataclass
from typing import Literal, Protocol, runtime_checkable

from . import validators

Category = Literal["secret", "pii"]
Severity = Literal["high", "medium", "low"]

CATEGORIES = ("secret", "pii")
SEVERITIES = ("high", "medium", "low")
NAME = re.compile(r"[a-z][a-z0-9_]{0,63}")

DEFAULT_ENTROPY_THRESHOLD = 3.0


@runtime_checkable
class Detector(Protocol):
    name: str
    category: str
    severity: str

    def find(self, text: str) -> Iterable[str]:
        """Canonical forms of the values found in ``text`` (for counting; never stored or logged)."""
        ...


@dataclass(frozen=True)
class RegexDetector:
    name: str
    category: Category
    severity: Severity
    pattern: re.Pattern[str]
    # canonical value, or None to reject the match
    check: Callable[[str], str | None] | None = None
    # the pattern group holding the value
    group: int = 0
    description: str = ""

    def find(self, text: str) -> Iterator[str]:
        for match in self.pattern.finditer(text):
            raw = match.group(self.group)
            if raw is None:
                continue
            value = self.check(raw) if self.check else raw
            if value:
                yield value


# --- checks ----------------------------------------------------------------------------------


def _not_example(value: str) -> str | None:
    # AWS documents its sample credentials with an EXAMPLE suffix (AKIAIOSFODNN7EXAMPLE,
    # wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY); a generated key never contains the word
    return None if "EXAMPLE" in value.upper() else value


def _jwt(value: str) -> str | None:
    header = value.split(".", 1)[0]
    try:
        decoded = json.loads(base64.urlsafe_b64decode(header + "=" * (-len(header) % 4)))
    except (binascii.Error, ValueError, UnicodeDecodeError):
        return None
    return value if isinstance(decoded, dict) and "alg" in decoded else None


# the payment networks' own test numbers, printed in every integration guide
_TEST_CARDS = frozenset(
    {
        "4111111111111111",
        "4242424242424242",
        "4012888888881881",
        "5555555555554444",
        "5105105105105100",
        "378282246310005",
        "371449635398431",
        "6011111111111117",
        "3530111333300000",
    }
)

# issuer prefixes of the major networks (Visa, Mastercard, Amex, Discover, Diners, JCB, RuPay, Maestro)
_CARD_PREFIX = re.compile(r"4|5[1-5]|2[2-7]|3[47]|3[068]|35|6011|64[4-9]|65|60|8[12]|50|5[6-8]|6[37]")


def _card(value: str) -> str | None:
    separators = set(re.findall(r"[ -]", value))
    if len(separators) > 1:
        return None
    groups = re.split(r"[ -]", value)
    # card numbers are written in blocks of 4-6 ("4539 1488 0343 6467", Amex "3714 496353 98431")
    if len(groups) > 1 and any(len(g) < 4 for g in groups[:-1]):
        return None
    digits = "".join(groups)
    if not 13 <= len(digits) <= 19 or not _CARD_PREFIX.match(digits) or len(set(digits)) < 3:
        return None
    if digits in _TEST_CARDS or not validators.luhn(digits):
        return None
    return digits


def _aadhaar(value: str) -> str | None:
    digits = re.sub(r"[ -]", "", value)
    return digits if validators.verhoeff(digits) and len(set(digits)) > 2 else None


def _ssn(value: str) -> str | None:
    area, group, serial = re.split(r"[- ]", value)
    return f"{area}{group}{serial}" if validators.us_ssn(area, group, serial) else None


# reserved for documentation and tests (RFC 2606, RFC 6761)
_EXAMPLE_DOMAIN = re.compile(r"(?:^|\.)(?:example\.(?:com|net|org)|example|test|invalid|localhost)$", re.I)


def _email(value: str) -> str | None:
    local, _, domain = value.rpartition("@")
    if len(local) > 64 or _EXAMPLE_DOMAIN.search(domain):
        return None
    return value.lower()


def _phone(value: str) -> str | None:
    digits = re.sub(r"\D", "", value)
    if not 9 <= len(digits) <= 15 or len(set(digits)) < 3:
        return None
    if re.search(r"[ .\-()]{2,}", value.replace(") ", ")")):
        return None
    # 555-0100..0199 is set aside for fiction in North America
    if len(digits) == 11 and digits[0] == "1" and digits[4:7] == "555" and digits[7:9] == "01":
        return None
    return digits


def _us_phone(value: str) -> str | None:
    digits = re.sub(r"\D", "", value)
    # area code and exchange can't start with 0 or 1; 555-01xx is fictional
    if digits[0] in "01" or digits[3] in "01" or (digits[3:6] == "555" and digits[6:8] == "01"):
        return None
    return "1" + digits


_PLACEHOLDER = re.compile(
    r"""^(?:
        \$\{.*\}|\$[A-Z_]+|\{\{.*\}\}|<.*>|%\(.*\)s|\*+|x+|\.+|-+   # templates, masks
      | [A-Za-z_][\w.]*[(\[].*                                     # code: os.environ["X"], getenv(..)
    )$""",
    re.X | re.I,
)
_PLACEHOLDER_WORDS = re.compile(
    r"example|change-?me|changeit|placeholder|dummy|redacted|your[_-]|xxxx|\*\*\*|sample|secret[_-]?here",
    re.I,
)


def _secret_value(threshold: float) -> Callable[[str], str | None]:
    def check(value: str) -> str | None:
        value = value.strip("\"'`")
        if len(value) < 8 or _PLACEHOLDER.match(value) or _PLACEHOLDER_WORDS.search(value):
            return None
        # a word ("TopSecretProject", "required") isn't a credential; real ones have digits or symbols
        if value.isalpha():
            return None
        return value if validators.shannon_entropy(value) >= threshold else None

    return check


# --- the built-in set ------------------------------------------------------------------------


def builtin_detectors(entropy_threshold: float = DEFAULT_ENTROPY_THRESHOLD) -> tuple[RegexDetector, ...]:
    return (
        # --- secrets: credentials someone can use as they are ---------------------------------
        RegexDetector(
            "private_key",
            "secret",
            "high",
            # header, optional PEM headers (Proc-Type, ...), then the start of the key body; a header at the
            # very end of a passage counts too (long keys are split across passages)
            re.compile(
                r"-----BEGIN (?:[A-Z0-9]+ ){0,3}PRIVATE KEY(?: BLOCK)?-----"
                r"(?:\s+(?:[A-Za-z-]+: [^\n]*\s+)*([A-Za-z0-9+/=]{20,})|\s*\Z)"
            ),
            check=None,
            group=0,
            description="PEM / OpenSSH / PGP private key block",
        ),
        RegexDetector(
            "aws_access_key_id",
            "secret",
            "high",
            re.compile(r"(?<![A-Z0-9])((?:AKIA|ASIA|ABIA|ACCA)[A-Z2-7]{16})(?![A-Za-z0-9])"),
            check=_not_example,
            group=1,
            description="AWS access key id (AKIA... long-term, ASIA... temporary)",
        ),
        RegexDetector(
            "aws_secret_access_key",
            "secret",
            "high",
            re.compile(
                r"(?i)aws.{0,20}?secret.{0,20}?[\"']?\s*[:=]\s*[\"']?(?-i:([A-Za-z0-9/+]{40}))(?![A-Za-z0-9/+=])"
            ),
            check=_not_example,
            group=1,
            description="AWS secret access key next to its name",
        ),
        RegexDetector(
            "github_token",
            "secret",
            "high",
            re.compile(
                r"(?<![A-Za-z0-9_])(gh[pousr]_[A-Za-z0-9]{36,251}|github_pat_[A-Za-z0-9_]{82})(?![A-Za-z0-9_])"
            ),
            group=1,
            description="GitHub personal access, OAuth, app and refresh tokens",
        ),
        RegexDetector(
            "slack_token",
            "secret",
            "high",
            re.compile(r"(?<![A-Za-z0-9-])(xox[abposr]-(?:\d+-)+[A-Za-z0-9-]{8,})(?![A-Za-z0-9-])"),
            group=1,
            description="Slack bot, user, app and refresh tokens",
        ),
        RegexDetector(
            "slack_webhook_url",
            "secret",
            "medium",
            re.compile(r"https://hooks\.slack\.com/services/T[A-Z0-9]{6,}/B[A-Z0-9]{6,}/[A-Za-z0-9]{20,}"),
            description="Slack incoming webhook (anyone with it can post to the channel)",
        ),
        RegexDetector(
            "google_api_key",
            "secret",
            "high",
            re.compile(r"(?<![A-Za-z0-9_-])(AIza[0-9A-Za-z_-]{35})(?![A-Za-z0-9_-])"),
            group=1,
            description="Google Cloud / Maps / Firebase API key",
        ),
        RegexDetector(
            "jwt",
            "secret",
            "medium",
            re.compile(r"(?<![A-Za-z0-9_-])(eyJ[A-Za-z0-9_-]{8,}\.eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{16,})"),
            check=_jwt,
            group=1,
            description="JSON Web Token (often short-lived, but a bearer credential while valid)",
        ),
        RegexDetector(
            "secret_assignment",
            "secret",
            "medium",
            re.compile(
                r"(?i)(?<![A-Za-z0-9])(?:password|passwd|pwd|passphrase|secret|api[_-]?key|access[_-]?key|"
                r"access[_-]?token|auth[_-]?token|client[_-]?secret|secret[_-]?key|private[_-]?key)"
                r"[\"']?\s*(?:=>|=|:)\s*([\"'`]?[^\s\"'`,;]{8,128}[\"'`]?)"
            ),
            check=_secret_value(entropy_threshold),
            group=1,
            description="password=, api_key: ... with a random-looking value (entropy threshold)",
        ),
        # --- personal data: validated numbers and strong formats only ---------------------------
        RegexDetector(
            "credit_card",
            "pii",
            "high",
            re.compile(r"(?<![\d.-])(\d(?:[ -]?\d){12,18})(?![\d-]|\.\d)"),
            check=_card,
            group=1,
            description="Payment card number (known issuer prefix, Luhn check)",
        ),
        RegexDetector(
            "iban",
            "pii",
            "medium",
            re.compile(
                r"(?<![A-Za-z0-9])([A-Z]{2}\d{2}(?: ?[A-Z0-9]{4}){2,7}(?: ?[A-Z0-9]{1,4})?)(?![A-Za-z0-9])"
            ),
            check=validators.iban,
            group=1,
            description="International bank account number (country length, mod-97 check)",
        ),
        RegexDetector(
            "aadhaar",
            "pii",
            "high",
            # not part of a longer digit group run (a card number has 12-digit stretches too)
            re.compile(r"(?<![\d-])(?<!\d[ -])([2-9]\d{3}([ -]?)\d{4}\2\d{4})(?![\d-]|[ -]\d)"),
            check=_aadhaar,
            group=1,
            description="Indian Aadhaar number (12 digits, Verhoeff check digit)",
        ),
        RegexDetector(
            "indian_pan",
            "pii",
            "medium",
            # the 4th letter is the holder type: person, company, HUF, firm, AOP, trust, BOI, local
            # authority, artificial juridical person, government
            re.compile(r"(?<![A-Za-z0-9])([A-Z]{3}[PCHFATBLJG][A-Z]\d{4}[A-Z])(?![A-Za-z0-9])"),
            group=1,
            description="Indian Permanent Account Number (income tax)",
        ),
        RegexDetector(
            "us_ssn",
            "pii",
            "high",
            re.compile(r"(?<![\d-])(\d{3}-\d{2}-\d{4})(?![\d-])"),
            check=_ssn,
            group=1,
            description="US Social Security number (dashed, SSA range rules)",
        ),
        RegexDetector(
            "email",
            "pii",
            "low",
            re.compile(
                r"(?<![\w.%+-])([A-Za-z0-9][A-Za-z0-9._%+-]{0,63}@(?:[A-Za-z0-9-]{1,63}\.)+[A-Za-z]{2,24})(?![\w-])"
            ),
            check=_email,
            group=1,
            description="Email address (documentation domains ignored)",
        ),
        RegexDetector(
            "phone",
            "pii",
            "low",
            re.compile(r"(?<![\w+])(\+[1-9]\d{0,2}(?:[ .-]?\(\d{1,4}\))?(?:[ .-]?\d{2,5}){2,5})(?![\w])"),
            check=_phone,
            group=1,
            description="Phone number in international format (+country code)",
        ),
        RegexDetector(
            "phone",
            "pii",
            "low",
            re.compile(r"(?<![\w(])(\(\d{3}\) ?\d{3}-\d{4})(?![\w])"),
            check=_us_phone,
            group=1,
            description="Phone number in North American format: (415) 555-2671",
        ),
    )


class DetectorConfigError(ValueError):
    pass


def load_detectors(
    enabled: Collection[str] = (),
    plugins: Sequence[str] = (),
    entropy_threshold: float = DEFAULT_ENTROPY_THRESHOLD,
) -> tuple[Detector, ...]:
    """The built-in detectors (only those named in ``enabled``, if any) plus those of each plugin.

    A plugin is ``package.module:factory``; the factory takes no arguments and returns detectors.
    Several detectors may share a name (both phone formats are "phone"); they count together.
    """
    builtin = builtin_detectors(entropy_threshold)
    names = {d.name for d in builtin}
    unknown = set(enabled) - names
    if unknown:
        raise DetectorConfigError(f"unknown detectors: {', '.join(sorted(unknown))}")
    chosen: list[Detector] = [d for d in builtin if not enabled or d.name in enabled]
    for spec in plugins:
        module_name, _, attr = spec.partition(":")
        if not module_name or not attr:
            raise DetectorConfigError(f"plugin '{spec}' must look like package.module:factory")
        try:
            factory = getattr(importlib.import_module(module_name), attr)
        except (ImportError, AttributeError) as e:
            raise DetectorConfigError(f"can't load plugin '{spec}': {type(e).__name__}") from None
        chosen.extend(factory())
    for d in chosen:
        if not isinstance(d, Detector):
            raise DetectorConfigError(f"{d!r} is not a detector (name, category, severity, find)")
        if not NAME.fullmatch(d.name) or d.category not in CATEGORIES or d.severity not in SEVERITIES:
            raise DetectorConfigError(f"detector '{d.name}': bad name, category or severity")
    severities = {}
    for d in chosen:
        if severities.setdefault(d.name, (d.category, d.severity)) != (d.category, d.severity):
            raise DetectorConfigError(f"detectors named '{d.name}' disagree on category or severity")
    return tuple(chosen)
