package com.vortexgram;

import android.text.TextUtils;

import com.radolyn.ayugram.messages.AyuMessagesController;
import com.radolyn.ayugram.messages.AyuSavePreferences;

import org.telegram.SQLite.SQLiteCursor;
import org.telegram.SQLite.SQLiteDatabase;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.TLRPC;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import xyz.nextalone.nagram.NaConfig;

/**
 * Keeps what a message said before an edit that did not arrive as a live update: the phone was off, or
 * the chat was read again from the server. In those cases the new text simply replaces the stored one.
 * All database methods run on the storage queue, before the rows are replaced.
 */
public final class StoredEdits {

    /** What a channel held before Telegram dropped its rows because too much had changed. */
    private static final String RESET = "vortex_before_reset";
    private static final int RESET_PER_CHAT = 300;
    private static final int RESET_TOTAL = 10_000;
    private static final int RESET_SECONDS = 14 * 24 * 60 * 60;

    private StoredEdits() {
    }

    private static boolean isOn() {
        return NaConfig.INSTANCE.getEnableSaveEditsHistory().Bool();
    }

    /** Whether {@code loaded} is a later edit of {@code stored} with other content. */
    static boolean isNewerEdit(TLRPC.Message stored, TLRPC.Message loaded) {
        return stored != null && loaded != null
                && loaded.edit_date != 0 && loaded.edit_date > stored.edit_date
                && AyuMessagesController.shouldSaveEdit(stored, loaded, AyuMessagesController.isSameMedia(loaded, false, stored));
    }

    public static void keep(int account, SQLiteDatabase database, long dialogId, List<TLRPC.Message> loaded) {
        if (database == null || loaded == null || !isOn()) {
            return;
        }
        try {
            Map<Integer, TLRPC.Message> edited = new HashMap<>();
            for (TLRPC.Message message : loaded) {
                if (message != null && message.id > 0 && message.edit_date != 0) {
                    edited.put(message.id, message);
                }
            }
            if (edited.isEmpty()) {
                return;
            }
            compare(account, database, "messages_v2", dialogId, edited);
            if (!edited.isEmpty() && exists(database)) {
                String ids = TextUtils.join(",", edited.keySet());
                compare(account, database, RESET, dialogId, edited);
                database.executeFast("DELETE FROM " + RESET + " WHERE uid = " + dialogId + " AND mid IN (" + ids + ")").stepThis().dispose();
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static void compare(int account, SQLiteDatabase database, String table, long dialogId, Map<Integer, TLRPC.Message> edited) throws Exception {
        SQLiteCursor cursor = database.queryFinalized("SELECT mid, data FROM " + table + " WHERE uid = " + dialogId + " AND mid IN (" + TextUtils.join(",", edited.keySet()) + ")");
        try {
            while (cursor.next()) {
                TLRPC.Message now = edited.remove(cursor.intValue(0));
                NativeByteBuffer data = cursor.byteBufferValue(1);
                if (data == null) {
                    continue;
                }
                TLRPC.Message before;
                try {
                    before = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);
                    if (before != null) {
                        before.readAttachPath(data, UserConfig.getInstance(account).getClientUserId());
                    }
                } finally {
                    data.reuse();
                }
                if (isNewerEdit(before, now)) {
                    before.dialog_id = dialogId;
                    AyuSavePreferences preferences = new AyuSavePreferences(before, account);
                    preferences.setDialogId(dialogId);
                    AyuMessagesController.getInstance().onMessageEdited(preferences, now);
                }
            }
        } finally {
            cursor.dispose();
        }
    }

    private static boolean exists(SQLiteDatabase database) throws Exception {
        SQLiteCursor cursor = database.queryFinalized("SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = '" + RESET + "'");
        try {
            return cursor.next();
        } finally {
            cursor.dispose();
        }
    }

    public static void beforeReset(SQLiteDatabase database, long dialogId) {
        if (!isOn()) {
            return;
        }
        try {
            long now = System.currentTimeMillis() / 1000;
            database.executeFast("CREATE TABLE IF NOT EXISTS " + RESET + "(uid INTEGER, mid INTEGER, data BLOB, saved INTEGER, PRIMARY KEY(uid, mid))").stepThis().dispose();
            database.executeFast("REPLACE INTO " + RESET + " SELECT uid, mid, data, " + now + " FROM messages_v2 WHERE uid = " + dialogId + " AND mid > 0 ORDER BY mid DESC LIMIT " + RESET_PER_CHAT).stepThis().dispose();
            database.executeFast("DELETE FROM " + RESET + " WHERE saved < " + (now - RESET_SECONDS)).stepThis().dispose();
            database.executeFast("DELETE FROM " + RESET + " WHERE rowid IN (SELECT rowid FROM " + RESET + " ORDER BY saved DESC, mid DESC LIMIT -1 OFFSET " + RESET_TOTAL + ")").stepThis().dispose();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    /** The user removed the chat. */
    public static void forget(SQLiteDatabase database, long dialogId) {
        try {
            if (exists(database)) {
                database.executeFast("DELETE FROM " + RESET + " WHERE uid = " + dialogId).stepThis().dispose();
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    public static boolean has(MessageObject message) {
        if (message == null || message.messageOwner == null || message.getId() <= 0) {
            return false;
        }
        try {
            return AyuMessagesController.getInstance().hasAnyRevisions(UserConfig.getInstance(message.currentAccount).getClientUserId(), message.getDialogId(), message.getId());
        } catch (Exception e) {
            FileLog.e(e);
            return false;
        }
    }

    /** A tap on the time of an edited message opens what it said before. */
    public static boolean canOpenFromTime(MessageObject message) {
        return isOn() && message != null && message.messageOwner != null && !message.isImportedForward()
                && (message.messageOwner.flags & TLRPC.MESSAGE_FLAG_EDITED) != 0 && !message.scheduled && has(message);
    }
}
