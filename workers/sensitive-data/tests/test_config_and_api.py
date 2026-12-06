import httpx
import pytest
import respx
from conftest import API, TOKEN_URL, FakeClock

from sensitive_data.config import ConfigError, Settings
from sensitive_data.core_api import CoreApi, FatalError, TextStatus, TokenSource, TransientError

# --- settings --------------------------------------------------------------------------------


def test_defaults_match_the_local_stack():
    settings = Settings.from_env({"TEAMBRAIN_WORKER_CLIENT_SECRET": "x"})
    assert settings.bootstrap_servers == "localhost:19092"
    assert settings.topic == "connector.changes" and settings.group_id == "sensitive-data"
    assert settings.api_url == "http://127.0.0.1:8080"
    assert settings.token_url == "http://localhost:18080/realms/teambrain/protocol/openid-connect/token"
    assert settings.client_id == "teambrain-worker"
    assert settings.detectors == () and settings.retry.max_pending == 500


def test_the_env_file_fills_in_what_the_environment_lacks(tmp_path):
    env_file = tmp_path / ".env"
    env_file.write_text(
        "# comment\nTEAMBRAIN_WORKER_CLIENT_SECRET=from-file\nKAFKA_HOST_PORT=29092\n"
        'KEYCLOAK_HOST_PORT="28080"\nSENSITIVE_DETECTORS=email, phone\n'
    )
    settings = Settings.from_env({"TEAMBRAIN_ENV_FILE": str(env_file), "KAFKA_HOST_PORT": "39092"})
    assert settings.client_secret == "from-file"
    # the environment wins over the file
    assert settings.bootstrap_servers == "localhost:39092"
    assert settings.token_url.startswith("http://localhost:28080/")
    assert settings.detectors == ("email", "phone")


def test_the_secret_is_required_and_never_printed():
    with pytest.raises(ConfigError, match="TEAMBRAIN_WORKER_CLIENT_SECRET"):
        Settings.from_env({})
    assert "s3cret" not in repr(Settings.from_env({"TEAMBRAIN_WORKER_CLIENT_SECRET": "s3cret"}))


@pytest.mark.parametrize(
    "env",
    [
        {"SENSITIVE_RETRY_MAX_SECONDS": "soon"},
        {"SENSITIVE_RETRY_INITIAL_SECONDS": "-1"},
        {"SENSITIVE_MAX_PENDING": "0"},
        {"KAFKA_AUTO_OFFSET_RESET": "middle"},
    ],
)
def test_bad_numbers_are_refused(env):
    with pytest.raises(ConfigError):
        Settings.from_env({"TEAMBRAIN_WORKER_CLIENT_SECRET": "x", **env})


# --- core API --------------------------------------------------------------------------------


@pytest.fixture
def api():
    with respx.mock(assert_all_called=False) as mock, httpx.Client() as http:
        token = mock.post(TOKEN_URL).mock(
            return_value=httpx.Response(200, json={"access_token": "t", "expires_in": 60})
        )
        clock = FakeClock()
        yield (
            CoreApi(http, API, TokenSource(http, TOKEN_URL, "teambrain-worker", "secret", clock=clock)),
            mock,
            token,
            clock,
        )


def test_tokens_are_cached_until_shortly_before_they_expire(api):
    core, mock, token, clock = api
    mock.get(url__regex=r".*/text").mock(return_value=httpx.Response(404))
    core.text("t", "d", 1)
    core.text("t", "d", 1)
    assert token.call_count == 1
    assert (
        token.calls.last.request.content
        == b"grant_type=client_credentials&client_id=teambrain-worker&client_secret=secret"
    )
    clock.advance(31)  # expires_in 60, renewed 30 s early
    core.text("t", "d", 1)
    assert token.call_count == 2


def test_the_host_header_override_for_keycloak():
    with respx.mock() as mock, httpx.Client() as http:
        token = mock.post(TOKEN_URL).mock(return_value=httpx.Response(200, json={"access_token": "t"}))
        TokenSource(http, TOKEN_URL, "c", "s", host_header="localhost:18080").get()
        assert token.calls.last.request.headers["Host"] == "localhost:18080"


@pytest.mark.parametrize(
    ("response", "error"),
    [
        (httpx.Response(401, json={"error": "invalid_client"}), FatalError),
        (httpx.Response(400, json={"error": "unauthorized_client"}), FatalError),
        (httpx.Response(503), TransientError),
    ],
)
def test_keycloak_failures(response, error):
    with respx.mock() as mock, httpx.Client() as http:
        mock.post(TOKEN_URL).mock(return_value=response)
        with pytest.raises(error):
            TokenSource(http, TOKEN_URL, "c", "s").get()


@pytest.mark.parametrize(
    ("response", "status", "retry_after"),
    [
        (httpx.Response(409, headers={"Retry-After": "15"}), TextStatus.NOT_INDEXED_YET, 15.0),
        (httpx.Response(409, headers={"Retry-After": "soon"}), TextStatus.NOT_INDEXED_YET, None),
        (httpx.Response(422), TextStatus.NO_TEXT, None),
        (httpx.Response(404), TextStatus.GONE, None),
    ],
)
def test_text_answers(api, response, status, retry_after):
    core, mock, _, _ = api
    mock.get(url__regex=r".*/text").mock(return_value=response)
    result = core.text("t", "d", 1)
    assert (result.status, result.retry_after) == (status, retry_after)


def test_rate_limits_and_server_errors_are_transient(api):
    core, mock, _, _ = api
    mock.get(url__regex=r".*/text").mock(return_value=httpx.Response(429, headers={"Retry-After": "30"}))
    with pytest.raises(TransientError) as e:
        core.text("t", "d", 1)
    assert e.value.retry_after == 30.0


def test_document_text_never_prints_its_passages(api):
    core, mock, _, _ = api
    mock.get(url__regex=r".*/text").mock(
        return_value=httpx.Response(
            200,
            json={"sourceVersion": 2, "title": "T", "passages": [{"ordinal": 0, "content": "very private"}]},
        )
    )
    text = core.text("t", "d", 1).text
    assert "very private" not in repr(text) and "very private" not in str(text)
