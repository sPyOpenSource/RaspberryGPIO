package com.llama4j;

import java.lang.foreign.MemorySegment;
import java.nio.ByteOrder;
import jdk.incubator.vector.IntVector;
import jdk.incubator.vector.FloatVector;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

public final class Q6_KFloatTensor extends FloatTensor {
    private static final ThreadLocal<float[]> BLOCK_TMP = ThreadLocal.withInitial(() -> new float[256]);

    final int size;
    final MemorySegment memorySegment;

    public Q6_KFloatTensor(int size, MemorySegment memorySegment) {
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
    public GGMLType type() { return GGMLType.Q6_K; }

    @Override
    public float getFloat(int index) {
        assert 0 <= index && index < size;
        final int blockSize = 256;
        final int typeSize = 210;
        int block = index / blockSize;
        int within = index % blockSize;
        long off = (long) block * typeSize;
        long qlOff = off;
        long qhOff = off + 128;
        long scOff = off + 192;
        float d = Float.float16ToFloat(readShort(memorySegment, off + 208));

        int half = (within / 128) * 128;
        int withinHalf = within % 128;
        int row = withinHalf / 32;
        int l = withinHalf % 32;
        int is = l / 16;

        long qlBase = qlOff + half / 2;
        long qhBase = qhOff + half / 4;
        long scBase = scOff + half / 16;

        int ql0 = Byte.toUnsignedInt(readByte(memorySegment, qlBase + l));
        int ql32 = Byte.toUnsignedInt(readByte(memorySegment, qlBase + l + 32));
        int qh = Byte.toUnsignedInt(readByte(memorySegment, qhBase + l));

        int q;
        int sc;
        switch (row) {
            case 0 -> { q = (ql0 & 0xF) | (((qh >>> 0) & 3) << 4); sc = (byte) readByte(memorySegment, scBase + is); }
            case 1 -> { q = (ql32 & 0xF) | (((qh >>> 2) & 3) << 4); sc = (byte) readByte(memorySegment, scBase + is + 2); }
            case 2 -> { q = (ql0 >>> 4) | (((qh >>> 4) & 3) << 4); sc = (byte) readByte(memorySegment, scBase + is + 4); }
            default -> { q = (ql32 >>> 4) | (((qh >>> 6) & 3) << 4); sc = (byte) readByte(memorySegment, scBase + is + 6); }
        }
        return d * sc * (q - 32);
    }

    private void dequantizeBlock(int blockIndex, float[] dst, int dstOffset) {
        final int typeSize = 210;
        long off = (long) blockIndex * typeSize;
        long qlOff = off;
        long qhOff = off + 128;
        long scOff = off + 192;
        float d = Float.float16ToFloat(readShort(memorySegment, off + 208));

        for (int n = 0; n < 256; n += 128) {
            int yBase = dstOffset + n;
            long qlBase = qlOff + (n / 2);
            long qhBase = qhOff + (n / 4);
            long scBase = scOff + (n / 16);
            for (int l = 0; l < 32; l++) {
                int is = l / 16;
                int ql0 = Byte.toUnsignedInt(readByte(memorySegment, qlBase + l));
                int ql32 = Byte.toUnsignedInt(readByte(memorySegment, qlBase + l + 32));
                int qh = Byte.toUnsignedInt(readByte(memorySegment, qhBase + l));

                int q1 = (ql0 & 0xF) | (((qh) & 3) << 4);
                int q2 = (ql32 & 0xF) | (((qh >>> 2) & 3) << 4);
                int q3 = (ql0 >>> 4) | (((qh >>> 4) & 3) << 4);
                int q4 = (ql32 >>> 4) | (((qh >>> 6) & 3) << 4);

                int sc1 = (byte) readByte(memorySegment, scBase + is);
                int sc2 = (byte) readByte(memorySegment, scBase + is + 2);
                int sc3 = (byte) readByte(memorySegment, scBase + is + 4);
                int sc4 = (byte) readByte(memorySegment, scBase + is + 6);

                dst[yBase + l] = d * sc1 * (q1 - 32);
                dst[yBase + l + 32] = d * sc2 * (q2 - 32);
                dst[yBase + l + 64] = d * sc3 * (q3 - 32);
                dst[yBase + l + 96] = d * sc4 * (q4 - 32);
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

    private static final boolean NEEDS_SUMS = false;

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
     * Dot product of weight row {@code row} with x, where xt = interleave4(x).
     * Block layout (210 bytes): ql[128], qh[64], scales[16] (int8), d (f16).
     * Each run of 16 consecutive weights shares one scale.
     */
    private float rowDot(int row, float[] xt, float[] xs, int n) {
        final MemorySegment seg = memorySegment;
        FloatVector acc = FloatVector.zero(F_SPECIES);
        long off = (long) row * (n >>> 8) * 210;
        for (int xo = 0; xo < n; xo += 256, off += 210) {
            float d = Float.float16ToFloat(readShort(seg, off + 208));
            for (int h = 0; h < 2; h++) {
                long qlBase = off + (h << 6);
                long qhBase = off + 128 + (h << 5);
                long scBase = off + 192 + (h << 3);
                int xh = xo + (h << 7);
                for (int c = 0; c < 32; c += 16) {
                    IntVector ql0 = IntVector.fromMemorySegment(I_SPECIES, seg, qlBase + c, ByteOrder.LITTLE_ENDIAN);
                    IntVector ql32 = IntVector.fromMemorySegment(I_SPECIES, seg, qlBase + c + 32, ByteOrder.LITTLE_ENDIAN);
                    IntVector qh = IntVector.fromMemorySegment(I_SPECIES, seg, qhBase + c, ByteOrder.LITTLE_ENDIAN);
                    // Four 6-bit values per byte position (0..63), packed 4 per int lane.
                    IntVector q1 = ql0.and(0x0F0F0F0F)
                            .or(qh.and(0x03030303).lanewise(VectorOperators.LSHL, 4));
                    IntVector q2 = ql32.and(0x0F0F0F0F)
                            .or(qh.lanewise(VectorOperators.LSHR, 2).and(0x03030303).lanewise(VectorOperators.LSHL, 4));
                    IntVector q3 = ql0.lanewise(VectorOperators.LSHR, 4).and(0x0F0F0F0F)
                            .or(qh.lanewise(VectorOperators.LSHR, 4).and(0x03030303).lanewise(VectorOperators.LSHL, 4));
                    IntVector q4 = ql32.lanewise(VectorOperators.LSHR, 4).and(0x0F0F0F0F)
                            .or(qh.lanewise(VectorOperators.LSHR, 6).and(0x03030303).lanewise(VectorOperators.LSHL, 4));

                    long sc = scBase + (c >>> 4);
                    int xb = xh + c;
                    acc = dot16(q1, xt, xb).fma(FloatVector.broadcast(F_SPECIES, d * readByte(seg, sc)), acc);
                    acc = dot16(q2, xt, xb + 32).fma(FloatVector.broadcast(F_SPECIES, d * readByte(seg, sc + 2)), acc);
                    acc = dot16(q3, xt, xb + 64).fma(FloatVector.broadcast(F_SPECIES, d * readByte(seg, sc + 4)), acc);
                    acc = dot16(q4, xt, xb + 96).fma(FloatVector.broadcast(F_SPECIES, d * readByte(seg, sc + 6)), acc);
                }
            }
        }
        return acc.reduceLanes(VectorOperators.ADD);
    }

    /** Lanes sum to sum_{i<16} (q[i] - 32) * x[i], with q packed 4 bytes per int lane and xt interleaved. */
    private static FloatVector dot16(IntVector q, float[] xt, int off) {
        var p0 = ((FloatVector) q.and(0xFF).sub(32).convert(VectorOperators.I2F, 0)).mul(FloatVector.fromArray(F_SPECIES, xt, off));
        var p1 = ((FloatVector) q.lanewise(VectorOperators.LSHR, 8).and(0xFF).sub(32).convert(VectorOperators.I2F, 0)).mul(FloatVector.fromArray(F_SPECIES, xt, off + 4));
        var p2 = ((FloatVector) q.lanewise(VectorOperators.LSHR, 16).and(0xFF).sub(32).convert(VectorOperators.I2F, 0)).mul(FloatVector.fromArray(F_SPECIES, xt, off + 8));
        var p3 = ((FloatVector) q.lanewise(VectorOperators.LSHR, 24).sub(32).convert(VectorOperators.I2F, 0)).mul(FloatVector.fromArray(F_SPECIES, xt, off + 12));
        return p0.add(p1).add(p2.add(p3));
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
            for (int i = 0; i < len; i++) s += a[aOff + i] * b[bOff + i];
            return s;
        }
        int i = 0;
        FloatVector acc = FloatVector.zero(F_SPECIES);
        int upper = F_SPECIES.loopBound(len);
        for (; i < upper; i += F_SPECIES.length()) {
            acc = FloatVector.fromArray(F_SPECIES, a, aOff + i).fma(FloatVector.fromArray(F_SPECIES, b, bOff + i), acc);
        }
        float res = acc.reduceLanes(VectorOperators.ADD);
        for (; i < len; i++) res += a[aOff + i] * b[bOff + i];
        return res;
    }
}
