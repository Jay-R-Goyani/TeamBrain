package com.teambrain.indexing;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Optical character recognition for scanned PDFs and images, through Tesseract (Tika's OCR parser).
 * Used only when enabled <em>and</em> the {@code tesseract} program is installed; otherwise images stay
 * unsupported (indexed by title) and PDFs are read for their text layer only, as before.
 *
 * @param enabled         try OCR at all
 * @param languages       Tesseract languages, e.g. {@code eng} or {@code eng+hin} (their data must be installed)
 * @param pageTimeout     one image or PDF page
 * @param documentTimeout a whole document that needs OCR (replaces the extraction timeout for it)
 */
@ConfigurationProperties("teambrain.indexing.ocr")
public record OcrProperties(boolean enabled, String languages, Duration pageTimeout, Duration documentTimeout) {

    public OcrProperties {
        languages = languages == null || languages.isBlank() ? "eng" : languages.strip();
        pageTimeout = pageTimeout == null ? Duration.ofSeconds(60) : pageTimeout;
        documentTimeout = documentTimeout == null ? Duration.ofMinutes(3) : documentTimeout;
    }

    public static OcrProperties disabled() {
        return new OcrProperties(false, null, null, null);
    }
}
