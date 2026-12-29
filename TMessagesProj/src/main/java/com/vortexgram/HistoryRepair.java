/*
 * This is the source code of VortexGram for Android.
 *
 * Finds chats whose history on the device has holes nobody knows about, and has them downloaded again.
 */
package com.vortexgram;

import android.os.SystemClock;
import android.util.SparseIntArray;

import org.telegram.SQLite.SQLiteCursor;
import org.telegram.SQLite.SQLiteDatabase;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;

/**
 * Telegram writes down which ranges of a chat it has not downloaded and asks the server only for those. A range
 * that is missing without being written down is therefore never asked for: the messages exist everywhere except
 * on this device. So what is read from the device is compared once with what the server has.
 */
public final class HistoryRepair {

    /** Arguments: dialog id. The open chat should load its messages again. */
    public static final int HISTORY_REOPENED = 6980;

    private static final int PAGE_SIZE = 100;

    private static class State {
        /** The range already compared during this run. */
        int from, to;
        boolean checking, repaired;
    }

    // only touched on the stage queue
    private static final HashMap<String, State> STATES = new HashMap<>();
    private static long pausedUntil;

    private HistoryRepair() {
    }

    /** Called with every page of a chat that came from the device. */
    public static void onDevicePage(int account, long dialogId, ArrayList<TLRPC.Message> messages) {
        if (!DialogObject.isChatDialog(dialogId) || messages.isEmpty()
                || ConnectionsManager.getInstance(account).getConnectionState() != ConnectionsManager.ConnectionStateConnected) {
            return;
        }
        MessagesController controller = MessagesController.getInstance(account);
        if (LeftChats.isGone(controller.getChat(-dialogId))) {
            return;
        }
        int min = Integer.MAX_VALUE, max = 0;
        for (int a = 0; a < messages.size(); a++) {
            int id = messages.get(a).id;
            if (id > 0) {
                min = Math.min(min, id);
                max = Math.max(max, id);
            }
        }
        if (max == 0) {
            return;
        }
        final int pageMin = min, pageMax = max;
        Utilities.stageQueue.postRunnable(() -> {
            String key = UserConfig.getInstance(account).getClientUserId() + "_" + dialogId;
            State state = STATES.get(key);
            if (state == null) {
                STATES.put(key, state = new State());
            }
            if (state.checking || state.repaired || SystemClock.elapsedRealtime() < pausedUntil
                    || pageMin >= state.from && pageMax <= state.to) {
                return;
            }
            state.checking = true;
            check(account, dialogId, state, pageMin, pageMax);
        });
    }

