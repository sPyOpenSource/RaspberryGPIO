/*
 * RunModel.java
 *
 * Self-contained Java inference for the saved byte-level nanoGPT model.
 *
 * Prerequisites:
 *   1. Run export_model.py (Python) to create saved_models/model.json
 *   2. Compile: javac RunModel.java
 *   3. Run:     java RunModel
 *
 * No external dependencies. Includes a minimal JSON parser.
 */
package com.llama4j;

import java.io.EOFException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

public class GPTModel {

    // ------------------------------------------------------------------
    // Minimal JSON parser (produces nested Map/List/Number/String)
    // ------------------------------------------------------------------
    static class Json {
        final String s;
        int i;

        Json(String s) { this.s = s; }

        Object parse() {
            skipWs();
            char c = peek();
            if (c == '{') return parseObject();
            if (c == '[') return parseArray();
            if (c == '"') return parseString();
            if (c == 't' || c == 'f' || c == 'n') return parseLiteral();
            return parseNumber();
        }

        Object parseLiteral() {
            int start = i;
            while (i < s.length() && Character.isLetter(s.charAt(i))) i++;
            String lit = s.substring(start, i);
            switch (lit) {
                case "true": return Boolean.TRUE;
                case "false": return Boolean.FALSE;
                case "null": return null;
                default: throw new RuntimeException("Invalid literal: " + lit);
            }
        }

        void skipWs() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
        }

        char peek() { return s.charAt(i); }

        char next() { return s.charAt(i++); }

        Map<String, Object> parseObject() {
            Map<String, Object> m = new LinkedHashMap<>();
            next(); // {
            skipWs();
            if (peek() == '}') { next(); return m; }
            while (true) {
                skipWs();
                if (peek() != '"') throw new RuntimeException("Expected string key");
                String key = parseString();
                skipWs();
                next(); // :
                Object val = parse();
                m.put(key, val);
                skipWs();
                char c = next();
                if (c == '}') break;
                if (c != ',') throw new RuntimeException("Expected , or }");
            }
            return m;
        }

        List<Object> parseArray() {
            List<Object> list = new ArrayList<>();
            next(); // [
            skipWs();
            if (peek() == ']') { next(); return list; }
            while (true) {
                list.add(parse());
                skipWs();
                char c = next();
                if (c == ']') break;
                if (c != ',') throw new RuntimeException("Expected , or ]");
            }
            return list;
        }

        String parseString() {
            next(); // "
            StringBuilder sb = new StringBuilder();
            while (true) {
                char c = next();
                if (c == '"') break;
                if (c == '\\') {
                    char e = next();
                    switch (e) {
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/': sb.append('/'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case 'u':
                            sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                            i += 4;
                            break;
                        default: sb.append(e);
                    }
                } else {
                    sb.append(c);
                }
            }
            return sb.toString();
        }

