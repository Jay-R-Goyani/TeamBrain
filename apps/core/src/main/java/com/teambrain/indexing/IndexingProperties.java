package com.teambrain.indexing;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param workerEnabled      run the background workers (off in tests, which call runOnce)
 * @param pollInterval       how often the workers look for work
 * @param batchSize          documents claimed per poll
 * @param maxAttempts        failures before a document is parked as FAILED
 * @param retryBackoff       first retry delay, doubled each attempt
 * @param lockTimeout        a claimed document not finished by then is taken over by another worker
 * @param maxDocumentBytes   larger stored content is indexed by title and metadata only
 * @param maxTextChars       extracted text beyond this is cut off
 * @param extractionTimeout  a parse taking longer is abandoned
 * @param chunkTargetChars   preferred chunk size
 * @param chunkMaxChars      hard upper bound for a chunk
 * @param chunkOverlapChars  text repeated from the previous chunk of the same section
 * @param chunkMinChars      smaller pieces are merged with their neighbour
 */
@ConfigurationProperties("teambrain.indexing")
public record IndexingProperties(boolean workerEnabled, Duration pollInterval, int batchSize, int maxAttempts,
        Duration retryBackoff, Duration lockTimeout, long maxDocumentBytes, int maxTextChars,
        Duration extractionTimeout, int chunkTargetChars, int chunkMaxChars, int chunkOverlapChars,
        int chunkMinChars) {
}
