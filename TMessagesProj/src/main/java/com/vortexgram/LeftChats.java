/*
 * This is the source code of VortexGram for Android.
 *
 * Groups and channels you left, or were removed from, stay on the device.
 */
package com.vortexgram;

import android.content.Context;
import android.content.SharedPreferences;

import com.radolyn.ayugram.messages.AyuMessagesController;

import org.telegram.SQLite.SQLiteCursor;
import org.telegram.SQLite.SQLiteDatabase;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.CacheByChatsController;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import xyz.nextalone.nagram.NaConfig;
import xyz.nextalone.nagram.helper.LocalFolderHelper;

/**
 * Telegram normally wipes a chat from the device the moment you are no longer in it. Nothing has to be
 * copied to prevent that: the dialog, its cached messages and its files are already here, so the chat is
 * simply not deleted. This class remembers which chats were kept, so that every place that would drop or
 * hide a chat you are not in can ask first.
 */
public final class LeftChats {

    private static final String PREFS = "vortex_left_chats";
    private static final LeftChats[] INSTANCES = new LeftChats[UserConfig.MAX_ACCOUNT_COUNT];

    static {
        for (int a = 0; a < INSTANCES.length; a++) {
            INSTANCES[a] = new LeftChats(a);
        }
    }

    private final int account;
    /** Chats kept after leaving or being removed. */
    private final Set<Long> kept = ConcurrentHashMap.newKeySet();
    /** Kept chats whose "not downloaded yet" gaps were dropped, see {@link #openGaps}. */
    private final Set<Long> opened = ConcurrentHashMap.newKeySet();
    /** Chats the server refused to serve during this run. */
    private final Set<Long> unreachable = ConcurrentHashMap.newKeySet();
    private volatile long loadedUserId;

    private LeftChats(int account) {
        this.account = account;
    }

    private static LeftChats of(int account) {
        LeftChats instance = INSTANCES[account];
        long userId = UserConfig.getInstance(account).getClientUserId();
        if (instance.loadedUserId != userId) {
            instance.load(userId);
        }
        return instance;
    }

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private synchronized void load(long userId) {
        if (loadedUserId == userId) {
            return;
        }
        kept.clear();
        opened.clear();
        unreachable.clear();
        if (userId != 0) {
            readIds("kept_" + userId, kept);
            readIds("opened_" + userId, opened);
        }
        loadedUserId = userId;
    }

    private static void readIds(String key, Set<Long> into) {
        for (String id : prefs().getStringSet(key, new HashSet<>())) {
            into.add(Utilities.parseLong(id));
        }
    }

    private synchronized void save() {
        if (loadedUserId == 0) {
            return;
        }
        prefs().edit()
                .putStringSet("kept_" + loadedUserId, toStrings(kept))
                .putStringSet("opened_" + loadedUserId, toStrings(opened))
                .apply();
    }

    private static HashSet<String> toStrings(Set<Long> ids) {
        HashSet<String> result = new HashSet<>();
        for (Long id : ids) {
            result.add(Long.toString(id));
        }
        return result;
    }

    public static boolean isEnabled() {
        return NaConfig.INSTANCE.getVortexKeepLeftChats().Bool();
    }

    /** Whether you are out of this chat, however that happened. A group that became a supergroup is not. */
    public static boolean isGone(TLRPC.Chat chat) {
        return chat != null && chat.migrated_to == null
                && (ChatObject.isLeftFromChat(chat) || ChatObject.isKickedFromChat(chat));
    }

    public static boolean isKept(int account, long dialogId) {
        return dialogId < 0 && isEnabled() && of(account).kept.contains(dialogId);
    }

    /** Whether the chat belongs in the "left and removed" folder. */
    public static boolean isListed(int account, long dialogId) {
        if (dialogId >= 0 || !isEnabled()) {
            return false;
        }
        MessagesController controller = MessagesController.getInstance(account);
        TLRPC.Chat chat = controller.getChat(-dialogId);
        return isGone(chat) && !chat.monoforum && !ChatObject.isCommunity(chat)
                && !controller.isPromoDialog(dialogId, false);
    }

    /** Such chats live in their own folder, unless that folder was removed. */
    public static boolean isHiddenFromMainList(int account, long dialogId) {
        return dialogId < 0 && isListed(account, dialogId)
                && MessagesController.getInstance(account).dialogFiltersById.get(
                        LocalFolderHelper.filterId(LocalFolderHelper.FolderType.LEFT)) != null;
    }

