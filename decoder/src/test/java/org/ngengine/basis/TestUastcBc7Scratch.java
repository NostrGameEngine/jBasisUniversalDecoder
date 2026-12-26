package org.ngengine.basis;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

public final class TestUastcBc7Scratch {
    private static final int[] PREFIX = {1, 0x35, 0x1d, 3, 0x13, 0x0b, 0x1b, 7, 0x17, 0x0f,
            2, 0, 6, 0x1f, 0x0d, 5, 0x15, 0x25, 9};

    // Each ordered pair crosses a block boundary. In particular mode 8 (solid)
    // can follow a rotated dual-plane block with nonzero alpha selectors.
    private static byte[] image(int seed) {
        Random random = new Random(seed);
        byte[] image = new byte[32 * PREFIX.length * PREFIX.length];
        random.nextBytes(image);
        int pos = 0;
        for (int first : PREFIX) {
            for (int second : PREFIX) {
                for (int code : new int[] {first, second}) {
                    image[pos] = (byte) code;
                    if (code != PREFIX[8]) {
                        // Select a valid common partition for all multi-subset modes.
                        Arrays.fill(image, pos + 2, pos + 5, (byte) 0);
                    }
                    pos += 16;
                }
            }
        }
        return image;
    }

    private static byte[] separate(byte[] input) {
        byte[] output = new byte[input.length];
        for (int i = 0; i < input.length; i += 16) {
            byte[] block = Arrays.copyOfRange(input, i, i + 16);
            System.arraycopy(UastcLdrAstcTranscoder.transcodeToBc7(block, 4, 4), 0, output, i, 16);
        }
        return output;
    }

    private static byte[] decode(byte[] input) {
        // Odd dimensions exercise the rounded block count in both directions.
        return UastcLdrAstcTranscoder.transcodeToBc7(input, 4 * PREFIX.length - 1, 8 * PREFIX.length - 2);
    }

    @Test
    public void adjacentBlocksNeverShareState() {
        for (int seed = 0; seed < 8; seed++) {
            byte[] input = image(seed);
            byte[] original = input.clone();
            assertArrayEquals(separate(input), decode(input));
            assertArrayEquals(original, input);
        }
    }

    @Test
    public void repeatedBlocksStopAtTheFirstDifferentByte() {
        byte[] input = new byte[16 * 1024];
        byte[] block = Arrays.copyOf(image(201), 16);
        for (int i = 0; i < 1024; i++) {
            if (i % 31 == 0) {
                block[15] ^= (byte) 0x80;
            }
            System.arraycopy(block, 0, input, 16 * i, 16);
        }
        assertArrayEquals(separate(input), UastcLdrAstcTranscoder.transcodeToBc7(input, 128, 128));
    }

    @Test
    public void invalidModeInsideImageDoesNotAffectNextDecode() {
        byte[] input = image(912);
        byte[] damaged = input.clone();
        damaged[damaged.length - 16] = 0x45;
        BasisDecodeException error = assertThrows(BasisDecodeException.class, () -> decode(damaged));
        assertEquals("Invalid UASTC mode", error.getMessage());
        assertArrayEquals(separate(input), decode(input));
    }

    @Test
    public void simultaneousImagesHaveIndependentWriters() throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(4);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<?>> tasks = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                byte[] input = image(i + 100);
                byte[] expected = separate(input);
                tasks.add(workers.submit(() -> {
                    start.await();
                    for (int repeat = 0; repeat < 20; repeat++) {
                        assertArrayEquals(expected, decode(input));
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> task : tasks) {
                task.get(30, TimeUnit.SECONDS);
            }
        } finally {
            workers.shutdownNow();
            assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS));
        }
    }
}
