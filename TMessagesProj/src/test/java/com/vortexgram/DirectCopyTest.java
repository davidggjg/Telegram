package com.vortexgram;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class DirectCopyTest {

    @Test
    public void partsCoverTheWholeFile() {
        int part = DirectCopy.PART_SIZE;
        for (long size : new long[]{1, part - 1, part, part + 1, 10L * 1024 * 1024, 2000L * 1024 * 1024 + 7, 4000L * 1024 * 1024}) {
            int count = DirectCopy.partCount(size);
            long sum = 0;
            for (int a = 0; a < count; a++) {
                int length = DirectCopy.partLength(size, a);
                assertEquals(a < count - 1, length == part && sum + length < size);
                sum += length;
            }
            assertEquals(size, sum);
        }
    }

    @Test
    public void readsHowLongToWait() {
        assertEquals(17, DirectCopy.waitSeconds("FLOOD_WAIT_17"));
        assertEquals(3, DirectCopy.waitSeconds("FLOOD_PREMIUM_WAIT_3"));
        assertEquals(-1, DirectCopy.waitSeconds("CHAT_FORWARDS_RESTRICTED"));
        assertEquals(-1, DirectCopy.waitSeconds("FLOOD_WAIT_X"));
    }
}
