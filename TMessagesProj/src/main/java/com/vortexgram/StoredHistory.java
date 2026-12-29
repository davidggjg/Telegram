/*
 * This is the source code of VortexGram for Android.
 *
 * Reads a chat from the device, oldest message first.
 */
package com.vortexgram;

import android.text.TextUtils;

import com.radolyn.ayugram.database.entities.DeletedMessageFull;
import com.radolyn.ayugram.messages.AyuMessagesController;
import com.radolyn.ayugram.utils.AyuMessageUtils;

import org.telegram.SQLite.SQLiteCursor;
import org.telegram.messenger.DispatchQueue;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.UserObject;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.CountDownLatch;

/** Everything here has to be called on {@link #queue}: it waits for the database. */
final class StoredHistory {

    static final DispatchQueue queue = new DispatchQueue("vortexStoredHistory");

    private static final int BATCH = 300;

    interface Visitor {
        /** @param deleted the message was deleted for everybody and only kept here */
        void onMessage(TLRPC.Message message, boolean deleted) throws Exception;
    }

    final int account;
    final long dialogId;
    final HashMap<Long, TLRPC.User> users = new HashMap<>();
    final HashMap<Long, TLRPC.Chat> chats = new HashMap<>();
    private final HashSet<Long> asked = new HashSet<>();

    StoredHistory(int account, long dialogId) {
        this.account = account;
        this.dialogId = dialogId;
    }

    void read(Visitor visitor) throws Exception {
        long userId = UserConfig.getInstance(account).getClientUserId();
        int after = 0;
        while (true) {
            ArrayList<TLRPC.Message> batch = load(after);
            boolean last = batch.size() < BATCH;
            int upTo = last ? Integer.MAX_VALUE : batch.get(batch.size() - 1).id;
            HashSet<Integer> present = new HashSet<>();
            for (int a = 0; a < batch.size(); a++) {
                present.add(batch.get(a).id);
            }
            HashSet<Integer> deleted = new HashSet<>();
            int from = after + 1;
            while (from > 0) {
                List<DeletedMessageFull> page = AyuMessagesController.getInstance().getMessages(userId, dialogId, from, upTo, BATCH);
                if (page == null || page.isEmpty()) {
                    break;
                }
                for (DeletedMessageFull full : page) {
                    if (present.add(full.message.messageId)) {
                        TLRPC.TL_message message = new TLRPC.TL_message();
                        AyuMessageUtils.map(full.message, message, account);
                        AyuMessageUtils.mapMedia(full.message, message, account);
                        message.dialog_id = dialogId;
                        deleted.add(message.id);
                        batch.add(message);
                    }
                }
                if (page.size() < BATCH) {
                    break;
                }
                from = page.get(page.size() - 1).message.messageId + 1;
            }
            batch.sort((a, b) -> Integer.compare(a.id, b.id));
            loadNames(batch);
            for (int a = 0; a < batch.size(); a++) {
                visitor.onMessage(batch.get(a), deleted.contains(batch.get(a).id));
            }
            if (last) {
                return;
            }
            after = upTo;
        }
    }

    private ArrayList<TLRPC.Message> load(int after) throws InterruptedException {
        ArrayList<TLRPC.Message> result = new ArrayList<>();
        onStorage(storage -> {
            SQLiteCursor cursor = storage.getDatabase().queryFinalized("SELECT mid, data, date FROM messages_v2 WHERE uid = " + dialogId
                    + " AND mid > " + after + " ORDER BY mid ASC LIMIT " + BATCH);
            try {
                while (cursor.next()) {
                    TLRPC.Message message = null;
                    NativeByteBuffer data = cursor.byteBufferValue(1);
                    if (data != null) {
                        message = TLRPC.Message.TLdeserialize(data, data.readInt32(false), false);
                        data.reuse();
                    }
                    if (message == null) {
                        // keeps its place, or the batch would look like the last one
                        message = new TLRPC.TL_messageEmpty();
                    }
                    message.id = cursor.intValue(0);
                    message.date = cursor.intValue(2);
                    message.dialog_id = dialogId;
                    result.add(message);
                }
            } finally {
                cursor.dispose();
            }
        });
        return result;
    }

    void loadNames(ArrayList<TLRPC.Message> messages) throws InterruptedException {
        ArrayList<Long> userIds = new ArrayList<>(), chatIds = new ArrayList<>();
        for (int a = 0; a < messages.size(); a++) {
            TLRPC.Message message = messages.get(a);
            MessagesStorage.addUsersAndChatsFromMessage(message, userIds, chatIds, null);
            if (message.dialog_id > 0) {
                userIds.add(message.dialog_id);
            } else {
                chatIds.add(-message.dialog_id);
            }
        }
        userIds.removeIf(id -> !asked.add(id));
        chatIds.removeIf(id -> !asked.add(-id));
        if (userIds.isEmpty() && chatIds.isEmpty()) {
            return;
        }
        onStorage(storage -> {
            if (!userIds.isEmpty()) {
                ArrayList<TLRPC.User> found = new ArrayList<>();
                storage.getUsersInternal(userIds, found);
                for (TLRPC.User user : found) {
                    users.put(user.id, user);
                }
            }
            if (!chatIds.isEmpty()) {
                ArrayList<TLRPC.Chat> found = new ArrayList<>();
                storage.getChatsInternal(TextUtils.join(",", chatIds), found);
                for (TLRPC.Chat chat : found) {
                    chats.put(chat.id, chat);
                }
            }
        });
    }

    private interface StorageCall {
        void run(MessagesStorage storage) throws Exception;
    }

    private void onStorage(StorageCall call) throws InterruptedException {
        MessagesStorage storage = MessagesStorage.getInstance(account);
        CountDownLatch latch = new CountDownLatch(1);
        storage.getStorageQueue().postRunnable(() -> {
            try {
                call.run(storage);
            } catch (Exception e) {
                FileLog.e(e);
            } finally {
                latch.countDown();
            }
        });
        latch.await();
    }

    long senderId(TLRPC.Message message) {
        long id = message.from_id == null ? 0 : MessageObject.getPeerId(message.from_id);
        return id == 0 ? dialogId : id;
    }

    String name(long id) {
        String name = null;
        if (id > 0) {
            TLRPC.User user = users.get(id);
            if (user == null) {
                user = MessagesController.getInstance(account).getUser(id);
            }
            if (user != null) {
                name = UserObject.getUserName(user);
            }
        } else {
            TLRPC.Chat chat = chats.get(-id);
            if (chat == null) {
                chat = MessagesController.getInstance(account).getChat(-id);
            }
            if (chat != null) {
                name = chat.title;
            }
        }
        return TextUtils.isEmpty(name) ? Long.toString(Math.abs(id)) : name;
    }
}
