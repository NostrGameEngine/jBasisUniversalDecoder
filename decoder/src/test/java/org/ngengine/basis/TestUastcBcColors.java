package org.ngengine.basis;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

public final class TestUastcBcColors {
    // Each ordered mode pair appears at a block boundary. Preserve the random
    // selector hints, and choose valid indices for the restricted partitions.
    private static final int[] PREFIX = {1, 0x35, 0x1d, 3, 0x13, 0x0b, 0x1b, 7, 0x17, 0x0f,
            2, 0, 6, 0x1f, 0x0d, 5, 0x15, 0x25, 9};
    private static final int[] BITS = {4, 6, 5, 5, 5, 5, 5, 5, 5, 5, 3, 2, 3, 5, 5, 7, 6, 6, 4};
    private static final int WIDTH = 4 * PREFIX.length - 1;
    private static final int HEIGHT = 8 * PREFIX.length - 2;

    private static byte[] image(int seed) {
        Random random = new Random(seed);
        byte[] image = new byte[32 * PREFIX.length * PREFIX.length];
        random.nextBytes(image);
        int pos = 0;
        for (int first = 0; first < PREFIX.length; first++) {
            for (int second = 0; second < PREFIX.length; second++) {
                for (int mode : new int[] {first, second}) {
                    int mask = (1 << BITS[mode]) - 1;
                    image[pos] = (byte) ((image[pos] & ~mask) | PREFIX[mode]);
                    if (mode == 2 || mode == 3 || mode == 4 || mode == 7 || mode == 9 || mode == 16) {
                        int start = BITS[mode] + (mode >= 9 ? 23 : 15);
                        int partition = random.nextInt(mode == 3 ? 11 : mode == 7 ? 19 : 30);
                        for (int i = 0; i < (mode == 3 ? 4 : 5); i++) {
                            int index = pos + (start + i) / 8;
                            int bit = (start + i) % 8;
                            int value = ((partition >>> i) & 1) << bit;
                            image[index] = (byte) ((image[index] & ~(1 << bit)) | value);
                        }
                    }
                    pos += 16;
                }
            }
        }
        return image;
    }

    @Test
    public void colorAndAlphaMatchPreviousWriterAcrossAllModes() throws Exception {
        MessageDigest one = MessageDigest.getInstance("SHA-256");
        MessageDigest three = MessageDigest.getInstance("SHA-256");
        for (int seed = 0; seed < 16; seed++) {
            byte[] data = image(seed);
            byte[] copy = data.clone();
            byte[] bc1 = UastcLdrAstcTranscoder.transcodeToBc1(data, WIDTH, HEIGHT);
            byte[] bc3 = UastcLdrAstcTranscoder.transcodeToBc3(data, WIDTH, HEIGHT);
            one.update(bc1);
            three.update(bc3);
            assertArrayEquals(copy, data);
            assertEquals(data.length, bc3.length);
            assertEquals(data.length / 2, bc1.length);
            for (int offset = 0; offset < bc3.length; offset += 16) {
                int dst = offset / 2;
                assertTrue(Arrays.equals(bc3, offset + 8, offset + 16, bc1, dst, dst + 8));
            }
        }
        // Recorded independently with the pre-scratch decoder and 4346cf75.
        assertEquals("C8IMRFyJXtKYrkhwX7Ro9sL8cscy5f549/q4n8rJSP8=",
                Base64.getEncoder().encodeToString(one.digest()));
        assertEquals("mdmy79v1Wp7CMjWUlbyckP/MG/UePitxSqEzyEE9LT4=",
                Base64.getEncoder().encodeToString(three.digest()));
    }

