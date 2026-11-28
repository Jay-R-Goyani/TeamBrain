package com.teambrain.platform;

/**
 * Base paths shared by all TeamBrain HTTP APIs.
 *
 * <p>Every module's controllers map under {@link #V1} so the API is versioned
 * consistently. Actuator endpoints live separately under {@code /actuator}.
 */
public final class ApiPaths {

    /** Base path for version 1 of the TeamBrain API. */
    public static final String V1 = "/api/v1";

    private ApiPaths() {
    }
}
