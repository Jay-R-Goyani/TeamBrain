package com.teambrain.indexing.internal;

import com.teambrain.indexing.IndexingProperties;
import com.teambrain.indexing.OcrProperties;
import java.io.ByteArrayInputStream;
import java.io.Writer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import org.apache.tika.exception.WriteLimitReachedException;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.parser.AutoDetectParser;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.parser.ocr.TesseractOCRConfig;
import org.apache.tika.parser.pdf.PDFParserConfig;
import org.apache.tika.sax.WriteOutContentHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.xml.sax.Attributes;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

/**
 * Text out of stored content. Plain text, Markdown, CSV and JSON are decoded directly (they're
 * what most connectors produce); everything else (HTML, PDF, Word, Excel, PowerPoint, ...) goes
 * through Apache Tika's auto-detecting parser, whose XHTML events are turned into Markdown-ish
 * text so headings survive for chunking.
 *
 * <p>Safety: the caller enforces a byte limit before loading content; Tika's own
 * SecureContentHandler rejects zip bombs and deep nesting; output is capped at
 * {@code maxTextChars}; each parse runs on its own thread and is abandoned after
 * {@code extractionTimeout}. Errors carry the exception type only, never document text.
 */
@Component
public class ContentExtractor {

    public record Extracted(String text, String extractor, boolean truncated) {
    }

    public static class ExtractionException extends RuntimeException {
        public ExtractionException(String message) {
            super(message);
        }
    }

    private static final Pattern CONTROL = Pattern.compile("[\\p{Cntrl}&&[^\\n\\t]]");
    private static final Pattern TRAILING_SPACE = Pattern.compile("[ \\t]+\\n");
    private static final Pattern BLANK_LINES = Pattern.compile("\\n{3,}");

    private static final Logger log = LoggerFactory.getLogger(ContentExtractor.class);
    private static final Set<String> OCR_IMAGES = Set.of("image/png", "image/jpeg", "image/jpg", "image/tiff",
            "image/bmp", "image/gif", "image/webp");

