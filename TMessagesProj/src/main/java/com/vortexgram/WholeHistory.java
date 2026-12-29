/*
 * This is the source code of VortexGram for Android.
 *
 * Gets every message of a chat, or of a part of it, without the chat having to be scrolled through.
 */
package com.vortexgram;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;
import java.util.Collections;

public final class WholeHistory {

    private static final int PAGE_SIZE = 100;
    private static final int MAX_ATTEMPTS = 4;

    /** All of it is called on the UI thread. */
    public interface Listener {
        void onProgress(int count);

        /** @param complete false if the server stopped answering, or there are more than the limit */
        void onDone(ArrayList<MessageObject> messages, boolean complete);
    }

    private final int account;
    private final long dialogId, topicId;
    private final int from, to, limit;
    private final Listener listener;
    private final ArrayList<MessageObject> result = new ArrayList<>();
    private boolean finished;

    /**
     * @param topicId 0 for the whole chat
     * @param from    the oldest id wanted
     * @param to      the newest id wanted, or Integer.MAX_VALUE
     * @param limit   the newest ones win
     */
    public WholeHistory(int account, long dialogId, long topicId, int from, int to, int limit, Listener listener) {
        this.account = account;
        this.dialogId = dialogId;
        this.topicId = topicId;
        this.from = from;
        this.to = to;
        this.limit = limit;
        this.listener = listener;
    }

    public void start() {
        boolean gone = LeftChats.isUnreachable(account, dialogId);
        int state = ConnectionsManager.getInstance(account).getConnectionState();
        if (gone || state != ConnectionsManager.ConnectionStateConnected && state != ConnectionsManager.ConnectionStateUpdating) {
            readStored(gone);
        } else {
            request(to == Integer.MAX_VALUE ? 0 : to + 1, 0);
        }
    }

    /** Ends with what is there so far. */
    public void stop() {
        AndroidUtilities.runOnUIThread(() -> finish(false));
    }

    /** @param isAll whether there is nothing more to get than what is on the device */
    private void readStored(boolean isAll) {
        StoredHistory.queue.postRunnable(() -> readStoredNow(isAll));
    }

    private void readStoredNow(boolean isAll) {
        ArrayList<MessageObject> found = new ArrayList<>();
        try {
            StoredHistory history = new StoredHistory(account, dialogId);
            history.read((message, deleted) -> {
                // What was deleted is only here, so nothing could be done with it together with the others.
                if (!deleted && message.id >= from && message.id <= to && !(message instanceof TLRPC.TL_messageEmpty)
                        && (topicId == 0 || MessageObject.getTopicId(account, message, true) == topicId)) {
                    found.add(new MessageObject(account, message, history.users, history.chats, false, false));
                }
            });
        } catch (Exception e) {
            FileLog.e(e);
        }
        boolean fits = found.size() <= limit;
        AndroidUtilities.runOnUIThread(() -> {
            if (!finished) {
                result.addAll(fits ? found : found.subList(found.size() - limit, found.size()));
                Collections.reverse(result);
                finish(isAll && fits);
            }
        });
    }

    private void request(int offsetId, int attempt) {
        if (finished) {
            return;
        }
        TLObject request;
        TLRPC.InputPeer peer = MessagesController.getInstance(account).getInputPeer(dialogId);
        if (topicId != 0) {
            TLRPC.TL_messages_getReplies req = new TLRPC.TL_messages_getReplies();
            req.peer = peer;
            req.msg_id = (int) topicId;
            req.offset_id = offsetId;
            req.limit = PAGE_SIZE;
            request = req;
        } else {
            TLRPC.TL_messages_getHistory req = new TLRPC.TL_messages_getHistory();
            req.peer = peer;
            req.offset_id = offsetId;
            req.limit = PAGE_SIZE;
            request = req;
        }
        ConnectionsManager.getInstance(account).sendRequest(request, (response, error) -> Utilities.stageQueue.postRunnable(() -> {
            if (!(response instanceof TLRPC.messages_Messages)) {
                boolean wait = error != null && error.text != null && error.text.startsWith("FLOOD_WAIT_");
                AndroidUtilities.runOnUIThread(() -> {
                    if (LeftChats.isAccessLost(account, dialogId, error)) {
                        result.clear();
                        readStored(true);
                    } else if (attempt >= MAX_ATTEMPTS || error != null && error.code == 400) {
                        finish(false);
                    } else {
                        request(offsetId, attempt + 1);
                    }
                }, wait ? Utilities.parseInt(error.text) * 1000L : 1000L << attempt);
                return;
            }
            TLRPC.messages_Messages page = (TLRPC.messages_Messages) response;
            androidx.collection.LongSparseArray<TLRPC.User> users = new androidx.collection.LongSparseArray<>();
            androidx.collection.LongSparseArray<TLRPC.Chat> chats = new androidx.collection.LongSparseArray<>();
            for (TLRPC.User user : page.users) {
                users.put(user.id, user);
            }
            for (TLRPC.Chat chat : page.chats) {
                chats.put(chat.id, chat);
            }
            int oldest = Integer.MAX_VALUE;
            for (TLRPC.Message message : page.messages) {
                if (message.id > 0) {
                    oldest = Math.min(oldest, message.id);
                }
            }
            boolean end = page.messages.isEmpty() || oldest <= from || offsetId != 0 && oldest >= offsetId;
            MessagesController.getInstance(account).removeDeletedMessagesFromArray(dialogId, page.messages);
            ArrayList<MessageObject> objects = new ArrayList<>();
            for (TLRPC.Message message : page.messages) {
                if (message instanceof TLRPC.TL_messageEmpty || message.id < from || message.id > to) {
                    continue;
                }
                message.dialog_id = dialogId;
                objects.add(new MessageObject(account, message, users, chats, false, false));
            }
            int next = oldest;
            AndroidUtilities.runOnUIThread(() -> {
                if (finished) {
                    return;
                }
                MessagesController.getInstance(account).putUsers(page.users, false);
                MessagesController.getInstance(account).putChats(page.chats, false);
                for (MessageObject object : objects) {
                    if (result.size() >= limit) {
                        finish(false);
                        return;
                    }
                    result.add(object);
                }
                if (end) {
                    finish(true);
                } else {
                    listener.onProgress(result.size());
                    request(next, 0);
                }
            });
        }));
    }

    private void finish(boolean complete) {
        if (!finished) {
            finished = true;
            Collections.reverse(result);
            listener.onDone(result, complete);
        }
    }
}
