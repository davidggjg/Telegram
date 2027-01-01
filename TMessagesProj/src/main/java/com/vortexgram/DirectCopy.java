/*
 * This is the source code of VortexGram for Android.
 *
 * Sends files on to another chat without keeping them on the phone.
 */
package com.vortexgram;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.FileRefController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.NativeByteBuffer;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_update;

import java.io.ByteArrayOutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * First asks the server to send the file it already has. Where the server refuses that, every part of the file is
 * uploaded as soon as it is downloaded, straight from memory: nothing is written to the storage, and the upload does
 * not wait for the end of the download.
 * <p>
 * Everything here blocks and must be called from a background thread that is not the stage queue.
 */
public final class DirectCopy {

    public interface Control {
        boolean isStopped();

        /** The share of the current file that has arrived, 0 to 100. */
        void onProgress(int percent);

        /** The server does not send the files of this chat on. */
        void onRefused();
    }

    public static final class Target {
        public TLRPC.InputPeer peer, sendAs;
        public TLRPC.InputReplyTo replyTo;
        public boolean silent;
        public int scheduleDate;
    }

    /** A message to send on, and what to write below it. */
    public static final class Item {
        public final MessageObject message;
        public final String caption;
        public final ArrayList<TLRPC.MessageEntity> entities;

        public Item(MessageObject message, String caption, ArrayList<TLRPC.MessageEntity> entities) {
            this.message = message;
            this.caption = caption == null ? "" : caption;
            this.entities = entities;
        }
    }

    public enum Result {
        SENT,
        /** Sent, but the text was too long to go below the media. */
        SENT_WITHOUT_CAPTION,
        /** Nothing was sent, another way may still work. */
        NOT_SENT,
        /** The target does not take it, whichever way it is sent. */
        REJECTED
    }

    static final class Failure extends Exception {
        final String error;

        Failure(String error) {
            super(error);
            this.error = error == null ? "" : error;
        }
    }

    static final int PART_SIZE = 512 * 1024;
    /** From this size on, Telegram takes a file only as a big one. */
    private static final long BIG_FILE = 10L * 1024 * 1024;
    /** Parts on their way at a time, of all files together. All of them are in memory: 8 MB. */
    private static final int WINDOW = 16;
    private static final int FILES_AT_ONCE = 3;
    private static final int ATTEMPTS = 5;
    private static final long STALLED_MS = 90_000;

    /** Chats whose files the server did not send on. It is not asked again until the app starts anew. */
    private static final Set<Long> REFUSED = ConcurrentHashMap.newKeySet();
    /** Files that were passed on already, by the id of the original. The server copies these at once, it is only the original it refuses. */
    private static final ConcurrentHashMap<Long, TLRPC.MessageMedia> PASSED = new ConcurrentHashMap<>();
    private static final int LONGEST_WAIT = 60;
    private static final AtomicInteger RUNNING = new AtomicInteger();

    private final int account;
    private final Control control;
    private final boolean counted;
    private final Semaphore window = new Semaphore(WINDOW);
    private final ExecutorService workers = Executors.newFixedThreadPool(FILES_AT_ONCE);
    private final HashMap<MessageObject, Future<TLRPC.InputMedia>> prepared = new HashMap<>();
    private final ConcurrentHashMap<MessageObject, AtomicInteger> percents = new ConcurrentHashMap<>();
    private volatile MessageObject shown;
    private volatile boolean closed;

    public DirectCopy(int account, Control control) {
        this(account, control, true);
    }

    /** @param counted whether files may pass through this phone, which has to stay awake for that */
    DirectCopy(int account, Control control, boolean counted) {
        this.account = account;
        this.control = control;
        this.counted = counted;
        if (counted) {
            RUNNING.incrementAndGet();
            TransferService.poke();
        }
    }

    /** Whether files are being sent on, for the service that keeps the app awake. */
    public static boolean isAnyRunning() {
        return RUNNING.get() > 0;
    }

    public void close() {
        if (!closed) {
            closed = true;
            workers.shutdownNow();
            if (counted) {
                RUNNING.decrementAndGet();
            }
        }
    }