    /**
     * Keeps a chat you are about to leave or have just been removed from.
     *
     * @return true if the chat was kept and must not be deleted from the device
     */
    public static boolean keep(int account, long dialogId) {
        if (dialogId >= 0 || !isEnabled()) {
            return false;
        }
        MessagesController controller = MessagesController.getInstance(account);
        TLRPC.Dialog dialog = controller.dialogs_dict.get(dialogId);
        TLRPC.Chat chat = controller.getChat(-dialogId);
        if (dialog == null || chat == null || chat.migrated_to != null || chat.monoforum
                || ChatObject.isCommunity(chat) || controller.isPromoDialog(dialogId, false)) {
            return false;
        }
        LeftChats instance = of(account);
        if (!instance.kept.add(dialogId) && dialog.unread_count == 0) {
            return true;
        }
        instance.save();

        // Nothing more will arrive, so it must not hold an unread badge nobody can clear.
        dialog.unread_count = 0;
        dialog.unread_mentions_count = 0;
        dialog.unread_reactions_count = 0;
        dialog.unread_mark = false;
        MessagesStorage storage = MessagesStorage.getInstance(account);
        storage.getStorageQueue().postRunnable(() -> {
            try {
                storage.getDatabase().executeFast("UPDATE dialogs SET unread_count = 0, unread_count_i = 0 WHERE did = " + dialogId).stepThis().dispose();
            } catch (Exception e) {
                FileLog.e(e);
            }
        });
        keepMedia(account, dialogId, chat);
        if (isClosed(chat)) {
            instance.unreachable.add(dialogId);
            instance.openGaps(dialogId);
        }
        // Brings the row back should the dialog list be rebuilt from the server after a long time offline.
        AyuMessagesController.getInstance().onDialogDeleted(account, dialogId);
        AndroidUtilities.runOnUIThread(() -> {
            controller.sortDialogs(null);
            NotificationCenter.getInstance(account).postNotificationName(NotificationCenter.dialogsNeedReload);
        });
        return true;
    }

