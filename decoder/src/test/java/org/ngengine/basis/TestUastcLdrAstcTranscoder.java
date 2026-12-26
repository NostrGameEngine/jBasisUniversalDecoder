package org.ngengine.basis;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

public class TestUastcLdrAstcTranscoder {
    @Test
    public void preservesBlockOffsetsAcrossThe512MiBBoundary() {
        int boundary = 1 << 29;
        int[] offsets = {0, boundary - 16, boundary, boundary + 16, 1 << 30, Integer.MAX_VALUE - 31};
        for (int offset : offsets) {
            for (int bit = 0; bit < 128; bit++) {
                long absoluteBit = (long) offset * 8 + bit;
                assertEquals(absoluteBit / 8, UastcLdrAstcTranscoder.blockByteIndex(offset, bit));
            }
        }
    }
}
