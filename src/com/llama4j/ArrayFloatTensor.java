/*
 * Copyright (C) 2025 xuyi
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.llama4j;

import java.util.Arrays;
import jdk.incubator.vector.FloatVector;
import jdk.incubator.vector.VectorOperators;
import jdk.incubator.vector.VectorSpecies;

public final class ArrayFloatTensor extends FloatTensor {

    final float[] values;

    ArrayFloatTensor(float[] values) {
        this.values = values;
    }

    public static FloatTensor allocate(int... dims) {
        int numberOfElements = FloatTensor.numberOfElements(dims);
        return new ArrayFloatTensor(new float[numberOfElements]);
    }

    @Override
    public int size() {
        return values.length;
    }

    @Override
    public float getFloat(int index) {
        return values[index];
    }

    @Override
    public void setFloat(int index, float value) {
        values[index] = value;
    }

    @Override
    public GGMLType type() {
        return GGMLType.F32;
    }

    @Override
    public FloatTensor fillInPlace(int thisOffset, int size, float value) {
        Arrays.fill(values, thisOffset, thisOffset + size, value);
        return this;
    }

    @Override
    float dot(int thisOffset, FloatTensor that, int thatOffset, int size) {
        if (!USE_VECTOR_API || !(that instanceof ArrayFloatTensor other)) {
            return super.dot(thisOffset, that, thatOffset, size);
        }
        float[] a = values;
        float[] b = other.values;
        int len = F_SPECIES.length();
        int i = 0;
        FloatVector acc0 = FloatVector.zero(F_SPECIES);
        FloatVector acc1 = FloatVector.zero(F_SPECIES);
        for (int upper = size - 2 * len; i <= upper; i += 2 * len) {
            acc0 = FloatVector.fromArray(F_SPECIES, a, thisOffset + i).fma(FloatVector.fromArray(F_SPECIES, b, thatOffset + i), acc0);
            acc1 = FloatVector.fromArray(F_SPECIES, a, thisOffset + i + len).fma(FloatVector.fromArray(F_SPECIES, b, thatOffset + i + len), acc1);
        }
        float result = acc0.add(acc1).reduceLanes(VectorOperators.ADD);
        for (; i < size; i++) {
            result += a[thisOffset + i] * b[thatOffset + i];
        }
        return result;
    }

    @Override
    FloatTensor saxpyInPlace(int thisOffset, FloatTensor that, int thatOffset, int size, float a) {
        if (!USE_VECTOR_API || !(that instanceof ArrayFloatTensor other)) {
            return super.saxpyInPlace(thisOffset, that, thatOffset, size, a);
        }
        float[] y = values;
        float[] x = other.values;
        var va = FloatVector.broadcast(F_SPECIES, a);
        int i = 0;
        for (int upper = F_SPECIES.loopBound(size); i < upper; i += F_SPECIES.length()) {
            FloatVector.fromArray(F_SPECIES, x, thatOffset + i)
                    .fma(va, FloatVector.fromArray(F_SPECIES, y, thisOffset + i))
                    .intoArray(y, thisOffset + i);
        }
        for (; i < size; i++) {
            y[thisOffset + i] += a * x[thatOffset + i];
        }
        return this;
    }

    @Override
    public FloatVector getFloatVector(VectorSpecies<Float> species, int index) {
        if (!USE_VECTOR_API) {
            throw new UnsupportedOperationException();
        }
        return FloatVector.fromArray(species, values, index);
    }
    
}
