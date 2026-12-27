/*
 * This is the source code of VortexGram for Android.
 *
 * "Save the whole chat": its history and all of its media, at once.
 */
package com.vortexgram;

import android.text.TextUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.DispatchQueue;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.ImageLocation;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.Components.BulletinFactory;

import java.io.File;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Some groups remove you within seconds, so the order matters. What has to happen while you are still in is
 * learning which files exist; a file already known keeps downloading after you are out. The index of photos
 * and videos and the history itself are therefore requested in parallel from the first moment, and downloads
 * start with the first page that lands.
 * <p>
 * History pages go into Telegram's own message database, so the chat is simply there afterwards, with nothing
 * separate to look it up in.
 * <p>
 * Files are handed to the loader a few at a time from a queue owned by this class. Handing it all of them at
 * once is what made stopping impossible: thousands of downloads were already out of reach.
 */
public final class BulkDownloader {

    private static final int PAGE_SIZE = 100;
    private static final int HISTORY_PARALLEL = 4;
    private static final int MEDIA_PARALLEL = 6;
    /** A chat with no more pages than this is indexed by its history alone. */
    private static final int MEDIA_INDEX_FROM_PAGES = 4;
    private static final int ACTIVE_FILES = 40;
    private static final int MAX_ATTEMPTS = 2;
    private static final long TICK_MS = 400;
    private static final long MIN_FREE_BYTES = 300L * 1024 * 1024;

    private static final ConcurrentHashMap<String, BulkDownloader> RUNS = new ConcurrentHashMap<>();
    private static final DispatchQueue queue = new DispatchQueue("vortexBulkDownloader");

    private static class Item {
        MessageObject message;
        TLRPC.Document document;
        TLRPC.Photo photo;
        TLRPC.PhotoSize size;
        String fileName;
        int attempts;
    }

    private interface Page {
        void onPage(TLRPC.messages_Messages page);
    }

    private final int account;
    private final long dialogId;
    private final String key;

    // everything below is only touched on the queue, unless volatile
    private final ArrayDeque<Item> pending = new ArrayDeque<>();
    private final ArrayList<Item> active = new ArrayList<>();
    private final HashSet<String> known = new HashSet<>();
    private int historyTop;
    private int historyPages = 1, nextHistoryPage = 1, historyLoading;
    private int mediaPages, nextMediaPage, mediaLoading;
    private boolean indexFailed;
    private volatile boolean stopped;
    private volatile int found, done, failed;

    private BulkDownloader(int account, long dialogId) {
        this.account = account;
        this.dialogId = dialogId;
        this.key = key(account, dialogId);
    }

    private static String key(int account, long dialogId) {
        return account + "_" + dialogId;
    }

    public static boolean isSupported(long dialogId) {
        return dialogId != 0 && !DialogObject.isEncryptedDialog(dialogId);
    }

    public static boolean isRunning(int account, long dialogId) {
        return RUNS.containsKey(key(account, dialogId));
    }

    public static boolean isAnyRunning() {
        return !RUNS.isEmpty();
    }

    public static String getMenuText(int account, long dialogId) {
        BulkDownloader run = RUNS.get(key(account, dialogId));
        if (run == null) {
            return LocaleController.getString(R.string.VortexSaveChat);
        }
        return LocaleController.formatString(R.string.VortexSaveChatStop, run.done, run.found);
    }

    /** Finished and total files over all runs. */
    public static int[] getProgress() {
        int[] result = new int[2];
        for (BulkDownloader run : RUNS.values()) {
            result[0] += run.done + run.failed;
            result[1] += run.found;
        }
        return result;
    }

    public static void start(int account, long dialogId) {
        if (!isSupported(dialogId)) {
            return;
        }
        BulkDownloader run = new BulkDownloader(account, dialogId);
        if (RUNS.putIfAbsent(run.key, run) != null) {
            return;
        }
        LeftChats.keepMedia(account, dialogId, MessagesController.getInstance(account).getChat(-dialogId));
        queue.postRunnable(run::begin);
        TransferService.poke();
    }

    /** @return false if nothing was running */
    public static boolean stop(int account, long dialogId) {
        BulkDownloader run = RUNS.get(key(account, dialogId));
        if (run == null) {
            return false;
        }
        run.stop();
        return true;
    }

    public static void stopAll() {
        for (BulkDownloader run : RUNS.values()) {
            run.stop();
        }
    }

    private void stop() {
        stopped = true;
        RUNS.remove(key, this);
        queue.postRunnable(() -> {
            pending.clear();
            // What already came down stays, only the rest is not fetched.
            FileLoader loader = FileLoader.getInstance(account);
            for (Item item : active) {
                if (item.document != null) {
                    loader.cancelLoadFile(item.document, false);
                } else {
                    loader.cancelLoadFile(ImageLocation.getForPhoto(item.size, item.photo).location, "jpg", false);
                }
            }
            active.clear();
        });
    }

