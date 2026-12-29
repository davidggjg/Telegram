/*
 * This is the source code of VortexGram for Android.
 */
package com.vortexgram;

import java.util.ArrayList;
import java.util.function.ToIntFunction;

/**
 * Asking for the messages that come after one already shown.
 *
 * The server counts from the place of that message. The usual request leaves out the first message from there on,
 * taking it for the shown one. When the shown message was deleted, that place belongs to the next message, which is
 * then skipped, while the range is written down as complete and never asked for again. So one more is requested, and
 * the shown message is recognized by its id instead of by its place.
 */
public final class HistoryPages {

    private HistoryPages() {
    }

    /** The limit to go with an offset of {@code -count - 1}. */
    public static int newerLimit(int shownId, int count) {
        return shownId > 0 ? count + 1 : count;
    }

    /** @param messages newest first; at most {@code count} of those right after {@code shownId} are left in it */
    public static <T> void trimNewer(ArrayList<T> messages, ToIntFunction<T> id, int shownId, int count) {
        if (shownId <= 0) {
            return;
        }
        messages.removeIf(message -> id.applyAsInt(message) <= shownId);
        while (messages.size() > count) {
            messages.remove(0);
        }
    }
}
