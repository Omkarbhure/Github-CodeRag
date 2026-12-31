package com.example.coderag.vector;

import java.util.ArrayList;
import java.util.List;

public interface EmbeddingService {

    /**
     * Generates a vector embedding for the provided text.
     *
     * @param text content to embed
     * @return float array representing the embedding vector
     */
    float[] embed(String text);

    /**
     * Generates vector embeddings for a batch of texts.
     */
    default List<float[]> embedBatch(List<String> texts) {
        List<float[]> vectors = new ArrayList<>(texts.size());
        for (String text : texts) {
            vectors.add(embed(text));
        }
        return vectors;
    }
}
