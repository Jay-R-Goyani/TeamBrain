package com.teambrain.indexing;

import java.util.List;

/** Turns texts into vectors. Implementations must return one vector of {@link #dimensions()} per input. */
public interface EmbeddingProvider {

    /** Stored with every vector; vectors of different models are never compared. */
    String model();

    int dimensions();

    List<float[]> embed(List<String> texts);
}