    public static boolean canSend(MessageObject message) {
        if (message == null || message.messageOwner == null || message.getId() <= 0 || message.isAyuDeleted() || message.isSecretMedia()
                || message.messageOwner.ttl != 0 || message.isSticker() || message.isAnimatedSticker()) {
            return false;
        }
        TLRPC.MessageMedia media = message.messageOwner.media;
        if (media == null || media.ttl_seconds != 0) {
            return false;
        }
        if (media instanceof TLRPC.TL_messageMediaDocument) {
            return media.document instanceof TLRPC.TL_document && media.document.size > 0;
        }
        return media instanceof TLRPC.TL_messageMediaPhoto && media.photo instanceof TLRPC.TL_photo && largest(media.photo) != null;
    }

    /** Starts on files that come later, so that many small ones do not wait for each other. */
    public void prepare(List<Item> items) {
        for (Item item : items) {
            MessageObject message = item.message;
            if (canSend(message) && REFUSED.contains(message.getDialogId()) && !PASSED.containsKey(fileId(message)) && !prepared.containsKey(message)) {
                prepared.put(message, workers.submit(() -> upload(message)));
            }
        }
    }

    /**
     * @param items  one message, or all of an album
     * @param stored the files are on the phone already, so there is nothing to gain from loading them again
     */
    public Result send(List<Item> items, Target target, boolean stored) {
        try {
            Result result = sendExisting(items, target);
            if (result == Result.NOT_SENT) {
                result = sendPassed(items, target);
            }
            if (result != Result.NOT_SENT || stored) {
                return result;
            }
            prepare(items);
            ArrayList<TLRPC.InputMedia> media = new ArrayList<>();
            for (Item item : items) {
                TLRPC.MessageMedia passed = PASSED.get(fileId(item.message));
                if (passed != null && !prepared.containsKey(item.message)) {
                    media.add(ofPassed(passed));
                    continue;
                }
                shown = item.message;
                AtomicInteger percent = percents.get(item.message);
                control.onProgress(percent != null ? percent.get() : 0);
                TLRPC.InputMedia uploaded = waitFor(prepared.remove(item.message));
                media.add(items.size() == 1 ? uploaded : keep(uploaded, target.peer));
            }
            return send(items, media, target);
        } catch (Failure e) {
            FileLog.e("VortexGram: sending on failed: " + e.error);
            return Result.NOT_SENT;
        } catch (CancellationException | InterruptedException e) {
            return Result.NOT_SENT;
        } finally {
            shown = null;
        }
    }

    private TLRPC.InputMedia waitFor(Future<TLRPC.InputMedia> future) throws Failure, InterruptedException {
        if (future == null) {
            throw new Failure("NOT_PREPARED");
        }
        try {
            return future.get();
        } catch (java.util.concurrent.ExecutionException e) {
            throw e.getCause() instanceof Failure ? (Failure) e.getCause() : new Failure(String.valueOf(e.getCause()));
        }
    }

    // The file the server already has

    private Result sendExisting(List<Item> items, Target target) throws Failure, InterruptedException {
        long source = items.get(0).message.getDialogId();
        if (REFUSED.contains(source)) {
            return Result.NOT_SENT;
        }
        if (forward(items, target)) {
            return Result.SENT;
        }
        for (int attempt = 0; attempt < 2; attempt++) {
            ArrayList<TLRPC.InputMedia> media = new ArrayList<>();
            for (Item item : items) {
                TLRPC.MessageMedia existing = item.message.messageOwner.media;
                media.add(existing instanceof TLRPC.TL_messageMediaPhoto ? ofPhoto(existing.photo) : ofDocument(existing.document));
            }
            try {
                return send(items, media, target);
            } catch (Failure e) {
                FileLog.d("VortexGram: the server does not send the file on: " + e.error);
                if (attempt == 0 && FileRefController.isFileRefError(e.error)) {
                    for (Item item : items) {
                        refresh(item.message);
                    }
                    continue;
                }
                if ("CHAT_FORWARDS_RESTRICTED".equals(e.error)) {
                    REFUSED.add(source);
                    control.onRefused();
                }
                return Result.NOT_SENT;
            }
        }
        return Result.NOT_SENT;
    }

