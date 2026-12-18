package com.llama4j;

import java.lang.foreign.MemorySegment;
import java.nio.ByteOrder;
import jdk.incubator.vector.IntVector;
import jdk.incubator.vector.FloatVector;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

public final class Q4_KFloatTensor extends FloatTensor {
    private static final ThreadLocal<float[]> BLOCK_TMP = ThreadLocal.withInitial(() -> new float[256]);

    final int size;
    final MemorySegment memorySegment;

    public Q4_KFloatTensor(int size, MemorySegment memorySegment) {
        this.size = size;
        this.memorySegment = memorySegment;
    }

    @Override
    int size() { return size; }

    @Override
    public void setFloat(int index, float value) { throw new UnsupportedOperationException("setFloat"); }

    @Override
    FloatVector getFloatVector(VectorSpecies<Float> species, int index) { throw new UnsupportedOperationException("getFloatVector"); }

    @Override
    public GGMLType type() { return GGMLType.Q4_K; }

    private static int scale(MemorySegment seg, long scalesOffset, int j) {
        if (j < 4) {
            return Byte.toUnsignedInt(readByte(seg, scalesOffset + j)) & 63;
        }
        int b1 = Byte.toUnsignedInt(readByte(seg, scalesOffset + j + 4));
        int b2 = Byte.toUnsignedInt(readByte(seg, scalesOffset + j - 4));
        return (b1 & 0xF) | ((b2 >>> 6) << 4);
    }

    private static int min(MemorySegment seg, long scalesOffset, int j) {
        if (j < 4) {
            return Byte.toUnsignedInt(readByte(seg, scalesOffset + j + 4)) & 63;
        }
        int b1 = Byte.toUnsignedInt(readByte(seg, scalesOffset + j + 4));
        int b2 = Byte.toUnsignedInt(readByte(seg, scalesOffset + j));
        return (b1 >>> 4) | ((b2 >>> 6) << 4);
    }

    @Override
    public float getFloat(int index) {
        assert 0 <= index && index < size;
        final int blockSize = 256;
        final int typeSize = 144;
        int block = index / blockSize;
        int within = index % blockSize;
        long off = (long) block * typeSize;
        float d = Float.float16ToFloat(readShort(memorySegment, off));
        float dmin = Float.float16ToFloat(readShort(memorySegment, off + 2));
        long scalesOff = off + 4;
        long qsOff = off + 16;

        int chunk = within >> 6;
        int inChunk = within & 63;
        int is = chunk * 2;
        int qByte = Byte.toUnsignedInt(readByte(memorySegment, qsOff + (chunk << 5) + (inChunk & 31)));
        if (inChunk < 32) {
            int q = qByte & 0xF;
            return d * scale(memorySegment, scalesOff, is) * q - dmin * min(memorySegment, scalesOff, is);
        } else {
            int q = qByte >>> 4;
            return d * scale(memorySegment, scalesOff, is + 1) * q - dmin * min(memorySegment, scalesOff, is + 1);
        }
    }

    private void dequantizeBlock(int blockIndex, float[] dst, int dstOffset) {
        final int typeSize = 144;
        long off = (long) blockIndex * typeSize;
        float d = Float.float16ToFloat(readShort(memorySegment, off));
        float dmin = Float.float16ToFloat(readShort(memorySegment, off + 2));
        long scalesOff = off + 4;
        long qsOff = off + 16;
        int is = 0;
        for (int j = 0; j < 4; j++) {
            int sc1 = scale(memorySegment, scalesOff, is);
            int m1 = min(memorySegment, scalesOff, is);
            is++;
            int sc2 = scale(memorySegment, scalesOff, is);
            int m2 = min(memorySegment, scalesOff, is);
            is++;
            long qBase = qsOff + (j << 5);
            int yOff = dstOffset + (j << 6);
            float d1 = d * sc1;
            float dm1 = dmin * m1;
            float d2 = d * sc2;
            float dm2 = dmin * m2;
            for (int l = 0; l < 32; l++) {
                int q = Byte.toUnsignedInt(readByte(memorySegment, qBase + l));
                dst[yOff + l] = d1 * (q & 0xF) - dm1;
                dst[yOff + l + 32] = d2 * (q >>> 4) - dm2;
            }
        }
    }

    @Override
    public float dot(int thisOffset, FloatTensor that, int thatOffset, int size) {
        if (!(that instanceof ArrayFloatTensor aft)) {
            return FloatTensor.scalarDot(this, thisOffset, that, thatOffset, size);
        }
        return blockDot(aft, thisOffset, thatOffset, size);
    }

    private static final boolean NEEDS_SUMS = true;

    @Override
    void matmul(FloatTensor that, FloatTensor out, int dim0, int dim1) {
        if (!kQuantMatmul(this::rowDot, NEEDS_SUMS, 1, new FloatTensor[]{that}, new FloatTensor[]{out}, dim0, dim1)) {
            super.matmul(that, out, dim0, dim1);
        }
    }

    @Override
    void matmul(int context, FloatTensor[] that, FloatTensor[] out, int dim0, int dim1) {
        if (!kQuantMatmul(this::rowDot, NEEDS_SUMS, context, that, out, dim0, dim1)) {
            super.matmul(context, that, out, dim0, dim1);
        }
    }

