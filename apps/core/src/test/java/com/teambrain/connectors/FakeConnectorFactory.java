package com.teambrain.connectors;

import com.teambrain.connectors.spi.Connector;
import com.teambrain.connectors.spi.ConnectorDefinition;
import com.teambrain.connectors.spi.ConnectorException;
import com.teambrain.connectors.spi.ConnectorFactory;
import com.teambrain.connectors.spi.Credentials;
import com.teambrain.connectors.spi.SyncCursor;
import com.teambrain.connectors.spi.SyncPage;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * A scriptable source for framework tests. Pages are served by index; the cursor is the
 * index of the next page. Failures and pauses can be queued per connector.
 */
public class FakeConnectorFactory implements ConnectorFactory {

    public static final class Script {
        public final List<SyncPage> pages = new ArrayList<>();
        /** exceptions thrown by the next fetch calls, in order (before serving a page) */
        public final List<ConnectorException> failures = new ArrayList<>();
        public final List<String> cursorsSeen = new ArrayList<>();
        public final List<String> secretsSeen = new ArrayList<>();
        public volatile CountDownLatch pause;
        public volatile CountDownLatch started = new CountDownLatch(1);
        // fail (once, permanently) when asked for this page index
        public volatile int failAtPage = -1;
    }

    private final Map<UUID, Script> scripts = new ConcurrentHashMap<>();

    public Script script(UUID connectorId) {
        return scripts.computeIfAbsent(connectorId, id -> new Script());
    }

    @Override
    public String type() {
        return "fake";
    }

    @Override
    public void validate(Map<String, Object> config) {
        if (config.containsKey("invalid")) {
            throw new IllegalArgumentException("config.invalid is not allowed");
        }
    }

    @Override
    public Connector create(ConnectorDefinition definition, Credentials secrets) {
        Script script = script(definition.id());
        secrets.get("apiToken").ifPresent(script.secretsSeen::add);
        return (cursor, context) -> {
            script.cursorsSeen.add(cursor.value());
            script.started.countDown();
            if (script.pause != null) {
                try {
                    script.pause.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            synchronized (script.failures) {
                if (!script.failures.isEmpty()) {
                    throw script.failures.removeFirst();
                }
            }
            int index = cursor.isStart() ? 0 : Integer.parseInt(cursor.value());
            if (index == script.failAtPage) {
                script.failAtPage = -1;
                throw new ConnectorException("source went away", false);
            }
            if (index >= script.pages.size()) {
                return SyncPage.empty(new SyncCursor(String.valueOf(index)));
            }
            SyncPage page = script.pages.get(index);
            return new SyncPage(page.documents(), page.deletions(), new SyncCursor(String.valueOf(index + 1)),
                    index + 1 < script.pages.size(), page.identities(), page.seen(), page.sweeps());
        };
    }
}