    /** The ordinary request, as if the chat allowed it. Whether it does is up to the server. */
    private boolean forward(List<Item> items, Target target) throws InterruptedException {
        MessageObject first = items.get(0).message;
        TLRPC.TL_messages_forwardMessages req = new TLRPC.TL_messages_forwardMessages();
        req.from_peer = MessagesController.getInstance(account).getInputPeer(first.getDialogId());
        req.to_peer = target.peer;
        req.silent = target.silent;
        req.drop_author = true;
        req.drop_media_captions = true;
        for (Item item : items) {
            req.id.add(item.message.getRealId());
            req.random_id.add(Utilities.random.nextLong());
            req.drop_media_captions &= item.caption.isEmpty();
        }
        if (target.replyTo instanceof TLRPC.TL_inputReplyToMessage) {
            req.top_msg_id = target.replyTo.reply_to_msg_id;
            req.flags |= 512;
        }
        if (target.scheduleDate != 0) {
            req.schedule_date = target.scheduleDate;
            req.flags |= 1024;
        }
        if (target.sendAs != null) {
            req.send_as = target.sendAs;
            req.flags |= 8192;
        }
        try {
            call(req, true);
            return true;
        } catch (Failure e) {
            FileLog.d("VortexGram: the server does not forward: " + e.error);
            return false;
        }
    }

    private static long fileId(MessageObject message) {
        TLRPC.MessageMedia media = message.messageOwner.media;
        return media instanceof TLRPC.TL_messageMediaPhoto ? media.photo.id : media.document.id;
    }

    /** What was uploaded before does not have to be uploaded for the next chat. */
    private Result sendPassed(List<Item> items, Target target) throws InterruptedException {
        ArrayList<TLRPC.InputMedia> media = new ArrayList<>();
        for (Item item : items) {
            TLRPC.MessageMedia passed = PASSED.get(fileId(item.message));
            if (passed == null) {
                return Result.NOT_SENT;
            }
            media.add(ofPassed(passed));
        }
        try {
            return send(items, media, target);
        } catch (Failure e) {
            FileLog.d("VortexGram: the earlier copy is of no use anymore: " + e.error);
            for (Item item : items) {
                PASSED.remove(fileId(item.message));
            }
            return Result.NOT_SENT;
        }
    }

    private static TLRPC.InputMedia ofPassed(TLRPC.MessageMedia passed) {
        return passed.photo instanceof TLRPC.TL_photo ? ofPhoto(passed.photo) : ofDocument(passed.document);
    }

    /** Keeps the files of the new messages. An album comes back in its order. */
    private static void remember(List<Item> items, TLObject response) {
        if (!(response instanceof TLRPC.Updates)) {
            return;
        }
        ArrayList<TLRPC.MessageMedia> sent = new ArrayList<>();
        for (TLRPC.Update update : ((TLRPC.Updates) response).updates) {
            TLRPC.Message message = update instanceof TL_update.TL_updateNewMessage ? ((TL_update.TL_updateNewMessage) update).message
                    : update instanceof TL_update.TL_updateNewChannelMessage ? ((TL_update.TL_updateNewChannelMessage) update).message : null;
            if (message != null && message.media != null && (message.media.photo instanceof TLRPC.TL_photo || message.media.document instanceof TLRPC.TL_document)) {
                sent.add(message.media);
            }
        }
        for (int a = 0; a < items.size() && sent.size() == items.size(); a++) {
            boolean photo = items.get(a).message.messageOwner.media instanceof TLRPC.TL_messageMediaPhoto;
            if (photo == (sent.get(a).photo instanceof TLRPC.TL_photo)) {
                PASSED.put(fileId(items.get(a).message), sent.get(a));
            }
        }
    }

    static TLRPC.InputMedia ofPhoto(TLRPC.Photo photo) {
        TLRPC.TL_inputMediaPhoto media = new TLRPC.TL_inputMediaPhoto();
        media.id = new TLRPC.TL_inputPhoto();
        media.id.id = photo.id;
        media.id.access_hash = photo.access_hash;
        media.id.file_reference = photo.file_reference != null ? photo.file_reference : new byte[0];
        return media;
    }

    static TLRPC.InputMedia ofDocument(TLRPC.Document document) {
        TLRPC.TL_inputMediaDocument media = new TLRPC.TL_inputMediaDocument();
        media.id = new TLRPC.TL_inputDocument();
        media.id.id = document.id;
        media.id.access_hash = document.access_hash;
        media.id.file_reference = document.file_reference != null ? document.file_reference : new byte[0];
        return media;
    }

