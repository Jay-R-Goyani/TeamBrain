package com.teambrain.indexing;

import static com.teambrain.indexing.Fixtures.utf8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.teambrain.indexing.internal.ContentExtractor.ExtractionException;
import com.teambrain.indexing.internal.ContentExtractor;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;

class ContentExtractorTests {

    static ContentExtractor extractor(int maxChars) {
        var props = new IndexingProperties(false, Duration.ofSeconds(1), 10, 3, Duration.ofSeconds(1),
                Duration.ofMinutes(1), 1_000_000, maxChars, Duration.ofSeconds(20), 1200, 2000, 200, 300);
        return new ContentExtractor(props);
    }

    final ContentExtractor extractor = extractor(100_000);

    @Test
    void plainTextMarkdownCsvAndJsonAreDecodedDirectly() {
        assertThat(extractor.extract(utf8("# Travel\n\nAllowance: 3000 INR.\r\n"), "text/markdown; charset=utf-8"))
                .satisfies(e -> {
                    assertThat(e.text()).isEqualTo("# Travel\n\nAllowance: 3000 INR.");
                    assertThat(e.extractor()).isEqualTo("text");
                });
        assertThat(extractor.extract(utf8("city,daily\nPune,3000\n"), "text/csv").text()).contains("Pune,3000");
        assertThat(extractor.extract(utf8("{\"policy\":\"remote\"}"), "application/json").text()).contains("remote");
        assertThat(extractor.extract("café".getBytes(StandardCharsets.ISO_8859_1),
                "text/plain; charset=ISO-8859-1").text()).isEqualTo("café");
    }

    @Test
    void htmlKeepsHeadingsAndDropsMarkup() {
        var e = extractor.extract(utf8("""
                <html><head><title>t</title><script>alert('x')</script></head><body>
                <h1>Leave</h1><p>You get <b>24 days</b> per year.</p><h2>Carry over</h2><ul><li>Up to 5 days</li></ul>
                </body></html>"""), "text/html");
        assertThat(e.extractor()).isEqualTo("tika");
        assertThat(e.text()).contains("# Leave").contains("You get 24 days per year.").contains("## Carry over")
                .contains("- Up to 5 days").doesNotContain("<b>").doesNotContain("alert(");
    }

    @Test
    void pdfDocxAndXlsxGoThroughTika() throws Exception {
        assertThat(extractor.extract(Fixtures.pdf("Travel allowance is 3000 INR"), "application/pdf").text())
                .contains("Travel allowance is 3000 INR");
        var docx = extractor.extract(Fixtures.docx("Leave policy", "Employees get 24 days."),
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document");
        assertThat(docx.text()).contains("Leave policy").contains("Employees get 24 days.");
        var xlsx = extractor.extract(Fixtures.xlsx(new String[][] {{"Team", "Budget"}, {"Payments", "120000"}}),
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet");
        assertThat(xlsx.text()).contains("Payments").contains("120000");
    }

    @Test
    void emptyUnsupportedAndMalformedInputDontCrash() {
        assertThat(extractor.extract(new byte[0], "application/pdf").text()).isEmpty();
        // images, media and archives: nothing to read, never parsed
        byte[] png = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n', 0, 0, 0, 0};
        assertThat(extractor.extract(png, "image/png")).satisfies(e -> {
            assertThat(e.text()).isEmpty();
            assertThat(e.extractor()).isEqualTo("unsupported");
        });
        // a broken PDF fails with the type only: no content in the message
        assertThatThrownBy(() -> extractor.extract(utf8("%PDF-1.4 secret-content garbage"), "application/pdf"))
                .isInstanceOf(ExtractionException.class).hasMessageNotContaining("secret-content");
    }

    @Test
    void outputIsCappedAndControlCharactersAreRemoved() {
        var small = extractor(50);
        var e = small.extract(utf8("<p>" + "word ".repeat(100) + "</p>"), "text/html");
        assertThat(e.truncated()).isTrue();
        assertThat(e.text().length()).isLessThanOrEqualTo(50);
        assertThat(extractor.extract(utf8("a\u0000b\u0007c\n\n\n\n\nd"), "text/plain").text()).isEqualTo("abc\n\nd");
    }

    @Test
    void archivesAreNeverExpanded() throws Exception {
        var bytes = new ByteArrayOutputStream();
        try (var zip = new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("bomb.txt"));
            byte[] zeros = new byte[1 << 20];
            for (int i = 0; i < 200; i++) {
                zip.write(zeros);   // 200 MB of zeros compresses to ~200 KB
            }
            zip.closeEntry();
        }
        long start = System.nanoTime();
        assertThat(extractor.extract(bytes.toByteArray(), "application/zip").extractor()).isEqualTo("unsupported");
        assertThat((System.nanoTime() - start) / 1_000_000).isLessThan(1_000);
    }
}
