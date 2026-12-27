/*
 * This is the source code of VortexGram for Android.
 *
 * Brings over what versions up to 13.1.1 had saved.
 */
package com.vortexgram;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.sqlite.SQLiteDatabase;

import com.radolyn.ayugram.database.AyuDatabaseMerger;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;

import java.io.File;

/**
 * Those versions kept deleted messages and edits in "ayu-data" and the history of left chats in "ayu-archive".
 * The current database has another structure and another name, so both are read once from copies, and the
 * originals are left as they are.
 */
public final class LegacyImport {

    private static final String DATA = "ayu-data";
    private static final String ARCHIVE = "ayu-archive";

    private LegacyImport() {
    }

    /** Runs once. Must not be called on the UI thread. */
    public static void run() {
        SharedPreferences prefs = ApplicationLoader.applicationContext.getSharedPreferences("vortex_legacy_import", Context.MODE_PRIVATE);
        for (String name : new String[]{DATA, ARCHIVE}) {
            // Marked before the attempt: a file that cannot be read must not be tried on every start.
            if (prefs.getBoolean(name, false)) {
                continue;
            }
            prefs.edit().putBoolean(name, true).commit();
            try {
                importDatabase(name);
            } catch (Throwable e) {
                FileLog.e("LegacyImport " + name, e);
            }
        }
    }

    private static void importDatabase(String name) throws Exception {
        File source = ApplicationLoader.applicationContext.getDatabasePath(name);
        if (!source.exists()) {
            return;
        }
        File copy = new File(ApplicationLoader.applicationContext.getCacheDir(), "legacy-" + name);
        File wal = new File(source.getPath() + "-wal");
        File walCopy = new File(copy.getPath() + "-wal");
        try {
            AndroidUtilities.copyFile(source, copy);
            if (wal.exists()) {
                AndroidUtilities.copyFile(wal, walCopy);
            }
            SQLiteDatabase database = SQLiteDatabase.openDatabase(copy.getPath(), null, SQLiteDatabase.OPEN_READWRITE);
            try {
                if (ARCHIVE.equals(name)) {
                    prepareArchive(database);
                } else {
                    // An old bug filed everything deleted in groups and channels under dialog 0.
                    database.execSQL("DELETE FROM DeletedMessage WHERE dialogId = 0");
                    database.execSQL("DELETE FROM EditedMessage WHERE dialogId = 0");
                }
                database.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).close();
            } finally {
                database.close();
            }
            AyuDatabaseMerger.merge(copy, null);
        } finally {
            for (String suffix : new String[]{"", "-wal", "-shm", "-journal"}) {
                new File(copy.getPath() + suffix).delete();
            }
        }
    }

    /** Gives the archive the table names and the columns the merger looks for. */
    private static void prepareArchive(SQLiteDatabase database) {
        // Reason 3 is a chat saved while still a member: its history is in Telegram itself.
        database.execSQL("DELETE FROM ArchivedDialog WHERE reason = 3");
        database.execSQL("DELETE FROM ArchivedMessage WHERE NOT EXISTS (SELECT 1 FROM ArchivedDialog d"
                + " WHERE d.userId = ArchivedMessage.userId AND d.dialogId = ArchivedMessage.dialogId)");
        database.execSQL("ALTER TABLE ArchivedMessage RENAME TO DeletedMessage");
        database.execSQL("CREATE TABLE DeletedDialog AS SELECT d.userId AS userId, d.dialogId AS dialogId, d.dialogId AS peerId,"
                + " 0 AS folderId, max(m.messageId) AS topMessage, max(m.date) AS lastMessageDate, 0 AS flags,"
                + " d.archivedDate AS entityCreateDate FROM ArchivedDialog d"
                + " JOIN DeletedMessage m ON m.userId = d.userId AND m.dialogId = d.dialogId GROUP BY d.userId, d.dialogId");
    }
}