    /** The parts of an album have to be in place before the album is sent. */
    private TLRPC.InputMedia keep(TLRPC.InputMedia uploaded, TLRPC.InputPeer peer) throws Failure, InterruptedException {
        TLRPC.TL_messages_uploadMedia req = new TLRPC.TL_messages_uploadMedia();
        req.peer = peer;
        req.media = uploaded;
        TLObject response = call(req, false);
        if (response instanceof TLRPC.TL_messageMediaPhoto && ((TLRPC.MessageMedia) response).photo instanceof TLRPC.TL_photo) {
            return ofPhoto(((TLRPC.MessageMedia) response).photo);
        }
        if (response instanceof TLRPC.TL_messageMediaDocument && ((TLRPC.MessageMedia) response).document instanceof TLRPC.TL_document) {
            return ofDocument(((TLRPC.MessageMedia) response).document);
        }
        throw new Failure("UPLOAD_NOT_KEPT");
    }

    private Result send(List<Item> items, ArrayList<TLRPC.InputMedia> media, Target target) throws Failure, InterruptedException {
        boolean captions = true;
        while (true) {
            try {
                call(request(items, media, target, captions), true, response -> remember(items, response));
                return captions ? Result.SENT : Result.SENT_WITHOUT_CAPTION;
            } catch (Failure e) {
                if (captions && "MEDIA_CAPTION_TOO_LONG".equals(e.error)) {
                    captions = false;
                } else if (e.error.startsWith("CHAT_SEND_") || e.error.startsWith("TOPIC_") || e.error.startsWith("SLOWMODE_WAIT_")
                        || "CHAT_RESTRICTED".equals(e.error) || "CHANNEL_PRIVATE".equals(e.error) || "VOICE_MESSAGES_FORBIDDEN".equals(e.error)
                        || "PRIVACY_PREMIUM_REQUIRED".equals(e.error) || e.error.startsWith("ALLOW_PAYMENT_REQUIRED") || "CHAT_WRITE_FORBIDDEN".equals(e.error) || "USER_BANNED_IN_CHANNEL".equals(e.error)
                        || "CHAT_ADMIN_REQUIRED".equals(e.error) || "USER_IS_BLOCKED".equals(e.error)) {
                    FileLog.e("VortexGram: the chat does not take the file: " + e.error);
                    return Result.REJECTED;
                } else {
                    throw e;
                }
            }
        }
    }

    static TLObject request(List<Item> items, ArrayList<TLRPC.InputMedia> media, Target target, boolean captions) {
        for (int a = 0; a < items.size(); a++) {
            media.get(a).spoiler = items.get(a).message.hasMediaSpoilers();
        }
        boolean invert = items.get(0).message.messageOwner.invert_media;
        if (items.size() == 1) {
            Item item = items.get(0);
            TLRPC.TL_messages_sendMedia req = new TLRPC.TL_messages_sendMedia();
            req.peer = target.peer;
            req.media = media.get(0);
            req.message = captions ? item.caption : "";
            req.random_id = Utilities.random.nextLong();
            req.silent = target.silent;
            req.invert_media = invert;
            if (captions && item.entities != null && !item.entities.isEmpty()) {
                req.entities = item.entities;
                req.flags |= 8;
            }
            if (target.replyTo != null) {
                req.reply_to = target.replyTo;
                req.flags |= 1;
            }
            if (target.scheduleDate != 0) {
                req.schedule_date = target.scheduleDate;
                req.flags |= 1024;
            }
            if (target.sendAs != null) {
                req.send_as = target.sendAs;
                req.flags |= 8192;
            }
            return req;
        }
        TLRPC.TL_messages_sendMultiMedia req = new TLRPC.TL_messages_sendMultiMedia();
        req.peer = target.peer;
        req.silent = target.silent;
        req.invert_media = invert;
        for (int a = 0; a < items.size(); a++) {
            Item item = items.get(a);
            TLRPC.TL_inputSingleMedia single = new TLRPC.TL_inputSingleMedia();
            single.media = media.get(a);
            single.random_id = Utilities.random.nextLong();
            single.message = captions ? item.caption : "";
            if (captions && item.entities != null && !item.entities.isEmpty()) {
                single.entities = item.entities;
                single.flags |= 1;
            }
            req.multi_media.add(single);
        }
        if (target.replyTo != null) {
            req.reply_to = target.replyTo;
            req.flags |= 1;
        }
        if (target.scheduleDate != 0) {
            req.schedule_date = target.scheduleDate;
            req.flags |= 1024;
        }
        if (target.sendAs != null) {
            req.send_as = target.sendAs;
            req.flags |= 8192;
        }
        return req;
    }

    // Up while it comes down

