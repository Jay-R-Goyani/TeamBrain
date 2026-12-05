package com.teambrain.indexing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.teambrain.indexing.internal.ContentExtractor;
import java.awt.Color;
import java.awt.Font;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Duration;
import javax.imageio.ImageIO;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.junit.jupiter.api.Test;

/**
 * Scanned documents: an image of text, and a PDF whose only page is such an image (no text layer).
 * Needs the tesseract program; skipped where it isn't installed (the core image has it).
 */
class OcrExtractionTests {

    static final IndexingProperties PROPS = new IndexingProperties(false, Duration.ofSeconds(1), 10, 3,
            Duration.ofSeconds(1), Duration.ofMinutes(1), 25_000_000, 100_000, Duration.ofSeconds(20), 1200, 2000, 200,
            300);

    final ContentExtractor ocr = new ContentExtractor(PROPS,
            new OcrProperties(true, "eng", Duration.ofSeconds(60), Duration.ofSeconds(120)));
    final ContentExtractor noOcr = new ContentExtractor(PROPS, OcrProperties.disabled());

    static BufferedImage scan(String... lines) {
        var image = new BufferedImage(1400, 120 + 90 * lines.length, BufferedImage.TYPE_INT_RGB);
        var g = image.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, image.getWidth(), image.getHeight());
        g.setColor(Color.BLACK);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 48));
        for (int i = 0; i < lines.length; i++) {
            g.drawString(lines[i], 60, 110 + 90 * i);
        }
        g.dispose();
        return image;
    }

    static byte[] png(BufferedImage image) throws IOException {
        var out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }

    static byte[] scannedPdf(BufferedImage image) throws IOException {
        try (var doc = new PDDocument(); var out = new ByteArrayOutputStream()) {
            var page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            var picture = LosslessFactory.createFromImage(doc, image);
            try (var stream = new PDPageContentStream(doc, page)) {
                float width = page.getMediaBox().getWidth() - 40;
                stream.drawImage(picture, 20, 500, width, width * image.getHeight() / image.getWidth());
            }
            doc.save(out);
            return out.toByteArray();
        }
    }

    @Test
    void anImageOfTextIsReadWithOcr() throws IOException {
        assumeTrue(ocr.ocrActive(), "tesseract isn't installed");
        var bytes = png(scan("Expense policy for travel", "Hotel limit 7500 rupees per night"));

        var extracted = ocr.extract(bytes, "image/png");

        assertThat(extracted.extractor()).isEqualTo("tika-ocr");
        assertThat(extracted.text().toLowerCase()).contains("expense policy", "hotel limit", "7500");
        // without OCR the same image is only indexed by its title, as before
        assertThat(noOcr.extract(bytes, "image/png").extractor()).isEqualTo("unsupported");
    }

    @Test
    void aScannedPdfWithoutATextLayerIsReadWithOcr() throws IOException {
        assumeTrue(ocr.ocrActive(), "tesseract isn't installed");
        var bytes = scannedPdf(scan("Signed vendor contract", "Renewal date 31 March 2027"));

        assertThat(noOcr.extract(bytes, "application/pdf").text()).doesNotContain("vendor");
        assertThat(ocr.extract(bytes, "application/pdf").text().toLowerCase()).contains("vendor contract", "renewal");
    }

    @Test
    void ocrStaysOffWhenDisabledEvenIfTesseractIsInstalled() throws IOException {
        assertThat(noOcr.ocrActive()).isFalse();
        assertThat(noOcr.extract(png(scan("anything")), "image/jpeg").text()).isEmpty();
    }
}