    private void begin() {
        historyLoading++;
        request(historyRequest(0), 0, page -> {
            historyLoading--;
            if (page == null) {
                indexFailed = true;
                return;
            }
            if (page.messages.isEmpty()) {
                return;
            }
            historyTop = page.messages.get(0).id;
            historyPages = pagesOf(page);
            store(page, null);
            enqueue(page.messages);
            for (int a = 0; a < HISTORY_PARALLEL; a++) {
                nextHistory();
            }
        });
        mediaLoading++;
        request(mediaRequest(0), 0, page -> {
            mediaLoading--;
            if (page == null || page.messages.isEmpty()) {
                return;
            }
            enqueue(page.messages);
            int pages = pagesOf(page);
            if (pages > MEDIA_INDEX_FROM_PAGES) {
                mediaPages = pages;
                nextMediaPage = 1;
                for (int a = 0; a < MEDIA_PARALLEL; a++) {
                    nextMedia();
                }
            }
        });
        // The profile shows media tabs by these counters, and only the server can supply them.
        MediaDataController.getInstance(account).getMediaCounts(dialogId, 0, ConnectionsManager.generateClassGuid());
        queue.postRunnable(this::tick, TICK_MS);
    }

    private static int pagesOf(TLRPC.messages_Messages page) {
        int count = Math.max(page.count, page.messages.size());
        return (count + PAGE_SIZE - 1) / PAGE_SIZE;
    }

    private void nextHistory() {
        if (stopped || nextHistoryPage >= historyPages) {
            return;
        }
        int index = nextHistoryPage++;
        historyLoading++;
        request(historyRequest(index), 0, page -> {
            if (page == null) {
                historyLoading--;
                indexFailed = true;
                nextHistoryPage = historyPages;
                return;
            }
            enqueue(page.messages);
            // The next page waits until this one is written, or a long history would pile up in memory.
            store(page, () -> {
                historyLoading--;
                nextHistory();
            });
        });
    }

    private void nextMedia() {
        if (stopped || nextMediaPage >= mediaPages) {
            return;
        }
        int index = nextMediaPage++;
        mediaLoading++;
        request(mediaRequest(index), 0, page -> {
            mediaLoading--;
            if (page == null) {
                // the history finds the same files, just later
                nextMediaPage = mediaPages;
                return;
            }
            enqueue(page.messages);
            nextMedia();
        });
    }

    private TLObject historyRequest(int page) {
        TLRPC.TL_messages_getHistory req = new TLRPC.TL_messages_getHistory();
        req.peer = MessagesController.getInstance(account).getInputPeer(dialogId);
        req.limit = PAGE_SIZE;
        // Counted from a fixed message, so that new ones do not shift the pages.
        req.offset_id = page == 0 ? 0 : historyTop + 1;
        req.add_offset = page * PAGE_SIZE;
        return req;
    }

    private TLObject mediaRequest(int page) {
        TLRPC.TL_messages_search req = new TLRPC.TL_messages_search();
        req.peer = MessagesController.getInstance(account).getInputPeer(dialogId);
        req.q = "";
        req.filter = new TLRPC.TL_inputMessagesFilterPhotoVideo();
        req.limit = PAGE_SIZE;
        req.add_offset = page * PAGE_SIZE;
        return req;
    }