    private TLRPC.InputMedia upload(MessageObject message) throws Failure, InterruptedException {
        percents.put(message, new AtomicInteger());
        TLRPC.MessageMedia media = message.messageOwner.media;
        if (media instanceof TLRPC.TL_messageMediaPhoto) {
            TLRPC.TL_inputMediaUploadedPhoto result = new TLRPC.TL_inputMediaUploadedPhoto();
            result.file = uploadBytes(download(new Source(message, largest(media.photo).type, false)), "photo.jpg");
            return result;
        }
        TLRPC.Document document = media.document;
        TLRPC.TL_inputMediaUploadedDocument result = new TLRPC.TL_inputMediaUploadedDocument();
        String name = FileLoader.getDocumentFileName(document);
        result.file = pipe(message, document.size, name == null || name.isEmpty() ? "file" : name);
        result.mime_type = document.mime_type != null ? document.mime_type : "application/octet-stream";
        result.attributes = new ArrayList<>(document.attributes);
        boolean asMedia = false;
        for (TLRPC.DocumentAttribute attribute : document.attributes) {
            asMedia |= attribute instanceof TLRPC.TL_documentAttributeVideo || attribute instanceof TLRPC.TL_documentAttributeAnimated
                    || attribute instanceof TLRPC.TL_documentAttributeAudio;
            // Without this the server makes an animation of a video that has no sound.
            result.nosound_video |= attribute instanceof TLRPC.TL_documentAttributeVideo && attribute.nosound;
        }
        result.force_file = !asMedia;
        TLRPC.PhotoSize thumb = FileLoader.getClosestPhotoSizeWithSize(document.thumbs, 320);
        if (thumb instanceof TLRPC.TL_photoSize || thumb instanceof TLRPC.TL_photoSizeProgressive) {
            try {
                result.thumb = uploadBytes(download(new Source(message, thumb.type, true)), "thumb.jpg");
                result.flags |= 4;
            } catch (Failure e) {
                FileLog.d("VortexGram: no preview picture: " + e.error);
            }
        }
        return result;
    }

    private static TLRPC.PhotoSize largest(TLRPC.Photo photo) {
        TLRPC.PhotoSize result = null;
        for (TLRPC.PhotoSize size : photo.sizes) {
            if ((size instanceof TLRPC.TL_photoSize || size instanceof TLRPC.TL_photoSizeProgressive)
                    && (result == null || (long) size.w * size.h > (long) result.w * result.h)) {
                result = size;
            }
        }
        return result;
    }

    /** Where a file is read from. The server moves files between its centers, and what gives access to them expires. */
    private final class Source {
        private final MessageObject message;
        private final String size;
        private final boolean thumb;
        private volatile int dc;
        private TLRPC.InputFileLocation location;

        Source(MessageObject message, String size, boolean thumb) {
            this.message = message;
            this.size = size;
            this.thumb = thumb;
            read(message.messageOwner.media);
            dc = message.messageOwner.media instanceof TLRPC.TL_messageMediaPhoto ? message.messageOwner.media.photo.dc_id : message.messageOwner.media.document.dc_id;
        }

        private synchronized void read(TLRPC.MessageMedia media) {
            TLRPC.InputFileLocation next;
            if (media instanceof TLRPC.TL_messageMediaPhoto) {
                next = new TLRPC.TL_inputPhotoFileLocation();
                next.id = media.photo.id;
                next.access_hash = media.photo.access_hash;
                next.file_reference = media.photo.file_reference;
                next.thumb_size = size;
            } else {
                next = new TLRPC.TL_inputDocumentFileLocation();
                next.id = media.document.id;
                next.access_hash = media.document.access_hash;
                next.file_reference = media.document.file_reference;
                next.thumb_size = thumb ? size : "";
            }
            if (next.file_reference == null) {
                next.file_reference = new byte[0];
            }
            location = next;
        }

        synchronized TLRPC.TL_upload_getFile request(long offset) {
            // Without cdn_supported the server sends every file itself, also those it would send through a CDN.
            TLRPC.TL_upload_getFile req = new TLRPC.TL_upload_getFile();
            req.location = location;
            req.offset = offset;
            req.limit = PART_SIZE;
            return req;
        }

        /** @return whether it is worth asking again */
        boolean recover(String error) throws Failure, InterruptedException {
            if (error.startsWith("FILE_MIGRATE_")) {
                Integer center = Utilities.parseInt(error);
                if (center == null || center <= 0) {
                    return false;
                }
                dc = center;
                return true;
            }
            if (FileRefController.isFileRefError(error)) {
                refresh(message);
                read(message.messageOwner.media);
                return true;
            }
            return false;
        }
    }