    /**
     * Dot product of weight row {@code row} with x, where xt = interleave4(x) and xs = sums32(x).
     * Block layout (144 bytes): d (f16), dmin (f16), scales[12], qs[128].
     * Weight = d*sc*q - dmin*m, so the dmin*m part is applied once per 32 values using xs.
     */
    private float rowDot(int row, float[] xt, float[] xs, int n) {
        final MemorySegment seg = memorySegment;
        FloatVector acc = FloatVector.zero(F_SPECIES);
        float minSum = 0f;
        long off = (long) row * (n >>> 8) * 144;
        for (int xo = 0; xo < n; xo += 256, off += 144) {
            float d = Float.float16ToFloat(readShort(seg, off));
            float dmin = Float.float16ToFloat(readShort(seg, off + 2));
            long scalesOff = off + 4;
            long qsOff = off + 16;
            for (int j = 0; j < 4; j++) {
                int is = j << 1;
                int sub = (xo >>> 5) + is;
                minSum += dmin * (min(seg, scalesOff, is) * xs[sub] + min(seg, scalesOff, is + 1) * xs[sub + 1]);
                long qBase = qsOff + (j << 5);
                int xLo = xo + (j << 6);
                int xHi = xLo + 32;
                FloatVector pLo = FloatVector.zero(F_SPECIES);
                FloatVector pHi = FloatVector.zero(F_SPECIES);
                for (int g = 0; g < 32; g += 16) {
                    IntVector v = IntVector.fromMemorySegment(I_SPECIES, seg, qBase + g, ByteOrder.LITTLE_ENDIAN);
                    IntVector lo = v.and(0x0F0F0F0F);
                    IntVector hi = v.lanewise(VectorOperators.LSHR, 4).and(0x0F0F0F0F);
                    int a = xLo + g;
                    int b = xHi + g;
                    pLo = toFloat(lo.and(0xFF)).fma(FloatVector.fromArray(F_SPECIES, xt, a), pLo);
                    pHi = toFloat(hi.and(0xFF)).fma(FloatVector.fromArray(F_SPECIES, xt, b), pHi);
                    pLo = toFloat(lo.lanewise(VectorOperators.LSHR, 8).and(0xFF)).fma(FloatVector.fromArray(F_SPECIES, xt, a + 4), pLo);
                    pHi = toFloat(hi.lanewise(VectorOperators.LSHR, 8).and(0xFF)).fma(FloatVector.fromArray(F_SPECIES, xt, b + 4), pHi);
                    pLo = toFloat(lo.lanewise(VectorOperators.LSHR, 16).and(0xFF)).fma(FloatVector.fromArray(F_SPECIES, xt, a + 8), pLo);
                    pHi = toFloat(hi.lanewise(VectorOperators.LSHR, 16).and(0xFF)).fma(FloatVector.fromArray(F_SPECIES, xt, b + 8), pHi);
                    pLo = toFloat(lo.lanewise(VectorOperators.LSHR, 24)).fma(FloatVector.fromArray(F_SPECIES, xt, a + 12), pLo);
                    pHi = toFloat(hi.lanewise(VectorOperators.LSHR, 24)).fma(FloatVector.fromArray(F_SPECIES, xt, b + 12), pHi);
                }
                acc = pLo.fma(FloatVector.broadcast(F_SPECIES, d * scale(seg, scalesOff, is)), acc);
                acc = pHi.fma(FloatVector.broadcast(F_SPECIES, d * scale(seg, scalesOff, is + 1)), acc);
            }
        }
        return acc.reduceLanes(VectorOperators.ADD) - minSum;
    }

    private static FloatVector toFloat(IntVector v) {
        return (FloatVector) v.convert(VectorOperators.I2F, 0);
    }

    private float blockDot(ArrayFloatTensor aft, int thisOffset, int thatOffset, int size) {
        final int blockSize = 256;
        float[] b = aft.values;
        float result = 0f;
        int idx = 0;
        float[] tmp = BLOCK_TMP.get();
        while (idx < size) {
            int global = thisOffset + idx;
            int block = global / blockSize;
            int within = global % blockSize;
            dequantizeBlock(block, tmp, 0);
            int take = Math.min(size - idx, blockSize - within);
            result += dotArrays(tmp, within, b, thatOffset + idx, take);
            idx += take;
        }
        return result;
    }

    private static float dotArrays(float[] a, int aOff, float[] b, int bOff, int len) {
        if (!USE_VECTOR_API) {
            float s = 0f;
            for (int i = 0; i < len; i++) {
                s += a[aOff + i] * b[bOff + i];
            }
            return s;
        }
        int i = 0;
        FloatVector acc = FloatVector.zero(F_SPECIES);
        int upper = F_SPECIES.loopBound(len);
        for (; i < upper; i += F_SPECIES.length()) {
            FloatVector va = FloatVector.fromArray(F_SPECIES, a, aOff + i);
            FloatVector vb = FloatVector.fromArray(F_SPECIES, b, bOff + i);
            acc = va.fma(vb, acc);
        }
        float res = acc.reduceLanes(VectorOperators.ADD);
        for (; i < len; i++) {
            res += a[aOff + i] * b[bOff + i];
        }
        return res;
    }
}
