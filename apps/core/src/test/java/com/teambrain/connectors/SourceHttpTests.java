package com.teambrain.connectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.teambrain.connectors.fakes.FakeApi;
import com.teambrain.connectors.http.SourceHttp;
import com.teambrain.connectors.spi.ConnectorException;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

/** Redirects and response limits of the source HTTP client, against two local servers. */
class SourceHttpTests {

    static final FakeApi SOURCE = new FakeApi();
    static final FakeApi ELSEWHERE = new FakeApi();

    final SourceHttp http = new SourceHttp(JsonMapper.builder().build(), 1024);
    final SourceHttp.Auth auth = SourceHttp.Auth.basic("me@kayzen.test", "api-token");

    @Test
    void redirectsWithinTheSameHostAreFollowedWithCredentials() throws Exception {
        SOURCE.reset();
        SOURCE.on("GET", "/old", r -> FakeApi.text(302, "", Map.of("Location", "/new")));
        SOURCE.on("GET", "/new", r -> FakeApi.json(Map.of("ok", true)));

        assertThat(http.getJson(SOURCE.base() + "/old", auth).path("ok").asBoolean()).isTrue();
        assertThat(SOURCE.calls("GET", "/new").getFirst().header("Authorization")).startsWith("Basic ");
    }

    @Test
    void redirectsToAnotherHostAreNotFollowed() {
        SOURCE.reset();
        ELSEWHERE.reset();
        // e.g. to an internal address: the server must not go there, least of all with the credentials
        String target = ELSEWHERE.base().replace("127.0.0.1", "localhost") + "/latest/meta-data";
        SOURCE.on("GET", "/wiki", r -> FakeApi.text(301, "", Map.of("Location", target)));
        ELSEWHERE.on("GET", "/latest/meta-data", r -> FakeApi.json(Map.of("secret", "x")));

        assertThatThrownBy(() -> http.getJson(SOURCE.base() + "/wiki", auth))
                .isInstanceOf(ConnectorException.class).hasMessageContaining("another host");
        assertThat(ELSEWHERE.requests).isEmpty();
    }

    @Test
    void endlessRedirectsStop() {
        SOURCE.reset();
        SOURCE.on("GET", "/loop", r -> FakeApi.text(302, "", Map.of("Location", "/loop")));
        assertThatThrownBy(() -> http.getJson(SOURCE.base() + "/loop", auth))
                .isInstanceOf(ConnectorException.class).hasMessageContaining("too many");
    }

    @Test
    void jsonResponsesHaveASizeLimit() {
        SOURCE.reset();
        SOURCE.on("GET", "/big", r -> FakeApi.json(Map.of("data", "x".repeat(5000))));
        assertThatThrownBy(() -> http.getJson(SOURCE.base() + "/big", auth)).isInstanceOf(SourceHttp.TooLarge.class);
    }
}