    /** Loads the message again, with a new reference to its file. */
    void refresh(MessageObject message) throws Failure, InterruptedException {
        TLObject req;
        long dialogId = message.getDialogId();
        TLRPC.Chat chat = dialogId < 0 ? MessagesController.getInstance(account).getChat(-dialogId) : null;
        if (chat instanceof TLRPC.TL_channel) {
            TLRPC.TL_channels_getMessages request = new TLRPC.TL_channels_getMessages();
            request.channel = MessagesController.getInputChannel(chat);
            request.id.add(message.getRealId());
            req = request;
        } else {
            TLRPC.TL_messages_getMessages request = new TLRPC.TL_messages_getMessages();
            request.id.add(message.getRealId());
            req = request;
        }
        TLObject response = call(req, false);
        if (response instanceof TLRPC.messages_Messages) {
            for (TLRPC.Message fresh : ((TLRPC.messages_Messages) response).messages) {
                TLRPC.MessageMedia old = message.messageOwner.media;
                if (fresh.id != message.getRealId() || fresh.media == null) {
                    continue;
                }
                if (old.document != null && fresh.media.document != null && old.document.id == fresh.media.document.id) {
                    old.document.file_reference = fresh.media.document.file_reference;
                    return;
                }
                if (old.photo != null && fresh.media.photo != null && old.photo.id == fresh.media.photo.id) {
                    old.photo.file_reference = fresh.media.photo.file_reference;
                    return;
                }
            }
        }
        throw new Failure("MESSAGE_GONE");
    }

    private static byte[] bytesOf(TLObject response) {
        if (!(response instanceof TLRPC.TL_upload_file) || ((TLRPC.TL_upload_file) response).bytes == null) {
            return null;
        }
        NativeByteBuffer buffer = ((TLRPC.TL_upload_file) response).bytes;
        byte[] result = new byte[buffer.limit()];
        buffer.rewind();
        buffer.buffer.get(result);
        return result;
    }

    /** A picture: small, and its size is not always known. */
    private byte[] download(Source source) throws Failure, InterruptedException {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        int failures = 0;
        while (result.size() < BIG_FILE) {
            byte[][] part = new byte[1][];
            try {
                call(source.request(result.size()), response -> part[0] = bytesOf(response), 0, source.dc, ConnectionsManager.ConnectionTypeDownload);
            } catch (Failure e) {
                if (++failures >= ATTEMPTS || !source.recover(e.error)) {
                    throw e;
                }
                continue;
            }
            if (part[0] == null) {
                throw new Failure("NO_FILE");
            }
            result.write(part[0], 0, part[0].length);
            if (part[0].length < PART_SIZE) {
                break;
            }
        }
        if (result.size() == 0) {
            throw new Failure("EMPTY_FILE");
        }
        return result.toByteArray();
    }

    private TLRPC.InputFile uploadBytes(byte[] bytes, String name) throws Failure, InterruptedException {
        long id = Utilities.random.nextLong();
        int parts = partCount(bytes.length);
        for (int part = 0; part < parts; part++) {
            int from = part * PART_SIZE, length = Math.min(PART_SIZE, bytes.length - from);
            call(partRequest(id, part, parts, false, bytes, from, length), null, 0, ConnectionsManager.DEFAULT_DATACENTER_ID, ConnectionsManager.ConnectionTypeUpload);
        }
        return inputFile(id, parts, false, name);
    }

    static int partCount(long size) {
        return (int) ((size + PART_SIZE - 1) / PART_SIZE);
    }

    static int partLength(long size, int part) {
        return (int) Math.min(PART_SIZE, size - (long) part * PART_SIZE);
    }

    private static TLRPC.InputFile inputFile(long id, int parts, boolean big, String name) {
        TLRPC.InputFile file = big ? new TLRPC.TL_inputFileBig() : new TLRPC.TL_inputFile();
        file.id = id;
        file.parts = parts;
        file.name = name;
        if (!big) {
            file.md5_checksum = "";
        }
        return file;
    }

    private static TLObject partRequest(long id, int part, int parts, boolean big, byte[] bytes, int from, int length) throws Failure {
        NativeByteBuffer buffer;
        try {
            buffer = new NativeByteBuffer(length);
        } catch (Exception e) {
            throw new Failure("NO_MEMORY");
        }
        buffer.buffer.put(bytes, from, length);
        buffer.rewind();
        if (big) {
            TLRPC.TL_upload_saveBigFilePart req = new TLRPC.TL_upload_saveBigFilePart();
            req.file_id = id;
            req.file_part = part;
            req.file_total_parts = parts;
            req.bytes = buffer;
            return req;
        }
        TLRPC.TL_upload_saveFilePart req = new TLRPC.TL_upload_saveFilePart();
        req.file_id = id;
        req.file_part = part;
        req.bytes = buffer;
        return req;
    }

