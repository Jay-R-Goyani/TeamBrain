package com.teambrain.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class ModelHttpTests {

    HttpServer server;

    String serve(String body) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/api/chat";
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    ModelHttp http() {
        return new ModelHttp(JsonMapper.builder().build(), Duration.ofSeconds(5), 0);
    }

    @Test
    void streamsOneCallPerLine() throws IOException {
        String url = serve("{\"message\":{\"content\":\"Hel\"}}\n\n{\"message\":{\"content\":\"lo\"}}\n");
        var lines = new ArrayList<String>();
        http().stream(url, Map.of(), Map.of(), line -> lines.add(line.path("message").path("content").asString()));
        assertThat(lines).containsExactly("Hel", "lo");
    }

    @Test
    void anErrorInTheMiddleOfAStreamFailsTheCallInsteadOfEndingTheAnswerEarly() throws IOException {
        String url = serve("{\"message\":{\"content\":\"The allowance is\"}}\n{\"error\":\"model runner crashed\"}\n");
        var lines = new ArrayList<String>();
        assertThatThrownBy(() -> http().stream(url, Map.of(), Map.of(), line -> lines.add("x")))
                .isInstanceOf(ModelHttp.ModelException.class)
                .hasMessageContaining("127.0.0.1").hasMessageNotContaining("crashed");
        assertThat(lines).hasSize(1);
    }
}
