package com.teambrain;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

/** Full application context against the Testcontainers infrastructure. Scheduler is off. */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@SpringBootTest(properties = {
        "teambrain.connectors.scheduler.enabled=false",
        // tests drive indexing themselves (IndexingService.drain) with the deterministic embedder
        "teambrain.indexing.worker-enabled=false",
        "teambrain.graph.worker-enabled=false",
        "teambrain.embeddings.provider=hashing",
        "teambrain.answers.provider=extractive",
        // the hashing embedder's similarities sit on a different scale than a real model's
        "teambrain.search.semantic-min-score=0.15",
        // test-only AES key (32 zero bytes, base64)
        "teambrain.secrets.key=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
        "teambrain.secrets.key-id=test"})
@Import(TestInfrastructure.class)
public @interface IntegrationTest {
}