    private static final class Event {
        final int part;
        final String error;
        final boolean download;

        Event(int part, String error, boolean download) {
            this.part = part;
            this.error = error;
            this.download = download;
        }
    }

    private final class Pipe {
        final Source source;
        final long size, id = Utilities.random.nextLong();
        final int parts;
        final boolean big;
        final LinkedBlockingQueue<Event> events = new LinkedBlockingQueue<>();
        final Set<Integer> tokens = ConcurrentHashMap.newKeySet();
        final AtomicLong lastMove = new AtomicLong(System.currentTimeMillis());
        volatile boolean ended;

        Pipe(Source source, long size) {
            this.source = source;
            this.size = size;
            parts = partCount(size);
            big = size > BIG_FILE;
        }

        void start(int part) {
            ConnectionsManager connections = ConnectionsManager.getInstance(account);
            int type = part % 2 == 0 ? ConnectionsManager.ConnectionTypeDownload : ConnectionsManager.ConnectionTypeDownload2;
            int[] token = new int[1];
            token[0] = connections.sendRequest(source.request((long) part * PART_SIZE), (response, error) -> {
                tokens.remove(token[0]);
                if (ended) {
                    return;
                }
                lastMove.set(System.currentTimeMillis());
                byte[] bytes = bytesOf(response);
                if (bytes == null || bytes.length != partLength(size, part)) {
                    events.add(new Event(part, error != null && error.text != null ? error.text : "SHORT_PART", true));
                    return;
                }
                try {
                    pass(part, bytes);
                } catch (Failure e) {
                    events.add(new Event(part, e.error, true));
                }
            }, null, null, 0, source.dc, type, true);
            tokens.add(token[0]);
        }

        private void pass(int part, byte[] bytes) throws Failure {
            int[] token = new int[1];
            token[0] = ConnectionsManager.getInstance(account).sendRequest(partRequest(id, part, parts, big, bytes, 0, bytes.length), (response, error) -> {
                tokens.remove(token[0]);
                lastMove.set(System.currentTimeMillis());
                events.add(new Event(part, response instanceof TLRPC.TL_boolTrue ? null : error != null && error.text != null ? error.text : "PART_NOT_SAVED", false));
            }, null, null, 0, ConnectionsManager.DEFAULT_DATACENTER_ID, ConnectionsManager.ConnectionTypeUpload | ((part % 4) << 16), true);
            tokens.add(token[0]);
        }
    }

    private TLRPC.InputFile pipe(MessageObject message, long size, String name) throws Failure, InterruptedException {
        Pipe pipe = new Pipe(new Source(message, "", false), size);
        MessagesController controller = MessagesController.getInstance(account);
        if (pipe.parts > (UserConfig.getInstance(account).isPremium() ? controller.config.uploadMaxFilePartsPremium.get() : controller.config.uploadMaxFileParts.get())) {
            throw new Failure("FILE_TOO_BIG");
        }
        ArrayDeque<Integer> again = new ArrayDeque<>();
        int[] failures = new int[pipe.parts];
        int next = 0, done = 0, running = 0;
        try {
            while (done < pipe.parts) {
                check();
                while ((!again.isEmpty() || next < pipe.parts) && window.tryAcquire()) {
                    running++;
                    pipe.start(again.isEmpty() ? next++ : again.poll());
                }
                Event event = pipe.events.poll(running == 0 ? 50 : 500, TimeUnit.MILLISECONDS);
                if (event == null) {
                    if (running == 0 || !ApplicationLoader.isNetworkOnline()) {
                        pipe.lastMove.set(System.currentTimeMillis());
                    } else if (System.currentTimeMillis() - pipe.lastMove.get() > STALLED_MS) {
                        throw new Failure("STALLED");
                    }
                    continue;
                }
                running--;
                window.release();
                if (event.error == null) {
                    done++;
                    report(message, (int) (done * 100L / pipe.parts));
                    continue;
                }
                if (++failures[event.part] >= ATTEMPTS || event.error.startsWith("FILE_PARTS_INVALID")) {
                    throw new Failure(event.error);
                }
                if (!event.download || !pipe.source.recover(event.error)) {
                    int seconds = waitSeconds(event.error);
                    if (seconds > LONGEST_WAIT) {
                        throw new Failure(event.error);
                    }
                    Thread.sleep(seconds >= 0 ? seconds * 1000L + 300 : 300L * failures[event.part]);
                }
                again.add(event.part);
            }
        } finally {
            pipe.ended = true;
            window.release(running);
            for (int token : pipe.tokens) {
                ConnectionsManager.getInstance(account).cancelRequest(token, true);
            }
        }
        return inputFile(pipe.id, pipe.parts, pipe.big, name);
    }

