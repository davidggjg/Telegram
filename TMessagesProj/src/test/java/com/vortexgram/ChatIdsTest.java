package com.vortexgram;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class ChatIdsTest {

    @Test
    public void asTheServerCountsThem() {
        assertEquals(1234567890L, ChatIds.of(1234567890L, true, false));
        assertEquals(55L, ChatIds.of(55L, false, false));
    }

    @Test
    public void asBotsWriteThem() {
        assertEquals(-1001234567890L, ChatIds.of(1234567890L, true, true));
        assertEquals(-55L, ChatIds.of(55L, false, true));
    }
}
