import pytest

from sensitive_data import validators


@pytest.mark.parametrize("digits", ["4539148803436467", "5234567890123453", "371449635398423", "79927398713"])
def test_luhn_accepts_valid_numbers(digits):
    assert validators.luhn(digits)


@pytest.mark.parametrize(
    "digits", ["4539148803436468", "1234567812345678", "79927398710", "", "4539a48803436467"]
)
def test_luhn_rejects_invalid_numbers(digits):
    assert not validators.luhn(digits)


def test_iban_checks_country_length_and_mod97():
    assert validators.iban("GB82 WEST 1234 5698 7654 32") == "GB82WEST12345698765432"
    assert validators.iban("DE89370400440532013000") == "DE89370400440532013000"
    # one digit off
    assert validators.iban("GB82 WEST 1234 5698 7654 33") is None
    # unknown country, too short for its country
    assert validators.iban("ZZ82 WEST 1234 5698 7654 32") is None
    assert validators.iban("DE89 3704 0044 0532") is None
    # a match that ran on into the next word is cut to the country's length
    assert validators.iban("DE89 3704 0044 0532 0130 00AB") == "DE89370400440532013000"


def test_verhoeff_textbook_example():
    assert validators.verhoeff("2363")
    assert not validators.verhoeff("2364")
    assert not validators.verhoeff("23x3")


@pytest.mark.parametrize(
    ("area", "group", "serial", "valid"),
    [
        ("536", "22", "1947", True),
        ("000", "22", "1947", False),
        ("666", "22", "1947", False),
        ("912", "22", "1947", False),
        ("536", "00", "1947", False),
        ("536", "22", "0000", False),
        ("078", "05", "1120", False),
        ("123", "45", "6789", False),
    ],
)
def test_us_ssn_range_rules(area, group, serial, valid):
    assert validators.us_ssn(area, group, serial) is valid


def test_shannon_entropy():
    assert validators.shannon_entropy("") == 0
    assert validators.shannon_entropy("aaaaaaaa") == 0
    assert validators.shannon_entropy("abcdefgh") == pytest.approx(3.0)
    assert validators.shannon_entropy("c9f1e7a2b84d4f0e9a6b3d5c7e1f2a90") > 3.5