    private void report(MessageObject message, int percent) {
        AtomicInteger kept = percents.get(message);
        if (kept != null && kept.getAndSet(percent) != percent && shown == message) {
            control.onProgress(percent);
        }
    }

    private void check() throws Failure {
        if (closed || control.isStopped()) {
            throw new Failure("STOPPED");
        }
    }

    // Requests

    interface Reader {
        void read(TLObject response);
    }

    /** @return how long the server asks to wait, or -1 if that is not what it says */
    static int waitSeconds(String error) {
        for (String prefix : new String[]{"FLOOD_WAIT_", "FLOOD_PREMIUM_WAIT_", "SLOWMODE_WAIT_"}) {
            if (error.startsWith(prefix)) {
                try {
                    return Integer.parseInt(error.substring(prefix.length()));
                } catch (NumberFormatException e) {
                    return -1;
                }
            }
        }
        return -1;
    }

    /** Nothing was sent when the server asks to wait, so the same request can go again. */
    TLObject call(TLObject req, boolean sends) throws Failure, InterruptedException {
        return call(req, sends, null);
    }

    /** @param first sees the answer as it came: the updates in it are taken out when they are processed */
    TLObject call(TLObject req, boolean sends, Reader first) throws Failure, InterruptedException {
        for (int attempt = 0; ; attempt++) {
            try {
                return callOnce(req, sends, first);
            } catch (Failure e) {
                int seconds = waitSeconds(e.error);
                if (seconds < 0 || seconds > LONGEST_WAIT || attempt == 3) {
                    throw e;
                }
                for (long end = System.currentTimeMillis() + seconds * 1000L + 500; System.currentTimeMillis() < end; ) {
                    check();
                    Thread.sleep(200);
                }
            }
        }
    }

    private TLObject callOnce(TLObject req, boolean sends, Reader first) throws Failure, InterruptedException {
        TLObject[] result = new TLObject[1];
        call(req, response -> {
            result[0] = response;
            if (sends && response instanceof TLRPC.Updates) {
                try {
                    if (first != null) {
                        first.read(response);
                    }
                    MessagesController.getInstance(account).processUpdates((TLRPC.Updates) response, false);
                } catch (Exception e) {
                    // It is sent all the same.
                    FileLog.e(e);
                }
            }
        }, sends ? ConnectionsManager.RequestFlagInvokeAfter | ConnectionsManager.RequestFlagCanCompress : 0, ConnectionsManager.DEFAULT_DATACENTER_ID, ConnectionsManager.ConnectionTypeGeneric);
        return result[0];
    }

    private void call(TLObject req, Reader reader, int flags, int dc, int type) throws Failure, InterruptedException {
        // Once a message is on its way its answer is waited for, even after a stop: giving up would send it twice.
        boolean sends = (flags & ConnectionsManager.RequestFlagInvokeAfter) != 0;
        if (!sends) {
            check();
        }
        CountDownLatch answered = new CountDownLatch(1);
        String[] failure = new String[1];
        int token = ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
            try {
                if (error != null || response == null) {
                    failure[0] = error != null && error.text != null ? error.text : "NO_ANSWER";
                } else if (reader != null) {
                    // Here, because the answer is freed after this.
                    reader.read(response);
                }
            } catch (Throwable e) {
                FileLog.e(e);
                failure[0] = "BAD_ANSWER";
            } finally {
                answered.countDown();
            }
        }, null, null, flags, dc, type, true);
        while (!answered.await(500, TimeUnit.MILLISECONDS)) {
            if (!sends && (closed || control.isStopped())) {
                ConnectionsManager.getInstance(account).cancelRequest(token, true);
                throw new Failure("STOPPED");
            }
        }
        if (failure[0] != null) {
            throw new Failure(failure[0]);
        }
    }
}
