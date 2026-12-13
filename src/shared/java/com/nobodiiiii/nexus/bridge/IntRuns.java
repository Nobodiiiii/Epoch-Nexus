package com.nobodiiiii.nexus.bridge;

import java.util.Arrays;

/** Builds palette runs without boxing a pair of Integers for every run. */
final class IntRuns {
    private int[] values = new int[32];
    private int size;

    void append(int id, int count) {
        if (count < 1) throw new IllegalArgumentException("Empty run");
        if (size > 0 && values[size - 2] == id) {
            values[size - 1] += count;
            return;
        }
        if (size == values.length) values = Arrays.copyOf(values, values.length * 2);
        values[size++] = id;
        values[size++] = count;
    }

    int[] toArray() { return Arrays.copyOf(values, size); }
}
