"""Fake secrets and personal data for the tests.

Every value is made up. The secret-shaped ones are assembled at runtime from pieces, so this file
never contains a string that a secret scanner (gitleaks in CI, a forge's push protection) would
mistake for a real credential.
"""

import base64
import json


def _b64url(obj: dict) -> str:
    return base64.urlsafe_b64encode(json.dumps(obj).encode()).decode().rstrip("=")


# --- secrets ---------------------------------------------------------------------------------

AWS_ACCESS_KEY_ID = "AK" + "IA" + "Z4XQ7J2LMN3PQRS5"
AWS_TEMP_ACCESS_KEY_ID = "AS" + "IA" + "Q2W3E4R5T6Y7U2I3"
# AWS's own documentation sample: deliberately not reported (see the README)
AWS_DOC_EXAMPLE_KEY_ID = "AK" + "IA" + "IOSFODNN7" + "EXAMPLE"
AWS_SECRET_ACCESS_KEY = "k3Jq9" + "Vw2Lr8Tz/" + "Xp5Nb7Hc1Md4Fg6Sa0Ye+Ru2Wo"
GITHUB_TOKEN = "gh" + "p_" + "R8kT2mV9xQ4wL7nB3cZ6pH1jF5sD0aG8eY2u"
GITHUB_FINE_GRAINED = "github" + "_pat_" + "11ABCDEFG0" + "x" * 20 + "_" + "Yz9" * 17
SLACK_TOKEN = "xo" + "xb-" + "2849173650183-4920183746512-" + "Qm7Zr2Lk9Tx4Vb8Nc3Hw6Pj1"
SLACK_WEBHOOK = "https://hooks.slack" + ".com/services/T024BE7LD/B08M4QJ9RTZ/" + "f3Kd8Lq2Wz7Xn5Rb9Vt1Hy6M"
GOOGLE_API_KEY = "AI" + "za" + "SyB7k2Lm9Qx4Rt8Vw1Zn5Hc3Jp6Df0Ga2Es"
JWT = (
    _b64url({"alg": "HS256", "typ": "JWT"})
    + "."
    + _b64url({"sub": "1234567890", "name": "Test User", "iat": 1700000000})
    + "."
    + "Sfl" + "KxwRJSMeKKF2QT4fwpMeJf36POk6yJV_adQssw5c"
)  # fmt: skip
PRIVATE_KEY = (
    "-----BEGIN " + "RSA PRIVATE KEY-----\n"
    "MIIEowIBAAKCAQEA0Z3VS5JJcds3xfn/ygWyF8PbnGy0AHB7MhgHcTz6sE2I2yPB\n"
    "aFDrBz9vFqU4yQ4N8pAqP0Oe7l1M5t3rV0mK3cS7G2xH9bN4qW8yZ1cR6dT2fV5j\n"
    "-----END " + "RSA PRIVATE KEY-----"
)
OPENSSH_KEY_HEADER_ONLY = "Paste the deploy key:\n-----BEGIN " + "OPENSSH PRIVATE KEY-----"
PASSWORD_ASSIGNMENT = "db_password = " + "'Tq7#mZ2v!Lp9xK'"
API_KEY_ASSIGNMENT = "API_KEY: " + "c9f1e7a2b84d4f0e9a6b3d5c7e1f2a90"

# --- personal data ---------------------------------------------------------------------------

CARD_VISA = "4539 1488 0343 6467"
CARD_VISA_COMPACT = "4539148803436467"
CARD_MASTERCARD = "5234-5678-9012-3453"
CARD_AMEX = "3714 496353 98423"
IBAN_GB = "GB82 WEST 1234 5698 7654 32"
IBAN_DE = "DE89370400440532013000"
SSN = "536-22-1947"
PAN = "ABCPE" + "1234F"
EMAIL = "priya.sharma@kayzen.tech"
PHONE_INTL = "+91 98765 43210"
PHONE_US = "(415) 867-5309"


# Aadhaar numbers end with a Verhoeff check digit. Generated here with the textbook algorithm (the
# validator under test only verifies), and checked against the textbook example: 236 -> 2363.
_D = (
    (0, 1, 2, 3, 4, 5, 6, 7, 8, 9), (1, 2, 3, 4, 0, 6, 7, 8, 9, 5), (2, 3, 4, 0, 1, 7, 8, 9, 5, 6),
    (3, 4, 0, 1, 2, 8, 9, 5, 6, 7), (4, 0, 1, 2, 3, 9, 5, 6, 7, 8), (5, 9, 8, 7, 6, 0, 4, 3, 2, 1),
    (6, 5, 9, 8, 7, 1, 0, 4, 3, 2), (7, 6, 5, 9, 8, 2, 1, 0, 4, 3), (8, 7, 6, 5, 9, 3, 2, 1, 0, 4),
    (9, 8, 7, 6, 5, 4, 3, 2, 1, 0),
)  # fmt: skip
_P = (
    (0, 1, 2, 3, 4, 5, 6, 7, 8, 9), (1, 5, 7, 6, 2, 8, 3, 0, 9, 4), (5, 8, 0, 3, 7, 9, 6, 1, 4, 2),
    (8, 9, 1, 6, 0, 4, 3, 5, 2, 7), (9, 4, 5, 3, 1, 2, 6, 8, 7, 0), (4, 2, 8, 6, 5, 7, 3, 9, 0, 1),
    (2, 7, 9, 3, 8, 0, 6, 4, 1, 5), (7, 0, 4, 6, 9, 1, 3, 2, 5, 8),
)  # fmt: skip
_INV = (0, 4, 3, 2, 1, 5, 6, 7, 8, 9)


def verhoeff_digit(number: str) -> str:
    c = 0
    for i, ch in enumerate(reversed(number)):
        c = _D[c][_P[(i + 1) % 8][int(ch)]]
    return str(_INV[c])


assert verhoeff_digit("236") == "3"


def aadhaar(first11: str, sep: str = " ") -> str:
    digits = first11 + verhoeff_digit(first11)
    return sep.join((digits[:4], digits[4:8], digits[8:]))


AADHAAR = aadhaar("49183726501")