    private static void check(int account, long dialogId, State state, int pageMin, int pageMax) {
        TLRPC.TL_messages_getHistory req = new TLRPC.TL_messages_getHistory();
        req.peer = MessagesController.getInstance(account).getInputPeer(dialogId);
        req.offset_id = pageMax + 1;
        req.limit = PAGE_SIZE;
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> Utilities.stageQueue.postRunnable(() -> {
            state.checking = false;
            if (!(response instanceof TLRPC.messages_Messages)) {
                long wait = error != null && error.text != null && error.text.startsWith("FLOOD_WAIT_") ? Utilities.parseInt(error.text) : 30;
                pausedUntil = SystemClock.elapsedRealtime() + wait * 1000L;
                return;
            }
            ArrayList<TLRPC.Message> onServer = ((TLRPC.messages_Messages) response).messages;
            MessagesController.getInstance(account).removeDeletedMessagesFromArray(dialogId, onServer);
            HashSet<Integer> ids = new HashSet<>();
            int lowest = pageMin;
            for (int a = 0; a < onServer.size(); a++) {
                TLRPC.Message message = onServer.get(a);
                if (message instanceof TLRPC.TL_messageEmpty || message.id <= 0 || message.id > pageMax) {
                    continue;
                }
                ids.add(message.id);
                lowest = Math.min(lowest, message.id);
            }
            if (onServer.size() >= PAGE_SIZE && !ids.isEmpty()) {
                // The answer was cut off, so it says nothing about what is older than its last message.
                lowest = onServer.get(onServer.size() - 1).id;
            }
            if (state.to != 0 && lowest <= state.to && pageMax >= state.from) {
                state.from = Math.min(state.from, lowest);
                state.to = Math.max(state.to, pageMax);
            } else {
                state.from = lowest;
                state.to = pageMax;
            }
            if (ids.isEmpty()) {
                return;
            }
            MessagesStorage storage = MessagesStorage.getInstance(account);
            storage.getStorageQueue().postRunnable(() -> {
                int missing = countUnknownMissing(storage, dialogId, ids);
                if (missing == 0) {
                    return;
                }
                FileLog.d("HistoryRepair: " + missing + " messages missing in " + dialogId);
                Utilities.stageQueue.postRunnable(() -> state.repaired = true);
                reopen(account, dialogId, () -> NotificationCenter.getInstance(account).postNotificationName(HISTORY_REOPENED, dialogId));
            });
        }));
    }

    /** Messages the device has neither stored nor written down as not downloaded. */
    private static int countUnknownMissing(MessagesStorage storage, long dialogId, HashSet<Integer> ids) {
        SQLiteCursor cursor = null;
        try {
            SQLiteDatabase database = storage.getDatabase();
            StringBuilder list = new StringBuilder();
            for (Integer id : ids) {
                list.append(list.length() == 0 ? "" : ",").append(id);
            }
            HashSet<Integer> missing = new HashSet<>(ids);
            cursor = database.queryFinalized("SELECT mid FROM messages_v2 WHERE uid = " + dialogId + " AND mid IN (" + list + ")");
            while (cursor.next()) {
                missing.remove(cursor.intValue(0));
            }
            cursor.dispose();
            if (missing.isEmpty()) {
                return 0;
            }
            SparseIntArray holes = new SparseIntArray();
            cursor = database.queryFinalized("SELECT start, end FROM messages_holes WHERE uid = " + dialogId);
            while (cursor.next()) {
                holes.put(cursor.intValue(0), cursor.intValue(1));
            }
            int count = 0;
            for (Integer id : missing) {
                boolean known = false;
                for (int a = 0; a < holes.size() && !known; a++) {
                    known = holes.keyAt(a) != holes.valueAt(a) && holes.keyAt(a) <= id && id <= holes.valueAt(a);
                }
                if (!known) {
                    count++;
                }
            }
            return count;
        } catch (Exception e) {
            FileLog.e(e);
            return 0;
        } finally {
            if (cursor != null) {
                cursor.dispose();
            }
        }
    }

    /**
     * Marks the whole history as not downloaded, so that the server fills in what is missing. Nothing is deleted.
     *
     * @param done runs on the UI thread, may be null
     */
    public static void reopen(int account, long dialogId, Runnable done) {
        MessagesStorage storage = MessagesStorage.getInstance(account);
        storage.getStorageQueue().postRunnable(() -> {
            SQLiteCursor cursor = null;
            try {
                SQLiteDatabase database = storage.getDatabase();
                cursor = database.queryFinalized("SELECT max(mid) FROM messages_v2 WHERE uid = " + dialogId);
                int last = cursor.next() ? cursor.intValue(0) : 0;
                cursor.dispose();
                cursor = null;
                if (last > 0) {
                    database.executeFast("DELETE FROM messages_holes WHERE uid = " + dialogId).stepThis().dispose();
                    database.executeFast("DELETE FROM media_holes_v2 WHERE uid = " + dialogId).stepThis().dispose();
                    database.executeFast("REPLACE INTO messages_holes VALUES(" + dialogId + ", 0, " + last + ")").stepThis().dispose();
                    for (int type = 0; type < MediaDataController.MEDIA_TYPES_COUNT; type++) {
                        database.executeFast("REPLACE INTO media_holes_v2 VALUES(" + dialogId + ", " + type + ", 0, " + last + ")").stepThis().dispose();
                    }
                }
                if (ChatObject.isForum(account, dialogId)) {
                    database.executeFast("DELETE FROM messages_holes_topics WHERE uid = " + dialogId).stepThis().dispose();
                    database.executeFast("DELETE FROM media_holes_topics WHERE uid = " + dialogId).stepThis().dispose();
                    database.executeFast("INSERT INTO messages_holes_topics SELECT uid, topic_id, 0, max(mid) FROM messages_topics WHERE uid = "
                            + dialogId + " AND mid > 0 GROUP BY uid, topic_id").stepThis().dispose();
                    for (int type = 0; type < MediaDataController.MEDIA_TYPES_COUNT; type++) {
                        database.executeFast("INSERT INTO media_holes_topics SELECT uid, topic_id, " + type + ", 0, max(mid) FROM messages_topics WHERE uid = "
                                + dialogId + " AND mid > 0 GROUP BY uid, topic_id").stepThis().dispose();
                    }
                }
            } catch (Exception e) {
                FileLog.e(e);
            } finally {
                if (cursor != null) {
                    cursor.dispose();
                }
            }
            if (done != null) {
                AndroidUtilities.runOnUIThread(done);
            }
        });
    }
}