    /** Exempts the chat's files from the "delete unused media after" timer. */
    public static void keepMedia(int account, long dialogId, TLRPC.Chat chat) {
        try {
            CacheByChatsController cache = MessagesController.getInstance(account).getCacheByChatsController();
            int type = dialogId > 0 ? CacheByChatsController.KEEP_MEDIA_TYPE_USER
                    : ChatObject.isChannelAndNotMegaGroup(chat)
                    ? CacheByChatsController.KEEP_MEDIA_TYPE_CHANNEL
                    : CacheByChatsController.KEEP_MEDIA_TYPE_GROUP;
            ArrayList<CacheByChatsController.KeepMediaException> exceptions = cache.getKeepMediaExceptions(type);
            for (int a = exceptions.size() - 1; a >= 0; a--) {
                if (exceptions.get(a).dialogId == dialogId) {
                    exceptions.remove(a);
                }
            }
            exceptions.add(new CacheByChatsController.KeepMediaException(dialogId, CacheByChatsController.KEEP_MEDIA_FOREVER));
            cache.saveKeepMediaExceptions(type, exceptions);
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    /** The user removed the chat by hand: drop everything that was saved about it. */
    public static void forget(int account, long dialogId) {
        if (dialogId >= 0) {
            return;
        }
        LeftChats instance = of(account);
        instance.unreachable.remove(dialogId);
        instance.opened.remove(dialogId);
        if (!instance.kept.remove(dialogId) && !isListed(account, dialogId)) {
            return;
        }
        instance.save();
        Utilities.globalQueue.postRunnable(() -> {
            try {
                AyuMessagesController.getInstance().deleteCurrent(account, dialogId, 0, 0, null);
            } catch (Exception e) {
                FileLog.e(e);
            }
        });
    }

    /**
     * Called for a kept chat you turned out to be a member of again.
     *
     * @return true if it was a kept chat
     */
    public static boolean onReturned(int account, long dialogId) {
        if (dialogId >= 0) {
            return false;
        }
        LeftChats instance = of(account);
        if (!instance.kept.remove(dialogId)) {
            return false;
        }
        instance.unreachable.remove(dialogId);
        if (instance.opened.remove(dialogId)) {
            instance.closeGaps(dialogId);
        }
        instance.save();
        long userId = instance.loadedUserId;
        Utilities.globalQueue.postRunnable(() -> AyuMessagesController.getInstance().deleteDialogRecord(account, userId, dialogId));
        return true;
    }

    public static boolean isUnreachable(int account, long dialogId) {
        if (dialogId >= 0) {
            return false;
        }
        TLRPC.Chat chat = MessagesController.getInstance(account).getChat(-dialogId);
        LeftChats instance = of(account);
        return isGone(chat) && (instance.unreachable.contains(dialogId) || isClosed(chat) && instance.opened.contains(dialogId));
    }

    /** The server sends these in place of a chat it no longer shows us at all, unlike a public one you just left. */
    private static boolean isClosed(TLRPC.Chat chat) {
        return chat instanceof TLRPC.TL_channelForbidden || chat instanceof TLRPC.TL_chatForbidden;
    }

    /** Whether a failed history request means that the server will never serve this chat to us. */
    public static boolean isAccessLost(int account, long dialogId, TLRPC.TL_error error) {
        if (dialogId >= 0 || error == null || error.text == null || !isEnabled()) {
            return false;
        }
        switch (error.text) {
            case "CHANNEL_PRIVATE":
            case "CHANNEL_INVALID":
            case "CHAT_FORBIDDEN":
            case "CHAT_ID_INVALID":
            case "PEER_ID_INVALID":
            case "USER_BANNED_IN_CHANNEL":
            case "CHANNEL_PUBLIC_GROUP_NA":
                return isKept(account, dialogId) || isGone(MessagesController.getInstance(account).getChat(-dialogId));
            default:
                return false;
        }
    }

    public interface AccessLostCallback {
        /** @param reload true the first time, when reading the device again can turn up more messages */
        void run(boolean reload);
    }

    public static void onAccessLost(int account, long dialogId, AccessLostCallback callback) {
        boolean first = of(account).unreachable.add(dialogId);
        if (first) {
            of(account).openGaps(dialogId);
        }
        AndroidUtilities.runOnUIThread(() -> callback.run(first));
    }

    /**
     * Telegram records the ranges it has not downloaded and stops reading the device at the first one, to
     * ask the server for the rest. Here the server is never going to answer, so everything beyond that
     * point would stay on the device without ever being shown. Without the ranges it is read to the end.
     */
    private void openGaps(long dialogId) {
        MessagesStorage storage = MessagesStorage.getInstance(account);
        storage.getStorageQueue().postRunnable(() -> {
            try {
                SQLiteDatabase database = storage.getDatabase();
                for (String table : new String[]{"messages_holes", "messages_holes_topics", "media_holes_v2", "media_holes_topics"}) {
                    database.executeFast("DELETE FROM " + table + " WHERE uid = " + dialogId).stepThis().dispose();
                }
                // "start = 1" is how the end of the history is marked
                database.executeFast("REPLACE INTO messages_holes VALUES(" + dialogId + ", 1, 1)").stepThis().dispose();
                for (int type = 0; type < MediaDataController.MEDIA_TYPES_COUNT; type++) {
                    database.executeFast("REPLACE INTO media_holes_v2 VALUES(" + dialogId + ", " + type + ", 1, 1)").stepThis().dispose();
                }
                opened.add(dialogId);
                save();
            } catch (Exception e) {
                FileLog.e(e);
            }
        });
    }

    /** Marks the whole history as not downloaded again, so that the server fills in what was missed. */
    private void closeGaps(long dialogId) {
        MessagesStorage storage = MessagesStorage.getInstance(account);
        storage.getStorageQueue().postRunnable(() -> {
            SQLiteCursor cursor = null;
            try {
                SQLiteDatabase database = storage.getDatabase();
                cursor = database.queryFinalized("SELECT max(mid) FROM messages_v2 WHERE uid = " + dialogId);
                int last = cursor.next() ? cursor.intValue(0) : 0;
                cursor.dispose();
                cursor = null;
                if (last <= 0) {
                    return;
                }
                database.executeFast("DELETE FROM messages_holes WHERE uid = " + dialogId).stepThis().dispose();
                database.executeFast("DELETE FROM media_holes_v2 WHERE uid = " + dialogId).stepThis().dispose();
                database.executeFast("REPLACE INTO messages_holes VALUES(" + dialogId + ", 0, " + last + ")").stepThis().dispose();
                for (int type = 0; type < MediaDataController.MEDIA_TYPES_COUNT; type++) {
                    database.executeFast("REPLACE INTO media_holes_v2 VALUES(" + dialogId + ", " + type + ", 0, " + last + ")").stepThis().dispose();
                }
            } catch (Exception e) {
                FileLog.e(e);
            } finally {
                if (cursor != null) {
                    cursor.dispose();
                }
            }
        });
    }
}