    private final IndexingProperties props;
    private final OcrProperties ocr;
    private final boolean ocrActive;
    private final AutoDetectParser tika = new AutoDetectParser();
    // Two parser threads, no queue: a parse that ignores the interrupt after a timeout keeps its
    // thread, so at most two can run away; further documents fail fast and are retried later
    private final ExecutorService parsers = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS, new SynchronousQueue<>(),
            Thread.ofPlatform().name("tika-", 0).daemon(true).factory());

    public ContentExtractor(IndexingProperties props) {
        this(props, OcrProperties.disabled());
    }

    @Autowired
    public ContentExtractor(IndexingProperties props, OcrProperties ocr) {
        this.props = props;
        this.ocr = ocr;
        this.ocrActive = ocr.enabled() && tesseractInstalled();
        if (ocr.enabled()) {
            log.info(ocrActive ? "OCR on (Tesseract, languages {})"
                    : "OCR off: the tesseract program isn't installed (scanned PDFs and images are indexed by title)",
                    ocr.languages());
        }
    }

    /** Whether scanned PDFs and images are read with OCR. */
    public boolean ocrActive() {
        return ocrActive;
    }

    private static boolean tesseractInstalled() {
        try {
            var p = new ProcessBuilder("tesseract", "--version").redirectErrorStream(true).start();
            p.getInputStream().transferTo(java.io.OutputStream.nullOutputStream());
            return p.waitFor(10, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (java.io.IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    public Extracted extract(byte[] content, String contentType) {
        String type = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        String mime = type.contains(";") ? type.substring(0, type.indexOf(';')).strip() : type.strip();
        if (content.length == 0) {
            return new Extracted("", "empty", false);
        }
        if (unsupported(mime) && !(ocrActive && OCR_IMAGES.contains(mime))) {
            // no text worth extracting, and archives are never opened (zip bombs, nested files)
            return new Extracted("", "unsupported", false);
        }
        if (mime.equals("text/plain") || mime.equals("text/markdown") || mime.equals("text/csv")
                || mime.equals("application/json") || mime.equals("text/x-markdown")) {
            String text = new String(content, charset(type));
            boolean truncated = text.length() > props.maxTextChars();
            return new Extracted(normalize(truncated ? text.substring(0, props.maxTextChars()) : text), "text", truncated);
        }
        boolean mayOcr = ocrActive && (OCR_IMAGES.contains(mime) || mime.equals("application/pdf"));
        if (OCR_IMAGES.contains(mime)) {
            // an image OCR can't read (corrupt, or no text at all) is indexed by its title, as without OCR
            try {
                return tika(content, contentType, true);
            } catch (ExtractionException e) {
                return new Extracted("", "unsupported", false);
            }
        }
        return tika(content, contentType, mayOcr);
    }

    private ParseContext context(boolean mayOcr) {
        var context = new ParseContext();
        var tesseract = new TesseractOCRConfig();
        tesseract.setSkipOcr(!mayOcr);
        if (mayOcr) {
            tesseract.setLanguage(ocr.languages());
            tesseract.setTimeoutSeconds((int) Math.max(1, ocr.pageTimeout().toSeconds()));
        }
        context.set(TesseractOCRConfig.class, tesseract);
        var pdf = new PDFParserConfig();
        // AUTO: only pages with (almost) no text layer are rendered and read, so normal PDFs cost nothing extra
        pdf.setOcrStrategy(mayOcr ? PDFParserConfig.OCR_STRATEGY.AUTO : PDFParserConfig.OCR_STRATEGY.NO_OCR);
        context.set(PDFParserConfig.class, pdf);
        return context;
    }

    private Extracted tika(byte[] content, String contentType, boolean mayOcr) {
        Future<Extracted> job;
        try {
            job = parsers.submit(() -> {
            var handler = new MarkdownHandler(props.maxTextChars());
            var metadata = new Metadata();
            if (contentType != null) {
                metadata.set(Metadata.CONTENT_TYPE, contentType);
            }
            boolean truncated = false;
            try {
                tika.parse(new ByteArrayInputStream(content), handler, metadata, context(mayOcr));
            } catch (Exception e) {
                if (!WriteLimitReachedException.isWriteLimitReached(e)) {
                    throw e;
                }
                truncated = true;
            }
            return new Extracted(normalize(handler.text()), mayOcr ? "tika-ocr" : "tika", truncated);
            });
        } catch (RejectedExecutionException e) {
            throw new ExtractionException("all parsers are busy");
        }
        var timeout = mayOcr ? ocr.documentTimeout() : props.extractionTimeout();
        try {
            return job.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            job.cancel(true);
            throw new ExtractionException("extraction timed out after " + timeout);
        } catch (ExecutionException e) {
            throw new ExtractionException("could not parse " + (contentType == null ? "content" : contentType) + ": "
                    + e.getCause().getClass().getSimpleName());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ExtractionException("interrupted");
        }
    }

    static boolean unsupported(String mime) {
        return mime.startsWith("image/") || mime.startsWith("video/") || mime.startsWith("audio/")
                || mime.startsWith("font/") || mime.equals("application/octet-stream")
                || mime.equals("application/zip") || mime.equals("application/x-tar") || mime.equals("application/gzip")
                || mime.equals("application/x-7z-compressed") || mime.equals("application/x-rar-compressed");
    }

    static String normalize(String text) {
        String s = Normalizer.normalize(text, Normalizer.Form.NFC).replace("\r\n", "\n").replace('\r', '\n')
                .replace(' ', ' ');
        s = CONTROL.matcher(s).replaceAll("");
        s = TRAILING_SPACE.matcher(s).replaceAll("\n");
        s = BLANK_LINES.matcher(s).replaceAll("\n\n");
        return s.strip();
    }

    private static Charset charset(String contentType) {
        int i = contentType.indexOf("charset=");
        if (i >= 0) {
            try {
                return Charset.forName(contentType.substring(i + 8).replace("\"", "").strip());
            } catch (RuntimeException e) {
                return StandardCharsets.UTF_8;
            }
        }
        return StandardCharsets.UTF_8;
    }

    /** Tika's XHTML → text, with h1-h6 as "#" headings and blocks on their own lines. */
    static final class MarkdownHandler extends DefaultHandler {
        private final WriteOutContentHandler out;
        private final StringBuilder text = new StringBuilder();

        MarkdownHandler(int maxChars) {
            this.out = new WriteOutContentHandler(new Writer() {
                @Override
                public void write(char[] buf, int off, int len) {
                    text.append(buf, off, len);
                }

                @Override
                public void flush() {
                }

                @Override
                public void close() {
                }
            }, maxChars);
        }

        String text() {
            return text.toString();
        }

        @Override
        public void startElement(String uri, String local, String qName, Attributes atts) throws SAXException {
            String name = local.isEmpty() ? qName : local;
            if (name.length() == 2 && name.charAt(0) == 'h' && Character.isDigit(name.charAt(1))) {
                emit("\n\n" + "#".repeat(name.charAt(1) - '0') + " ");
            } else if (name.equals("p") || name.equals("div") || name.equals("tr") || name.equals("table")) {
                emit("\n\n");
            } else if (name.equals("li")) {
                emit("\n- ");
            } else if (name.equals("br")) {
                emit("\n");
            } else if (name.equals("td") || name.equals("th")) {
                emit(" | ");
            }
        }

        @Override
        public void endElement(String uri, String local, String qName) throws SAXException {
            String name = local.isEmpty() ? qName : local;
            if (name.length() == 2 && name.charAt(0) == 'h' && Character.isDigit(name.charAt(1))) {
                emit("\n\n");
            }
        }

        @Override
        public void characters(char[] ch, int start, int length) throws SAXException {
            out.characters(ch, start, length);
        }

        private void emit(String s) throws SAXException {
            out.characters(s.toCharArray(), 0, s.length());
        }
    }
}
