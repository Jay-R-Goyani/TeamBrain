package com.teambrain.permissions;

import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.documents.DocumentAccess;
import com.teambrain.documents.DocumentSearch;
import com.teambrain.documents.Documents;
import com.teambrain.documents.VisibleDocument;
import com.teambrain.documents.WriteOutcome;
import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/** Nothing outside the permission gate can hand documents to a user. */
class PermissionArchitectureTests {

    static final Path MAIN = Path.of("src/main/java/com/teambrain");

    @Test
    void documentsServiceHasNoReadMethods() {
        var allowed = Set.<Class<?>>of(WriteOutcome.class, boolean.class, int.class, void.class, String.class);
        var publicMethods = Arrays.stream(Documents.class.getDeclaredMethods())
                .filter(m -> Modifier.isPublic(m.getModifiers())).toList();
        assertThat(publicMethods).isNotEmpty().allSatisfy(m ->
                assertThat(allowed).as(m.getName() + " returns " + m.getReturnType()).contains(m.getReturnType()));
    }

    @Test
    void theOnlyWayToListDocumentsTakesAUser() {
        List<Method> listing = Arrays.stream(DocumentAccess.class.getMethods())
                .filter(m -> m.getGenericReturnType().getTypeName().contains(VisibleDocument.class.getName()))
                .toList();
        assertThat(listing).isNotEmpty().allSatisfy(m -> assertThat(m.getParameterTypes()[0]).isEqualTo(UserRef.class));
    }

    @Test
    void everyRetrievalMethodTakesTheUserFirst() {
        var methods = Arrays.stream(DocumentSearch.class.getDeclaredMethods())
                .filter(m -> Modifier.isPublic(m.getModifiers())).toList();
        assertThat(methods).isNotEmpty().allSatisfy(m ->
                assertThat(m.getParameterTypes()[0]).as(m.getName()).isEqualTo(UserRef.class));
    }

    @Test
    void onlyIndexingUsesTheIndexingInterface() throws IOException {
        try (Stream<Path> files = Files.walk(MAIN)) {
            var users = files.filter(p -> p.toString().endsWith(".java")).filter(p -> {
                try {
                    return Files.readString(p).contains("import com.teambrain.documents.indexing.");
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            }).map(p -> MAIN.relativize(p).toString()).toList();
            assertThat(users).isNotEmpty().allSatisfy(p -> assertThat(p).matches("(indexing|documents)/.*"));
        }
    }

    @Test
    void onlyTheGraphUsesTheGraphInterface() throws IOException {
        try (Stream<Path> files = Files.walk(MAIN)) {
            var users = files.filter(p -> p.toString().endsWith(".java")).filter(p -> {
                try {
                    return Files.readString(p).contains("import com.teambrain.documents.graph.");
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            }).map(p -> MAIN.relativize(p).toString()).toList();
            assertThat(users).isNotEmpty().allSatisfy(p -> assertThat(p).matches("(graph|documents)/.*"));
        }
    }

    @Test
    void onlySensitiveDataScanningUsesTheSensitiveInterface() throws IOException {
        try (Stream<Path> files = Files.walk(MAIN)) {
            var users = files.filter(p -> p.toString().endsWith(".java")).filter(p -> {
                try {
                    return Files.readString(p).contains("import com.teambrain.documents.sensitive.");
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            }).map(p -> MAIN.relativize(p).toString()).toList();
            assertThat(users).isNotEmpty().allSatisfy(p -> assertThat(p).matches("(sensitive|documents)/.*"));
        }
    }

    @Test
    void onlyTheDocumentsModuleReadsDocumentRows() throws IOException {
        try (Stream<Path> files = Files.walk(MAIN)) {
            var readers = files.filter(p -> p.toString().endsWith(".java")).filter(p -> {
                try {
                    String src = Files.readString(p);
                    return src.contains("FROM document ") || src.contains("FROM document\n") || src.contains("JOIN document ");
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            }).map(p -> MAIN.relativize(p).toString()).sorted().toList();
            // ConnectorRepository only counts rows for the admin status view; documents/indexing serves the
            // indexing module only (a Modulith named interface nobody else may use)
            // IndexStateRepository reads ids and versions only (to queue documents never indexed); documents/graph
            // serves the graph module only, the same way, and documents/sensitive the sensitive module
            assertThat(readers).containsExactly("connectors/internal/ConnectorRepository.java",
                    "documents/DocumentSearch.java", "documents/graph/GraphSource.java", "documents/indexing/ChunkStore.java",
                    "documents/indexing/IndexingSource.java", "documents/internal/DocumentReads.java",
                    "documents/internal/DocumentRepository.java", "documents/sensitive/FindingStore.java",
                    "documents/sensitive/ScanSource.java", "indexing/internal/IndexStateRepository.java");
        }
    }
}
