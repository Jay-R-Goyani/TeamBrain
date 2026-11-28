package com.teambrain.permissions;

import static org.assertj.core.api.Assertions.assertThat;

import com.teambrain.documents.DocumentAccess;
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
            // ConnectorRepository only counts rows for the admin status view
            assertThat(readers).containsExactly("connectors/internal/ConnectorRepository.java",
                    "documents/internal/DocumentReads.java", "documents/internal/DocumentRepository.java");
        }
    }
}
