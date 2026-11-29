package com.teambrain.indexing.internal;

import com.teambrain.indexing.EmbeddingProvider;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.CRC32;

/**
 * NOT A SEMANTIC MODEL. Deterministic feature hashing of words and word pairs, for tests and
 * offline development: two texts are close when they share words, which makes vector search
 * behave like a fuzzy keyword search. Never use it to judge semantic search quality; the stored
 * model name says "hashing" so its vectors are never mixed with a real model's.
 */
class HashingEmbeddingProvider implements EmbeddingProvider {

    private static final Pattern WORD = Pattern.compile("[\\p{L}\\p{N}]+");
    private static final Set<String> STOP = Set.of("the", "a", "an", "of", "to", "and", "or", "in",
            "on", "for", "is", "are", "was", "be", "it", "this", "that", "with", "as", "at", "by", "from", "what",
            "how", "do", "does", "we", "our", "i", "you");

    private final int dimensions;

    HashingEmbeddingProvider(int dimensions) {
        this.dimensions = dimensions;
    }

    @Override
    public String model() {
        return "hashing-bow-v1";
    }

    @Override
    public int dimensions() {
        return dimensions;
    }

    @Override
    public List<float[]> embed(List<String> texts) {
        var out = new ArrayList<float[]>();
        for (String text : texts) {
            out.add(vector(text));
        }
        return out;
    }

    private float[] vector(String text) {
        float[] v = new float[dimensions];
        String previous = null;
        var m = WORD.matcher(text.toLowerCase(Locale.ROOT));
        while (m.find()) {
            String word = stem(m.group());
            if (STOP.contains(word)) {
                previous = null;
                continue;
            }
            add(v, word, 1.0f);
            if (previous != null) {
                add(v, previous + " " + word, 0.5f);
            }
            previous = word;
        }
        double norm = 0;
        for (float x : v) {
            norm += x * x;
        }
        if (norm > 0) {
            float n = (float) Math.sqrt(norm);
            for (int i = 0; i < v.length; i++) {
                v[i] /= n;
            }
        } else {
            v[0] = 1;  // pgvector can't take a zero vector for cosine distance
        }
        return v;
    }

    private void add(float[] v, String feature, float weight) {
        var crc = new CRC32();
        crc.update(feature.getBytes(StandardCharsets.UTF_8));
        long h = crc.getValue();
        int bucket = (int) (h % dimensions);
        v[bucket] += ((h >> 32) & 1) == 0 && (h & 0x10000) == 0 ? weight : -weight;
    }

    // crude plural/ing folding so "policies" and "policy" meet
    private static String stem(String w) {
        if (w.length() > 4 && w.endsWith("ies")) {
            return w.substring(0, w.length() - 3) + "y";
        }
        if (w.length() > 5 && w.endsWith("ing")) {
            return w.substring(0, w.length() - 3);
        }
        if (w.length() > 3 && w.endsWith("s") && !w.endsWith("ss")) {
            return w.substring(0, w.length() - 1);
        }
        return w;
    }
}