    @Test
    public void repeatedBlocksIncludeTheLastSourceByteAndBothAlphaStates() {
        byte[] input = new byte[16 * 1024];
        byte[] one = new byte[input.length / 2];
        byte[] three = new byte[input.length];
        byte[] block = new byte[16];
        Random random = new Random(932);
        int[] modes = {8, 11, 0};
        for (int i = 0; i < 1024; i++) {
            if (i % 31 == 0) {
                random.nextBytes(block);
                block[0] = (byte) PREFIX[modes[(i / 31) % modes.length]];
            }
            if (i % 7 == 0) {
                block[15] ^= (byte) 0x80;
            }
            System.arraycopy(block, 0, input, 16 * i, 16);
            System.arraycopy(UastcLdrAstcTranscoder.transcodeToBc1(block, 4, 4), 0, one, 8 * i, 8);
            System.arraycopy(UastcLdrAstcTranscoder.transcodeToBc3(block, 4, 4), 0, three, 16 * i, 16);
        }
        assertArrayEquals(one, UastcLdrAstcTranscoder.transcodeToBc1(input, 128, 128));
        assertArrayEquals(three, UastcLdrAstcTranscoder.transcodeToBc3(input, 128, 128));
    }

    @Test
    public void badModesPatternsAndLengthsAreRejectedInsideTheImage() {
        byte[] data = image(19);
        int last = data.length - 16;
        data[last] = 0x45;
        assertRejected(data, "Invalid UASTC mode");
        Arrays.fill(data, last, data.length, (byte) 0xff);
        data[last] = 0x1d;
        assertRejected(data, "Invalid UASTC 2-subset partition index");
        assertRejected(Arrays.copyOf(data, data.length - 1), "UASTC LDR block data size mismatch");
    }

    private static void assertRejected(byte[] data, String reason) {
        assertEquals(reason, assertThrows(BasisDecodeException.class,
                () -> UastcLdrAstcTranscoder.transcodeToBc1(data, WIDTH, HEIGHT)).getMessage());
        assertEquals(reason, assertThrows(BasisDecodeException.class,
                () -> UastcLdrAstcTranscoder.transcodeToBc3(data, WIDTH, HEIGHT)).getMessage());
    }

    @Test
    public void alphaRoundingMatchesAllSevenThresholdsForEverySpan() {
        int[] translation = {1, 7, 6, 5, 4, 3, 2, 0};
        byte[] rgba = new byte[64];
        byte[] encoded = new byte[8];
        for (int span = 0; span <= 255; span++) {
            int min = 255 - span;
            for (int base = 0; base <= span; base += 14) {
                rgba[3] = (byte) min;
                rgba[7] = (byte) 255;
                for (int i = 2; i < 16; i++) {
                    rgba[4 * i + 3] = (byte) Math.min(255, min + base + i - 2);
                }
                Bc4LdrBlockPacker.packRgbaBlockChannel(encoded, 0, rgba, 3);
                assertEquals(255, Byte.toUnsignedInt(encoded[0]));
                assertEquals(min, Byte.toUnsignedInt(encoded[1]));
                long expected = 0;
                for (int i = 0; i < 16 && span > 0; i++) {
                    int scaled = (Byte.toUnsignedInt(rgba[4 * i + 3]) - min) * 14 + 4;
                    int count = 0;
                    for (int k = 1; k <= 13; k += 2) {
                        if (scaled >= span * k) {
                            count++;
                        }
                    }
                    expected |= (long) translation[count] << (3 * i);
                }
                for (int i = 0; i < 6; i++) {
                    assertEquals((byte) (expected >>> (8 * i)), encoded[2 + i]);
                }
            }
        }
    }

    @Test
    public void simultaneousImagesUseIndependentWorkspaces() throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(4);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<?>> tasks = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                byte[] input = image(i + 100);
                byte[] one = UastcLdrAstcTranscoder.transcodeToBc1(input, WIDTH, HEIGHT);
                byte[] three = UastcLdrAstcTranscoder.transcodeToBc3(input, WIDTH, HEIGHT);
                tasks.add(workers.submit(() -> {
                    start.await();
                    for (int repeat = 0; repeat < 20; repeat++) {
                        assertArrayEquals(one, UastcLdrAstcTranscoder.transcodeToBc1(input, WIDTH, HEIGHT));
                        assertArrayEquals(three, UastcLdrAstcTranscoder.transcodeToBc3(input, WIDTH, HEIGHT));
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