        Double parseNumber() {
            int start = i;
            if (peek() == '-') i++;
            while (i < s.length() && (Character.isDigit(s.charAt(i)) || s.charAt(i) == '.' ||
                                       s.charAt(i) == 'e' || s.charAt(i) == 'E' ||
                                       s.charAt(i) == '+' || s.charAt(i) == '-')) i++;
            return Double.valueOf(s.substring(start, i));
        }
    }

    // ------------------------------------------------------------------
    // Config (reads saved_models/config.json if present, else defaults)
    // ------------------------------------------------------------------
    static class GPTConfig {
        int blockSize = 512;
        int vocabSize = 256;
        int nLayer = 6;
        int nHead = 6;
        int nEmbd = 384;
    }

    // ------------------------------------------------------------------
    // Weights: name -> 2D float[][] (row-major)
    // ------------------------------------------------------------------
    static Map<String, float[][]> loadWeights(String path) throws Exception {
        String json = new String(Files.readAllBytes(Paths.get(path)));
        Map<String, Object> raw = (Map<String, Object>) new Json(json).parse();
        Map<String, float[][]> w = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            // Weights are stored in (out, in) layout (MLX/safetensors native).
            // Keep them as-is; the forward pass multiplies x @ W.T via matmulOutIn.
            // wte.weight is an embedding table indexed directly by token id
            // (first dim = vocab), so it is left as-is.
            float[][] mat = to2D(e.getValue());
            w.put(e.getKey(), mat);
        }
        return w;
    }

    @SuppressWarnings("unchecked")
    static float[][] to2D(Object o) {
        List<Object> rows = (List<Object>) o;
        float[][] out = new float[rows.size()][];
        for (int r = 0; r < rows.size(); r++) {
            List<Object> cols = (List<Object>) rows.get(r);
            out[r] = new float[cols.size()];
            for (int c = 0; c < cols.size(); c++) {
                out[r][c] = ((Number) cols.get(c)).floatValue();
            }
        }
        return out;
    }

    // ------------------------------------------------------------------
    // Safetensors loader (HuggingFace safetensors format)
    // ------------------------------------------------------------------
    static Map<String, float[][]> loadSafetensors(String path) throws Exception {
        try (FileChannel ch = FileChannel.open(Paths.get(path))) {
            // 8-byte little-endian JSON header length
            ByteBuffer lenBuf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
            readFully(ch, lenBuf);
            lenBuf.flip();
            long headerLen = lenBuf.getLong();

            // JSON header
            ByteBuffer headerBuf = ByteBuffer.allocate((int) headerLen).order(ByteOrder.LITTLE_ENDIAN);
            readFully(ch, headerBuf);
            headerBuf.flip();
            String headerJson = StandardCharsets.UTF_8.decode(headerBuf).toString();
            Map<String, Object> header = (Map<String, Object>) new Json(headerJson).parse();

            // Data section starts right after the 8-byte length prefix + JSON header.
            // Note: MLX exports data_offsets relative to the data section start,
            // not as absolute file offsets (non-standard but what this file uses).
            long dataSectionStart = 8 + headerLen;

            Map<String, float[][]> w = new LinkedHashMap<>();
            for (Map.Entry<String, Object> e : header.entrySet()) {
                String name = e.getKey();
                if (name.equals("__metadata__")) continue;
                @SuppressWarnings("unchecked")
                Map<String, Object> info = (Map<String, Object>) e.getValue();
                String dtype = (String) info.get("dtype");
                @SuppressWarnings("unchecked")
                List<Object> shape = (List<Object>) info.get("shape");
                @SuppressWarnings("unchecked")
                List<Object> offsets = (List<Object>) info.get("data_offsets");
                long start = dataSectionStart + ((Number) offsets.get(0)).longValue();
                long end = dataSectionStart + ((Number) offsets.get(1)).longValue();
                long nBytes = end - start;

                int rank = shape.size();
                int rows = ((Number) shape.get(0)).intValue();
                int cols = rank > 1 ? ((Number) shape.get(1)).intValue() : 1;

                ByteBuffer data = ByteBuffer.allocate((int) nBytes).order(ByteOrder.LITTLE_ENDIAN);
                ch.position(start);
                readFully(ch, data);
                data.flip();

                int nElem = rows * cols;
                float[] flat = new float[nElem];
                switch (dtype) {
                    case "F32":
                        for (int i = 0; i < nElem; i++) flat[i] = data.getFloat();
                        break;
                    case "F64":
                        for (int i = 0; i < nElem; i++) flat[i] = (float) data.getDouble();
                        break;
                    case "F16":
                        for (int i = 0; i < nElem; i++) flat[i] = halfToFloat(data.getShort() & 0xFFFF);
                        break;
                    case "BF16":
                        for (int i = 0; i < nElem; i++) flat[i] = bfloat16ToFloat(data.getShort() & 0xFFFF);
                        break;
                    default:
                        throw new UnsupportedOperationException("Unsupported safetensors dtype: " + dtype);
                }

                float[][] mat;
                if (rank == 1) {
                    mat = new float[rows][1];
                    for (int i = 0; i < rows; i++) mat[i][0] = flat[i];
                } else {
                    mat = new float[rows][cols];
                    for (int i = 0; i < rows; i++)
                        System.arraycopy(flat, i * cols, mat[i], 0, cols);
                }

                // Weights kept in (out, in) layout; forward pass uses matmulOutIn.
                w.put(name, mat);
            }
            return w;
        }
    }

    static void readFully(FileChannel ch, ByteBuffer buf) throws Exception {
        while (buf.hasRemaining()) {
            if (ch.read(buf) < 0) throw new EOFException("Unexpected end of safetensors file");
        }
    }

    static float halfToFloat(int h) {
        int s = (h >> 15) & 1;
        int e = (h >> 10) & 0x1F;
        int m = h & 0x3FF;
        float val;
        switch (e) {
            case 0:
                val = (m / 1024.0f) * (1.0f / 16384.0f); // 2^-14 * m/1024 (subnormal/zero)
                break;
            case 31:
                val = (m == 0) ? Float.POSITIVE_INFINITY : Float.NaN;
                break;
            default:
                val = (1.0f + m / 1024.0f) * (float) Math.pow(2.0, e - 15);
                break;
        }
        return s == 1 ? -val : val;
    }

    static float bfloat16ToFloat(int b) {
        return Float.intBitsToFloat(b << 16);
    }

    // ------------------------------------------------------------------
    // Basic tensor ops on 2D float[][] (row-major)
    // ------------------------------------------------------------------
    static float[][] matmul(float[][] A, float[][] B) {
        int m = A.length, k = A[0].length, n = B[0].length;
        float[][] C = new float[m][n];
        for (int i = 0; i < m; i++) {
            for (int j = 0; j < n; j++) {
                float sum = 0f;
                for (int p = 0; p < k; p++) sum += A[i][p] * B[p][j];
                C[i][j] = sum;
            }
        }
        return C;
    }

    // x (m, k) @ W.T where W is (n, k) stored in (out, in) layout -> (m, n).
    // Avoids materializing the transpose of W.
    static float[][] matmulOutIn(float[][] x, float[][] W) {
        int m = x.length, k = x[0].length, n = W.length;
        float[][] C = new float[m][n];
        for (int i = 0; i < m; i++) {
            for (int j = 0; j < n; j++) {
                float sum = 0f;
                for (int p = 0; p < k; p++) sum += x[i][p] * W[j][p];
                C[i][j] = sum;
            }
        }
        return C;
    }

    static float[][] add(float[][] A, float[][] B) {
        int m = A.length, n = A[0].length;
        float[][] C = new float[m][n];
        for (int i = 0; i < m; i++)
            for (int j = 0; j < n; j++) C[i][j] = A[i][j] + B[i][j];
        return C;
    }

    // Row-wise: out[i] = A[i] / sqrt(mean(A[i]^2) + eps)
    static float[][] rmsNorm(float[][] x, float eps) {
        int m = x.length, n = x[0].length;
        float[][] out = new float[m][n];
        for (int i = 0; i < m; i++) {
            float sq = 0f;
            for (int j = 0; j < n; j++) sq += x[i][j] * x[i][j];
            float scale = 1.0f / (float) Math.sqrt(sq / n + eps);
            for (int j = 0; j < n; j++) out[i][j] = x[i][j] * scale;
        }
        return out;
    }

    // RoPE (traditional): rotate pairs (2i, 2i+1) by angle = pos * base^(-2i/headDim)
    static float[][] rope(float[][] x, int pos, int base) {
        int T = x.length, D = x[0].length;
        float[][] out = new float[T][D];
        for (int t = 0; t < T; t++) {
            for (int i = 0; i < D / 2; i++) {
                double angle = t * Math.pow(base, -2.0 * i / (double) D);
                double ca = Math.cos(angle), sa = Math.sin(angle);
                float x0 = x[t][2 * i], x1 = x[t][2 * i + 1];
                out[t][2 * i] = (float) (x0 * ca - x1 * sa);
                out[t][2 * i + 1] = (float) (x0 * sa + x1 * ca);
            }
        }
        return out;
    }

    // Softmax row-wise
    static float[][] softmax(float[][] x) {
        int m = x.length, n = x[0].length;
        float[][] out = new float[m][n];
        for (int i = 0; i < m; i++) {
            float max = Float.NEGATIVE_INFINITY;
            for (int j = 0; j < n; j++) max = Math.max(max, x[i][j]);
            float sum = 0f;
            for (int j = 0; j < n; j++) {
                out[i][j] = (float) Math.exp(x[i][j] - max);
                sum += out[i][j];
            }
            for (int j = 0; j < n; j++) out[i][j] /= sum;
        }
        return out;
    }

    // Causal mask: set positions j > i to -inf before softmax
    static void applyCausalMask(float[][] scores) {
        int T = scores.length;
        for (int i = 0; i < T; i++)
            for (int j = i + 1; j < T; j++)
                scores[i][j] = Float.NEGATIVE_INFINITY;
    }

    // ------------------------------------------------------------------
    // Model forward pass
    // ------------------------------------------------------------------
    static class Model {
        GPTConfig cfg;
        Map<String, float[][]> w;

        Model(GPTConfig cfg, Map<String, float[][]> w) {
            this.cfg = cfg;
            this.w = w;
        }

        // Embedding lookup: idx (1 x T) -> (1 x T x embd) flattened as T x embd
        float[][] embed(int[] idx) {
            float[][] wte = w.get("wte.weight");
            int T = idx.length;
            float[][] x = new float[T][cfg.nEmbd];
            for (int t = 0; t < T; t++) {
                System.arraycopy(wte[idx[t]], 0, x[t], 0, cfg.nEmbd);
            }
            return x;
        }

        // Causal self-attention on x (T x embd)
        float[][] attn(float[][] x, int layer) {
            int T = x.length, C = cfg.nEmbd, H = cfg.nHead, D = C / H;
            float[][] cAttn = w.get("blocks." + layer + ".attn.c_attn.weight");
            float[][] cProj = w.get("blocks." + layer + ".attn.c_proj.weight");

            // qkv: x (T,C) @ W.T (3C,C) -> (T,3C)
            float[][] qkv = matmulOutIn(x, cAttn);

            // Split into q,k,v each (T,C)
            float[][] q = new float[T][C];
            float[][] k = new float[T][C];
            float[][] v = new float[T][C];
            for (int t = 0; t < T; t++) {
                System.arraycopy(qkv[t], 0, q[t], 0, C);
                System.arraycopy(qkv[t], C, k[t], 0, C);
                System.arraycopy(qkv[t], 2 * C, v[t], 0, C);
            }

            // Attention per head
            float scale = 1.0f / (float) Math.sqrt(D);
            float[][] attnOut = new float[T][C];

            for (int h = 0; h < H; h++) {
                // Extract head slices: (T, D)
                float[][] qH = new float[T][D];
                float[][] kH = new float[T][D];
                float[][] vH = new float[T][D];
                for (int t = 0; t < T; t++) {
                    System.arraycopy(q[t], h * D, qH[t], 0, D);
                    System.arraycopy(k[t], h * D, kH[t], 0, D);
                    System.arraycopy(v[t], h * D, vH[t], 0, D);
                }

                // RoPE + rmsNorm per head (matches Python: norm(self.rope(q)) on (B,H,T,D))
                qH = ropeByPosition(qH);
                kH = ropeByPosition(kH);
                qH = rmsNorm(qH, 1e-5f);
                kH = rmsNorm(kH, 1e-5f);

                // scores = qH @ kH^T * scale  (T, T)
                float[][] kT = transpose(kH);
                float[][] scores = matmul(qH, kT);
                for (int i = 0; i < T; i++)
                    for (int j = 0; j < T; j++)
                        scores[i][j] *= scale;
                applyCausalMask(scores);
                float[][] probs = softmax(scores);

                // out = probs @ vH  (T, D)
                float[][] outH = matmul(probs, vH);

                // Write back into attnOut at head slice
                for (int t = 0; t < T; t++) {
                    System.arraycopy(outH[t], 0, attnOut[t], h * D, D);
                }
            }

            // Output projection: (T, C) @ W.T (C, C) -> (T, C)
            return matmulOutIn(attnOut, cProj);
        }

        // RoPE applied with correct position per token t
        static float[][] ropeByPosition(float[][] x) {
            int T = x.length, D = x[0].length;
            float[][] out = new float[T][D];
            for (int t = 0; t < T; t++) {
                for (int i = 0; i < D / 2; i++) {
                    double angle = t * Math.pow(10000.0, -2.0 * i / (double) D);
                    double ca = Math.cos(angle), sa = Math.sin(angle);
                    float x0 = x[t][2 * i], x1 = x[t][2 * i + 1];
                    out[t][2 * i] = (float) (x0 * ca - x1 * sa);
                    out[t][2 * i + 1] = (float) (x0 * sa + x1 * ca);
                }
            }
            return out;
        }

        static float[][] transpose(float[][] m) {
            int r = m.length, c = m[0].length;
            float[][] t = new float[c][r];
            for (int i = 0; i < r; i++)
                for (int j = 0; j < c; j++) t[j][i] = m[i][j];
            return t;
        }

        // MLP: (T,C) -> (T,4C) -> squared relu -> (T,C)
        float[][] mlp(float[][] x, int layer) {
            float[][] cFc = w.get("blocks." + layer + ".mlp.c_fc.weight");
            float[][] cProj = w.get("blocks." + layer + ".mlp.c_proj.weight");

            float[][] h = matmulOutIn(x, cFc); // (T, 4C)
            // squared ReLU: max(x,0)^2
            for (float[] h1 : h) {
                for (int j = 0; j < h[0].length; j++) {
                    float val = h1[j];
                    if (val < 0) val = 0;
                    h1[j] = val * val;
                }
            }
            return matmulOutIn(h, cProj); // (T, C)
        }

        // Transformer block: x + attn(norm(x)) + mlp(norm(x))
        float[][] block(float[][] x, int layer) {
            float[][] normed = rmsNorm(x, 1e-5f);
            float[][] attnOut = attn(normed, layer);
            x = add(x, attnOut);
            normed = rmsNorm(x, 1e-5f);
            float[][] mlpOut = mlp(normed, layer);
            x = add(x, mlpOut);
            return x;
        }

        // Full forward: idx (T) -> logits (T, vocab)
        float[][] forward(int[] idx) {
            float[][] x = embed(idx);
            float[][] x0 = copy2D(x);
            float[] x0Scale = getX0Scale();
            for (int l = 0; l < cfg.nLayer; l++) {
                // x = block(x + x0_scale[l] * x0)  (matches Python)
                float[][] inp = addScaled(x, x0, x0Scale != null ? x0Scale[l] : 0.0f);
                x = block(inp, l);
            }
            x = rmsNorm(x, 1e-5f);
            float[][] lmHead = w.get("lm_head.weight");
            float[][] logits = matmulOutIn(x, lmHead); // (T, vocab)
            // Logit cap: 15 * tanh(logits / 15)
            for (float[] logit : logits) {
                for (int j = 0; j < logits[0].length; j++) {
                    logit[j] = 15.0f * (float) Math.tanh(logit[j] / 15.0f);
                }
            }
            return logits;
        }

        static float[][] copy2D(float[][] src) {
            float[][] dst = new float[src.length][];
            for (int i = 0; i < src.length; i++) {
                dst[i] = Arrays.copyOf(src[i], src[i].length);
            }
            return dst;
        }

        static float[][] addScaled(float[][] a, float[][] b, float scale) {
            int m = a.length, n = a[0].length;
            float[][] c = new float[m][n];
            for (int i = 0; i < m; i++) {
                for (int j = 0; j < n; j++) {
                    c[i][j] = a[i][j] + scale * b[i][j];
                }
            }
            return c;
        }

        float[] getX0Scale() {
            float[][] t = w.get("x0_scale");
            if (t == null) return null;
            // stored as (nLayer, 1) or (nLayer,)
            float[] out = new float[t.length];
            for (int i = 0; i < t.length; i++) {
                out[i] = t[i][0];
            }
            return out;
        }

        // Sample next byte from logits (last position).
        // Order matches Python test_script.py: temperature -> repetition penalty -> top-k -> top-p -> sample.
        int sample(float[] logits, float temperature, int topK, float topP, float repetitionPenalty,
                   int[] generated, int generatedCount, Random rng) {
            int V = logits.length;
            // 1. temperature first (on raw logits)
            for (int j = 0; j < V; j++) {
                logits[j] /= temperature;
            }
            // 2. repetition penalty on logits (dedup by unique token values, like Python's set(generated))
            if (repetitionPenalty != 1.0f && generatedCount > 0) {
                boolean[] seen = new boolean[V];
                for (int i = 0; i < generatedCount; i++) {
                    int t = generated[i];
                    if (t >= 0 && t < V && !seen[t]) {
                        seen[t] = true;
                        float v = logits[t];
                        logits[t] = v > 0.0f ? v / repetitionPenalty : v * repetitionPenalty;
                    }
                }
            }
            // 3. top-k filtering on logits
            if (topK > 0 && topK < V) {
                Integer[] idx = new Integer[V];
                for (int j = 0; j < V; j++) idx[j] = j;
                java.util.Arrays.sort(idx, java.util.Comparator.comparingDouble((Integer j) -> logits[j]).reversed());
                float threshold = logits[idx[topK - 1]];
                for (int j = 0; j < V; j++) {
                    if (logits[j] < threshold) {
                        logits[j] = Float.NEGATIVE_INFINITY;
                    }
                }
            }
            // 4. top-p (nucleus) filtering on logits
            if (topP > 0.0f && topP < 1.0f) {
                // softmax over current logits to get probabilities
                float max = Float.NEGATIVE_INFINITY;
                for (int j = 0; j < V; j++) max = Math.max(max, logits[j]);
                float[] probs = new float[V];
                float sum = 0f;
                for (int j = 0; j < V; j++) {
                    probs[j] = (float) Math.exp(logits[j] - max);
                    sum += probs[j];
                }
                for (int j = 0; j < V; j++) probs[j] /= sum;
                // sort indices by prob descending
                Integer[] order = new Integer[V];
                for (int j = 0; j < V; j++) order[j] = j;
                java.util.Arrays.sort(order, java.util.Comparator.comparingDouble((Integer j) -> probs[j]).reversed());
                // find cumulative cutoff where mass exceeds topP
                float cumulative = 0f;
                int keep = V;
                for (int i = 0; i < V; i++) {
                    cumulative += probs[order[i]];
                    if (cumulative > topP) {
                        keep = i + 1; // keep up to and including this token
                        break;
                    }
                }
                // mask out the tail beyond the nucleus
                for (int i = keep; i < V; i++) {
                    logits[order[i]] = Float.NEGATIVE_INFINITY;
                }
            }
            // 5. sample from the final filtered distribution
            float max = Float.NEGATIVE_INFINITY;
            for (int j = 0; j < V; j++) max = Math.max(max, logits[j]);
            float[] probs = new float[V];
            float sum = 0f;
            for (int j = 0; j < V; j++) {
                probs[j] = (float) Math.exp(logits[j] - max);
                sum += probs[j];
            }
            for (int j = 0; j < V; j++) probs[j] /= sum;
            float r = rng.nextFloat();
            float acc = 0f;
            for (int j = 0; j < V; j++) {
                acc += probs[j];
                if (r <= acc) return j;
            }
            return V - 1;
        }
    }

    // ------------------------------------------------------------------
    // Main: generation loop
    // ------------------------------------------------------------------
    public static void main(String[] args) throws Exception {
        String modelDir = "/Users/xuyi/Source/Python/autoresearch-mlx/saved_models";//args.length > 0 ? args[0] : "saved_models";
        GPTConfig cfg = new GPTConfig();
        // Try to read config.json for actual values
        Path cfgPath = Paths.get(modelDir, "config.json");
        if (Files.exists(cfgPath)) {
            String json = new String(Files.readAllBytes(cfgPath));
            Map<String, Object> cd = (Map<String, Object>) new Json(json).parse();
            if (cd.containsKey("block_size")) cfg.blockSize = ((Number) cd.get("block_size")).intValue();
            if (cd.containsKey("vocab_size")) cfg.vocabSize = ((Number) cd.get("vocab_size")).intValue();
            if (cd.containsKey("n_layer")) cfg.nLayer = ((Number) cd.get("n_layer")).intValue();
            if (cd.containsKey("n_head")) cfg.nHead = ((Number) cd.get("n_head")).intValue();
            if (cd.containsKey("n_embd")) cfg.nEmbd = ((Number) cd.get("n_embd")).intValue();
        }

        //Map<String, float[][]> w = loadWeights(Paths.get(modelDir, "model.json").toString());
        Map<String, float[][]> w = loadSafetensors(Paths.get(modelDir, "model.safetensors").toString());
        //Map<String, float[][]> w = loadSafetensors(Paths.get(modelDir, "arith_mul_tool.safetensors").toString());
        Model model = new Model(cfg, w);

        // Diagnostic: print first few values of key tensors so you can compare loaders
        //printWeightStats(w);
        //dumpRawSafetensors(Paths.get(modelDir, "model.safetensors").toString());
        Random rng = new Random(123);

        // Generation hyperparameters
        final float temperature = 0.8f;
        final float topp = 0.95f;
        final int topK = 50;
        final float repetitionPenalty = 1.1f;
        // arith_mul_tool.safetensors was trained/evaluated with greedy decoding in tool mode.
        final boolean arithModel = new java.io.File(modelDir, "arith_mul_tool.safetensors").exists();

        System.out.println("=== MLX Model Java Inference ===");
        System.out.println("Config: n_layer=" + cfg.nLayer + " n_head=" + cfg.nHead +
                " n_embd=" + cfg.nEmbd + " vocab=" + cfg.vocabSize + " block=" + cfg.blockSize);
        if (arithModel) {
            System.out.println("Mode: arithmetic tool-use (greedy). Enter problems like 347*26 or 111+111 (or 1x1).");
        } else {
            System.out.println("Sampling: temperature=" + temperature + " top_p=" + topp + " top_k=" + topK +
                    " repetition_penalty=" + repetitionPenalty);
        }
        System.out.println("Type a prompt (or 'quit' to exit):\n");

        Scanner sc = new Scanner(System.in);
        while (true) {
            System.out.print("prompt> ");
            if (!sc.hasNextLine()) break;
            String prompt = sc.nextLine().trim();
            if (prompt.isEmpty()) continue;
            if (prompt.equalsIgnoreCase("quit") || prompt.equalsIgnoreCase("exit")) break;

            String text;
            if (arithModel) {
                text = askTool(model, cfg, prompt);
            } else {
                byte[] start = prompt.getBytes(java.nio.charset.StandardCharsets.UTF_8);
                int[] generated = new int[start.length];
                for (int i = 0; i < start.length; i++) generated[i] = start[i] & 0xFF;
                int maxNew = 200;
                for (int step = 0; step < maxNew; step++) {
                    int windowStart = Math.max(0, generated.length - cfg.blockSize);
                    int[] window = Arrays.copyOfRange(generated, windowStart, generated.length);
                    float[][] logits = model.forward(window);
                    float[] last = logits[logits.length - 1];
                    int next = model.sample(last, temperature, topK, topp, repetitionPenalty, generated, generated.length, rng);
                    int[] tmp = new int[generated.length + 1];
                    System.arraycopy(generated, 0, tmp, 0, generated.length);
                    tmp[generated.length] = next;
                    generated = tmp;
                    // Early stop on paragraph break ("\n\n"), matching Python stop_at=b"\n\n"
                    if (generated.length >= 2
                            && generated[generated.length - 2] == '\n'
                            && generated[generated.length - 1] == '\n') {
                        break;
                    }
                }
                text = new String(toBytes(generated), java.nio.charset.StandardCharsets.UTF_8);
            }
            System.out.println("model> " + text + "\n");
        }
        System.out.println("Goodbye.");
    }

    static byte[] toBytes(int[] ints) {
        byte[] b = new byte[ints.length];
        for (int i = 0; i < ints.length; i++) b[i] = (byte) ints[i];
        return b;
    }

    // ---------------- Arithmetic tool-use mode (matches cot_arith.py) ----------------

    static String askTool(Model model, GPTConfig cfg, String question) {
        String normalized = normalizeQuestion(question);
        if (normalized == null) {
            return "enter two whole numbers with * or +, like 347*26 (or 1x1)";
        }
        String op = normalized.contains("*") ? "*" : "+";
        String[] parts = normalized.split(op.equals("*") ? "\\*" : "\\+");
        String a = parts[0], b = parts[1];
        String prompt = "Q: " + a + op + b + "=\n";
        byte[] written = generateUntil(model, cfg, prompt.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                "</cmd>\n".getBytes(java.nio.charset.StandardCharsets.UTF_8), 60, true);
        String text = new String(written, java.nio.charset.StandardCharsets.UTF_8);
        byte[] context = concat(prompt.getBytes(java.nio.charset.StandardCharsets.UTF_8), written);
        if (text.startsWith("<cmd>") && text.endsWith("</cmd>\n")) {
            String command = text.substring("<cmd>".length(), text.length() - "</cmd>\n".length());
            String result = runExprTool(command);
            byte[] toolOut = ("<out>" + result + "</out>\n").getBytes(java.nio.charset.StandardCharsets.UTF_8);
            context = concat(context, toolOut);
            written = concat(written, toolOut);
            byte[] answer = generateUntil(model, cfg, context,
                    "A: ".getBytes(java.nio.charset.StandardCharsets.UTF_8), 600, true);
            context = concat(context, answer);
            written = concat(written, answer);
            byte[] line = generateUntil(model, cfg, context,
                    "\n".getBytes(java.nio.charset.StandardCharsets.UTF_8), 20, true);
            written = concat(written, line);
        }
        return prompt + new String(written, java.nio.charset.StandardCharsets.UTF_8);
    }

    static String normalizeQuestion(String q) {
        q = q.trim().replace(" ", "");
        // accept "1x1" / "347×26" forms
        q = q.replace('x', '*').replace('X', '*').replace('×', '*');
        if (!q.matches("\\d+[+*]\\d+")) return null;
        return q;
    }

    static byte[] generateUntil(Model model, GPTConfig cfg, byte[] context, byte[] stop, int limit, boolean greedy) {
        byte[] written = new byte[0];
        while (!endsWith(written, stop) && written.length < limit) {
            int[] input = toInts(concat(context, written));
            int windowStart = Math.max(0, input.length - cfg.blockSize);
            int[] window = Arrays.copyOfRange(input, windowStart, input.length);
            float[][] logits = model.forward(window);
            float[] last = logits[logits.length - 1];
            int next;
            if (greedy) {
                next = argmax(last);
            } else {
                // not used for tool mode, but keep available
                next = argmax(last);
            }
            written = appendByte(written, (byte) next);
        }
        return written;
    }

    static int argmax(float[] v) {
        int best = 0;
        for (int i = 1; i < v.length; i++) if (v[i] > v[best]) best = i;
        return best;
    }

    static int[] toInts(byte[] b) {
        int[] out = new int[b.length];
        for (int i = 0; i < b.length; i++) out[i] = b[i] & 0xFF;
        return out;
    }

    static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    static byte[] appendByte(byte[] a, byte b) {
        byte[] out = Arrays.copyOf(a, a.length + 1);
        out[a.length] = b;
        return out;
    }

    static boolean endsWith(byte[] haystack, byte[] needle) {
        if (needle.length == 0 || haystack.length < needle.length) return needle.length == 0;
        int off = haystack.length - needle.length;
        for (int i = 0; i < needle.length; i++) if (haystack[off + i] != needle[i]) return false;
        return true;
    }

    // Runs only "expr A + B" or "expr A \* B" with whole numbers of up to 9 digits (no shell).
    static String runExprTool(String command) {
        if (command == null) return "error: cannot parse command";
        String cmd = command.trim();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^expr\\s+(\\d{1,9})\\s*([+*])\\s*(\\d{1,9})$").matcher(cmd);
        if (!m.matches()) {
            // allow literal backslash-asterisk as emitted by model: "expr A \* B"
            m = java.util.regex.Pattern.compile("^expr\\s+(\\d{1,9})\\s*(\\\\\\*|[+])\\s*(\\d{1,9})$").matcher(cmd);
            if (!m.matches()) return "error: only 'expr A + B' or 'expr A \\* B' is allowed";
        }
        long a = Long.parseLong(m.group(1));
        String op = m.group(2);
        // group 3 in second pattern, group 3 in first too
        long b = Long.parseLong(m.group(m.groupCount()));
        long result = op.contains("*") ? (a * b) : (a + b);
        return String.valueOf(result);
    }

    // Diagnostic: print first 6 values of key tensors to compare loaders
    static void printWeightStats(Map<String, float[][]> w) {
        String[] keys = {"wte.weight", "lm_head.weight",
                "blocks.0.attn.c_attn.weight", "blocks.0.mlp.c_fc.weight"};
        for (String k : keys) {
            float[][] m = w.get(k);
            if (m == null) {
                System.out.println("MISSING tensor: " + k);
                continue;
            }
            System.out.print(k + " [" + m.length + "x" + m[0].length + "] row0[:6]= ");
            for (int j = 0; j < Math.min(6, m[0].length); j++) {
                System.out.printf("%.6f ", m[0][j]);
            }
            System.out.println();
        }
    }

    // Diagnostic: re-read raw bytes at each tensor's data_offset and print first 4 floats
    static void dumpRawSafetensors(String path) throws Exception {
        try (FileChannel ch = FileChannel.open(Paths.get(path))) {
            ByteBuffer lenBuf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
            readFully(ch, lenBuf);
            lenBuf.flip();
            long headerLen = lenBuf.getLong();
            ByteBuffer headerBuf = ByteBuffer.allocate((int) headerLen).order(ByteOrder.LITTLE_ENDIAN);
            readFully(ch, headerBuf);
            headerBuf.flip();
            String headerJson = StandardCharsets.UTF_8.decode(headerBuf).toString();
            Map<String, Object> header = (Map<String, Object>) new Json(headerJson).parse();
            // Data section starts right after the 8-byte length prefix + JSON header.
            long dataSectionStart = 8 + headerLen;
            for (Map.Entry<String, Object> e : header.entrySet()) {
                String name = e.getKey();
                if (name.equals("__metadata__")) continue;
                @SuppressWarnings("unchecked")
                Map<String, Object> info = (Map<String, Object>) e.getValue();
                @SuppressWarnings("unchecked")
                List<Object> offsets = (List<Object>) info.get("data_offsets");
                long start = dataSectionStart + ((Number) offsets.get(0)).longValue();
                long end = dataSectionStart + ((Number) offsets.get(1)).longValue();
                long nBytes = end - start;
                ch.position(start);
                ByteBuffer data = ByteBuffer.allocate((int) Math.min(nBytes, 16)).order(ByteOrder.LITTLE_ENDIAN);
                readFully(ch, data);
                data.flip();
                System.out.print(name + " offsets=[" + start + "," + end + "] nBytes=" + nBytes +
                        " raw[:4]=");
                for (int i = 0; i < 4 && data.hasRemaining(); i++) {
                    System.out.printf("%.6f ", data.getFloat());
                }
                System.out.println();
            }
        }
    }
    // Fix the placeholder typo above: remove stray '4C' line.
}
