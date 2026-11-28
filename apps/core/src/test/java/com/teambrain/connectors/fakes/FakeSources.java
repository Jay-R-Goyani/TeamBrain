package com.teambrain.connectors.fakes;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistrar;

// Points every source endpoint at one shared fake server. Tests register the routes they need.
@TestConfiguration(proxyBeanMethods = false)
public class FakeSources {

    public static final FakeApi API = new FakeApi();

    @Bean
    DynamicPropertyRegistrar fakeEndpoints() {
        return r -> {
            String b = API.base();
            r.add("teambrain.connectors.endpoints.google-authorize", () -> b + "/google/auth");
            r.add("teambrain.connectors.endpoints.google-token", () -> b + "/google/token");
            r.add("teambrain.connectors.endpoints.google-api", () -> b + "/google");
            r.add("teambrain.connectors.endpoints.atlassian-authorize", () -> b + "/atlassian/authorize");
            r.add("teambrain.connectors.endpoints.atlassian-token", () -> b + "/atlassian/token");
            r.add("teambrain.connectors.endpoints.atlassian-api", () -> b + "/atlassian-gw");
            r.add("teambrain.connectors.endpoints.slack-authorize", () -> b + "/slack/authorize");
            r.add("teambrain.connectors.endpoints.slack-token", () -> b + "/slack/api/oauth.v2.access");
            r.add("teambrain.connectors.endpoints.slack-api", () -> b + "/slack/api");
            r.add("teambrain.connectors.retry-backoff", () -> "PT0.01S");
        };
    }
}
