package com.teambrain.platform.internal;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Refuses to start a deployment (any profile but {@code local}, the default on a laptop and in
 * tests, e.g. {@code prod} or {@code staging}) that still carries local-development settings: the
 * published dev encryption key, placeholder passwords, the password-grant test client, or the
 * deterministic test models. Each of these is fine on a laptop and a real exposure anywhere else.
 */
@Component
@Profile("!local")
class ProductionGuard {

    private static final Logger log = LoggerFactory.getLogger(ProductionGuard.class);

    // the key published in .env.example; anyone with the repo could decrypt connector credentials
    static final String DEV_SECRETS_KEY = "ZGV2LW9ubHkta2V5LWRvLW5vdC11c2UtaW4tcHJvZCE=";

    ProductionGuard(Environment env) {
        List<String> problems = check(env);
        if (!problems.isEmpty()) {
            throw new IllegalStateException("Refusing to start outside the local profile: " + String.join("; ", problems));
        }
        log.info("Production configuration checks passed");
    }

    static List<String> check(Environment env) {
        List<String> problems = new ArrayList<>();
        String key = env.getProperty("teambrain.secrets.key", "");
        if (key.isBlank()) {
            problems.add("TEAMBRAIN_SECRETS_KEY is empty (connector credentials can't be stored)");
        } else if (DEV_SECRETS_KEY.equals(key)) {
            problems.add("TEAMBRAIN_SECRETS_KEY is the published development key");
        }
        placeholder(env, "spring.datasource.password", "POSTGRES_PASSWORD", problems);
        placeholder(env, "spring.data.redis.password", "REDIS_PASSWORD", problems);
        placeholder(env, "teambrain.storage.secret-key", "SEAWEEDFS_S3_SECRET_KEY", problems);
        List<String> clients = Arrays.stream(env.getProperty("teambrain.auth.user-clients", "").split(","))
                .map(String::trim).toList();
        if (clients.contains("teambrain-dev")) {
            problems.add("TEAMBRAIN_USER_CLIENTS includes teambrain-dev (password-grant client for local scripts)");
        }
        for (String provider : List.of("teambrain.embeddings.provider", "teambrain.answers.provider")) {
            if ("hashing".equalsIgnoreCase(env.getProperty(provider, ""))) {
                problems.add(provider + " is the test-only hashing provider");
            }
        }
        String actionMode = env.getProperty("teambrain.agents.action-mode", "simulated");
        if (!"simulated".equals(actionMode) && !"live".equals(actionMode)) {
            problems.add("teambrain.agents.action-mode must be simulated or live");
        }
        String issuer = env.getProperty("spring.security.oauth2.resourceserver.jwt.issuer-uri", "");
        if (issuer.contains("localhost") || issuer.contains("127.0.0.1")) {
            // staging on one host can legitimately use it; say so rather than refuse
            log.warn("KEYCLOAK_ISSUER points at localhost ({}); browsers elsewhere can't sign in", issuer);
        }
        return problems;
    }

    private static void placeholder(Environment env, String property, String variable, List<String> problems) {
        String value = env.getProperty(property, "");
        if (value.isBlank() || value.toLowerCase(Locale.ROOT).startsWith("change-me")) {
            problems.add(variable + " is empty or a change-me placeholder");
        }
    }
}
