package com.teambrain.platform.internal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class ProductionGuardTests {

    static MockEnvironment good() {
        return new MockEnvironment()
                .withProperty("teambrain.secrets.key", "ZmVkY2JhOTg3NjU0MzIxMGZlZGNiYTk4NzY1NDMyMTA=")
                .withProperty("spring.datasource.password", "s3cret-db")
                .withProperty("spring.data.redis.password", "s3cret-redis")
                .withProperty("teambrain.storage.secret-key", "s3cret-s3")
                .withProperty("teambrain.auth.user-clients", "teambrain-web")
                .withProperty("teambrain.embeddings.provider", "ollama")
                .withProperty("teambrain.answers.provider", "openai")
                .withProperty("spring.security.oauth2.resourceserver.jwt.issuer-uri", "https://auth.example.com/realms/teambrain");
    }

    @Test
    void aDeploymentWithItsOwnSecretsStarts() {
        assertThat(ProductionGuard.check(good())).isEmpty();
        new ProductionGuard(good());
    }

    @Test
    void liveActionsAreADeliberateProductionSetting() {
        assertThat(ProductionGuard.check(good().withProperty("teambrain.agents.action-mode", "live"))).isEmpty();
    }

    @Test
    void localDevelopmentDefaultsAreRefused() {
        var env = good()
                .withProperty("teambrain.secrets.key", ProductionGuard.DEV_SECRETS_KEY)
                .withProperty("spring.datasource.password", "change-me-postgres")
                .withProperty("spring.data.redis.password", "")
                .withProperty("teambrain.auth.user-clients", "teambrain-web, teambrain-dev")
                .withProperty("teambrain.embeddings.provider", "hashing")
                .withProperty("teambrain.agents.action-mode", "autopilot");
        assertThat(ProductionGuard.check(env)).hasSize(6)
                .anyMatch(p -> p.contains("published development key"))
                .anyMatch(p -> p.contains("POSTGRES_PASSWORD"))
                .anyMatch(p -> p.contains("REDIS_PASSWORD"))
                .anyMatch(p -> p.contains("teambrain-dev"))
                .anyMatch(p -> p.contains("hashing"))
                .anyMatch(p -> p.contains("simulated or live"));
        assertThatThrownBy(() -> new ProductionGuard(env)).isInstanceOf(IllegalStateException.class)
                // names the problems, never the values
                .hasMessageNotContaining("change-me-postgres").hasMessageNotContaining(ProductionGuard.DEV_SECRETS_KEY);
    }

    @Test
    void aMissingEncryptionKeyIsRefused() {
        assertThat(ProductionGuard.check(good().withProperty("teambrain.secrets.key", " ")))
                .singleElement().asString().contains("TEAMBRAIN_SECRETS_KEY is empty");
    }

    @Test
    void theDevKeyInEnvExampleIsTheOneTheGuardKnows() throws Exception {
        var example = java.nio.file.Files.readString(java.nio.file.Path.of("../../.env.example"));
        assertThat(example).contains("TEAMBRAIN_SECRETS_KEY=" + ProductionGuard.DEV_SECRETS_KEY);
    }
}