    private void request(TLObject req, int attempt, Page callback) {
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> queue.postRunnable(() -> {
            if (stopped) {
                return;
            }
            if (response instanceof TLRPC.messages_Messages) {
                callback.onPage((TLRPC.messages_Messages) response);
                return;
            }
            boolean refused = LeftChats.isAccessLost(account, dialogId, error) || error != null && error.code == 400;
            if (refused || attempt >= 5) {
                callback.onPage(null);
                return;
            }
            long delay = 1000L << attempt;
            if (error != null && error.text != null && error.text.startsWith("FLOOD_WAIT_")) {
                delay = Math.max(delay, Utilities.parseInt(error.text) * 1000L);
            }
            queue.postRunnable(() -> {
                if (!stopped) {
                    request(req, attempt + 1, callback);
                }
            }, delay);
        }));
    }

    /** Files the page as history, which also marks its range as downloaded. */
    private void store(TLRPC.messages_Messages page, Runnable whenWritten) {
        if (!page.messages.isEmpty()) {
            MessagesController controller = MessagesController.getInstance(account);
            Integer inbox = controller.dialogs_read_inbox_max.get(dialogId);
            Integer outbox = controller.dialogs_read_outbox_max.get(dialogId);
            for (int a = 0; a < page.messages.size(); a++) {
                TLRPC.Message message = page.messages.get(a);
                Integer readUpTo = message.out ? outbox : inbox;
                message.unread = readUpTo != null && message.id > readUpTo;
            }
            ArrayList<TLRPC.User> users = page.users;
            ArrayList<TLRPC.Chat> chats = page.chats;
            AndroidUtilities.runOnUIThread(() -> {
                controller.putUsers(users, false);
                controller.putChats(chats, false);
            });
            MessagesStorage.getInstance(account).putMessages(page, dialogId, MessagesController.LOAD_BACKWARD, page.messages.get(0).id, false, 0, 0);
        }
        if (whenWritten != null) {
            MessagesStorage.getInstance(account).getStorageQueue().postRunnable(() -> queue.postRunnable(whenWritten));
        }
    }

    private void enqueue(ArrayList<TLRPC.Message> messages) {
        for (int a = 0; a < messages.size(); a++) {
            try {
                Item item = itemOf(messages.get(a));
                if (item != null && !TextUtils.isEmpty(item.fileName) && known.add(item.fileName)) {
                    pending.add(item);
                    found++;
                }
            } catch (Exception e) {
                FileLog.e(e);
            }
        }
        fill();
    }

    private Item itemOf(TLRPC.Message message) {
        message.dialog_id = dialogId;
        TLRPC.MessageMedia media = MessageObject.getMedia(message);
        if (media == null) {
            return null;
        }
        Item item = new Item();
        TLRPC.Document document = media.document;
        if (document != null && !(document instanceof TLRPC.TL_documentEmpty)) {
            if (MessageObject.isStickerDocument(document) || MessageObject.isAnimatedStickerDocument(document, true) || MessageObject.isVideoSticker(document)) {
                return null;
            }
            item.document = document;
            item.fileName = FileLoader.getAttachFileName(document);
        } else if (media instanceof TLRPC.TL_messageMediaPhoto && media.photo != null) {
            // The size the chat and the viewer open, so that both find it without a connection.
            item.photo = media.photo;
            item.size = FileLoader.getClosestPhotoSizeWithSize(media.photo.sizes, AndroidUtilities.getPhotoSize(true), false, null, true);
            if (item.size == null || item.size.location == null) {
                return null;
            }
            item.fileName = FileLoader.getAttachFileName(item.size);
        } else {
            return null;
        }
        item.message = new MessageObject(account, message, false, false);
        return item;
    }

    private void fill() {
        FileLoader loader = FileLoader.getInstance(account);
        while (!stopped && active.size() < ACTIVE_FILES && !pending.isEmpty()) {
            Item item = pending.poll();
            if (exists(item)) {
                done++;
                continue;
            }
            item.attempts++;
            active.add(item);
            if (item.document != null) {
                loader.loadFile(item.document, item.message, FileLoader.PRIORITY_NORMAL_UP, 0);
            } else {
                loader.loadFile(ImageLocation.getForPhoto(item.size, item.photo), item.message, "jpg", FileLoader.PRIORITY_NORMAL_UP, 0);
            }
        }
    }

    private boolean exists(Item item) {
        File file = FileLoader.getInstance(account).getPathToMessage(item.message.messageOwner);
        return file != null && file.exists() && file.length() > 0;
    }

    private void tick() {
        if (stopped) {
            return;
        }
        if (UserConfig.getInstance(account).getClientUserId() == 0) {
            stop();
            return;
        }
        FileLoader loader = FileLoader.getInstance(account);
        for (Iterator<Item> it = active.iterator(); it.hasNext(); ) {
            Item item = it.next();
            if (loader.isLoadingFile(item.fileName)) {
                continue;
            }
            it.remove();
            if (exists(item)) {
                done++;
            } else if (item.attempts < MAX_ATTEMPTS) {
                pending.add(item);
            } else {
                failed++;
            }
        }
        if (FileLoader.getDirectory(FileLoader.MEDIA_DIR_CACHE).getUsableSpace() < MIN_FREE_BYTES) {
            stop();
            announce(LocaleController.formatString(R.string.VortexSaveChatNoSpace, done, found));
            return;
        }
        fill();
        boolean indexing = historyLoading > 0 || mediaLoading > 0;
        if (indexing || !active.isEmpty() || !pending.isEmpty()) {
            queue.postRunnable(this::tick, TICK_MS);
            return;
        }
        RUNS.remove(key, this);
        if (!indexFailed) {
            // All of it was read, so there is nothing left to ask the server for.
            TLRPC.TL_messages_messages end = new TLRPC.TL_messages_messages();
            MessagesStorage.getInstance(account).putMessages(end, dialogId, MessagesController.LOAD_BACKWARD, 0, false, 0, 0);
        }
        String text = LocaleController.formatString(R.string.VortexSaveChatDone, done, found);
        if (indexFailed) {
            text += "\n" + LocaleController.getString(R.string.VortexSaveChatPartial);
        } else if (failed > 0) {
            text += "\n" + LocaleController.formatString(R.string.VortexSaveChatFailed, failed);
        }
        announce(text);
    }

    private static void announce(String text) {
        AndroidUtilities.runOnUIThread(() -> {
            try {
                BulletinFactory.global().createSimpleBulletin(R.raw.ic_download, text, 3).show();
            } catch (Exception e) {
                FileLog.e(e);
            }
        });
    }
}
