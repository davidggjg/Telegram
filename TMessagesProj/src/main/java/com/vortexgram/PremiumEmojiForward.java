/*
 * This is the source code of VortexGram for Android.
 *
 * Keeps premium emoji in messages that are forwarded without their author.
 */
package com.vortexgram;

import com.exteragram.messenger.utils.text.LocalCustomEmojiUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.FileRefController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.Utilities;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_update;
import org.telegram.ui.Components.AnimatedEmojiDrawable;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Without Premium the server takes the premium emoji out of a message that is forwarded without its author. It leaves
 * them in what an account writes to its own Saved Messages, and what is forwarded from there carries no author. So the
 * message goes to Saved Messages first, on from there, and is deleted there again. Should the server not play along,
 * the emoji are sent as links that this app and similar ones draw as the emoji, and after that as it was before.
 */
public final class PremiumEmojiForward {

    /** One at a time, so that messages arrive in their order. */
    private static final ExecutorService QUEUE = Executors.newSingleThreadExecutor();
    /** False once the server was seen to remove the emoji, or to add an author, on this way. */
    private static volatile boolean savedWorks = true;

    private PremiumEmojiForward() {
    }

    public static boolean applies(int account, List<MessageObject> messages, long peer) {
        if (UserConfig.getInstance(account).isPremium() || DialogObject.isEncryptedDialog(peer) || peer == UserConfig.getInstance(account).getClientUserId()) {
            return false;
        }
        for (MessageObject message : messages) {
            if (hasPremiumEmoji(account, message) && canCopy(message)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasPremiumEmoji(int account, MessageObject message) {
        if (message == null || message.messageOwner == null || message.messageOwner.entities == null) {
            return false;
        }
        for (TLRPC.MessageEntity entity : message.messageOwner.entities) {
            if (entity instanceof TLRPC.TL_messageEntityCustomEmoji
                    && !MessageObject.isFreeEmoji(AnimatedEmojiDrawable.findDocument(account, ((TLRPC.TL_messageEntityCustomEmoji) entity).document_id))) {
                return true;
            }
        }
        return false;
    }

    /** Whether the message can be written again as it is. What has buttons would lose them. */
    static boolean canCopy(MessageObject message) {
        if (message == null || message.messageOwner == null || message.getId() <= 0 || message.scheduled) {
            return false;
        }
        TLRPC.Message owner = message.messageOwner;
        if (owner.rich_message != null || owner.ttl != 0 || owner.reply_markup instanceof TLRPC.TL_replyInlineMarkup) {
            return false;
        }
        return isText(message) ? owner.message != null && !owner.message.isEmpty() : DirectCopy.canSend(message);
    }

    private static boolean isText(MessageObject message) {
        TLRPC.MessageMedia media = message.messageOwner.media;
        return media == null || media instanceof TLRPC.TL_messageMediaEmpty || media instanceof TLRPC.TL_messageMediaWebPage;
    }

    /** One message, or all of an album. */
    private static List<List<MessageObject>> units(List<MessageObject> messages) {
        List<List<MessageObject>> units = new ArrayList<>();
        long album = 0;
        for (MessageObject message : messages) {
            long id = message.messageOwner.grouped_id;
            if (id == 0 || id != album) {
                units.add(new ArrayList<>());
            }
            album = id;
            units.get(units.size() - 1).add(message);
        }
        return units;
    }

    /** @param ordinary forwards messages in the ordinary way. Called on the UI thread. */
    public static void forward(int account, List<MessageObject> messages, long peer, MessageObject topic, boolean notify, int scheduleDate, Utilities.Callback<ArrayList<MessageObject>> ordinary) {
        DirectCopy.Target target = target(account, peer, topic, notify, scheduleDate);
        ArrayList<MessageObject> part = new ArrayList<>();
        List<List<MessageObject>> special = new ArrayList<>();
        for (List<MessageObject> unit : units(messages)) {
            boolean emoji = false, can = true;
            for (MessageObject message : unit) {
                emoji |= hasPremiumEmoji(account, message);
                can &= canCopy(message);
            }
            if (emoji && can) {
                plain(part, ordinary);
                part = new ArrayList<>();
                special.add(unit);
            } else {
                special(account, special, target, peer, ordinary);
                special = new ArrayList<>();
                part.addAll(unit);
            }
        }
        plain(part, ordinary);
        special(account, special, target, peer, ordinary);
    }

    private static void plain(ArrayList<MessageObject> messages, Utilities.Callback<ArrayList<MessageObject>> ordinary) {
        if (!messages.isEmpty()) {
            QUEUE.execute(() -> onUiThread(() -> ordinary.run(messages)));
        }
    }

    /** Returns when it has run, so that what follows in the queue is sent after it. */
    private static void onUiThread(Runnable runnable) {
        CountDownLatch done = new CountDownLatch(1);
        AndroidUtilities.runOnUIThread(() -> {
            try {
                runnable.run();
            } finally {
                done.countDown();
            }
        });
        try {
            done.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            FileLog.e(e);
        }
    }

    private static void special(int account, List<List<MessageObject>> units, DirectCopy.Target target, long peer, Utilities.Callback<ArrayList<MessageObject>> ordinary) {
        if (units.isEmpty()) {
            return;
        }
        QUEUE.execute(() -> {
            DirectCopy server = new DirectCopy(account, CONTROL, false);
            try {
                List<List<MessageObject>> left = new ArrayList<>(units);
                if (savedWorks && throughSaved(account, server, units, target, peer)) {
                    return;
                }
                if (LocalCustomEmojiUtils.canUseLocalPremiumEmojis(account)) {
                    for (List<MessageObject> unit : units) {
                        if (send(account, server, unit, target, peer) == null) {
                            break;
                        }
                        left.remove(unit);
                    }
                }
                ArrayList<MessageObject> rest = new ArrayList<>();
                for (List<MessageObject> unit : left) {
                    rest.addAll(unit);
                }
                if (!rest.isEmpty()) {
                    onUiThread(() -> ordinary.run(rest));
                }
            } catch (InterruptedException e) {
                FileLog.e(e);
            } finally {
                server.close();
            }
        });
    }

    private static final DirectCopy.Control CONTROL = new DirectCopy.Control() {
        @Override
        public boolean isStopped() {
            return false;
        }

        @Override
        public void onProgress(int percent) {
        }

        @Override
        public void onRefused() {
        }
    };

    private static DirectCopy.Target target(int account, long peer, MessageObject topic, boolean notify, int scheduleDate) {
        MessagesController controller = MessagesController.getInstance(account);
        DirectCopy.Target target = new DirectCopy.Target();
        target.peer = controller.getInputPeer(peer);
        TLRPC.ChatFull full = DialogObject.isChatDialog(peer) ? controller.getChatFull(-peer) : null;
        if (full != null && full.default_send_as != null) {
            target.sendAs = controller.getInputPeer(full.default_send_as);
        }
        if (topic != null && topic.getId() != 1) {
            target.replyTo = SendMessagesHelper.getInstance(account).createReplyInput(target.peer, topic.getId(), topic.getId(), null);
        }
        target.silent = !notify || MessagesController.getNotificationsSettings(account).getBoolean("silent_" + peer, false);
        target.scheduleDate = scheduleDate;
        return target;
    }

    /** What the server made of the messages that were sent. */
    static final class Sent {
        final ArrayList<Integer> ids = new ArrayList<>();
        int emoji;
        boolean author;

        void read(TLObject response) {
            if (response instanceof TLRPC.TL_updateShortSentMessage) {
                ids.add(((TLRPC.TL_updateShortSentMessage) response).id);
                count(((TLRPC.TL_updateShortSentMessage) response).entities);
            } else if (response instanceof TLRPC.Updates) {
                for (TLRPC.Update update : ((TLRPC.Updates) response).updates) {
                    TLRPC.Message message = null;
                    if (update instanceof TL_update.TL_updateNewMessage) {
                        message = ((TL_update.TL_updateNewMessage) update).message;
                    } else if (update instanceof TL_update.TL_updateNewChannelMessage) {
                        message = ((TL_update.TL_updateNewChannelMessage) update).message;
                    } else if (update instanceof TL_update.TL_updateNewScheduledMessage) {
                        message = ((TL_update.TL_updateNewScheduledMessage) update).message;
                    }
                    if (message != null) {
                        ids.add(message.id);
                        author |= message.fwd_from != null;
                        count(message.entities);
                    }
                }
            }
        }

        private void count(ArrayList<TLRPC.MessageEntity> entities) {
            if (entities != null) {
                for (TLRPC.MessageEntity entity : entities) {
                    if (entity instanceof TLRPC.TL_messageEntityCustomEmoji) {
                        emoji++;
                    }
                }
            }
        }
    }

    private static boolean throughSaved(int account, DirectCopy server, List<List<MessageObject>> units, DirectCopy.Target target, long peer) throws InterruptedException {
        DirectCopy.Target saved = new DirectCopy.Target();
        saved.peer = new TLRPC.TL_inputPeerSelf();
        saved.silent = true;
        ArrayList<Integer> ids = new ArrayList<>();
        try {
            int emoji = 0;
            for (List<MessageObject> unit : units) {
                Sent copy = send(account, server, unit, saved, 0);
                if (copy == null || copy.ids.size() != unit.size()) {
                    if (copy != null) {
                        ids.addAll(copy.ids);
                    }
                    return false;
                }
                ids.addAll(copy.ids);
                if (copy.emoji == 0) {
                    savedWorks = false;
                    return false;
                }
                emoji += copy.emoji;
            }
            Sent sent = new Sent();
            server.call(forwardSaved(ids, target), true, sent::read);
            if (sent.ids.size() == ids.size() && (sent.author || sent.emoji < emoji)) {
                FileLog.d("VortexGram: forwarding from Saved Messages changed the message, author " + sent.author + ", emoji " + sent.emoji + " of " + emoji);
                savedWorks = false;
                if (sent.author && target.scheduleDate == 0) {
                    // The name of this account must not stand in a chat where it was not meant to.
                    AndroidUtilities.runOnUIThread(() -> MessagesController.getInstance(account).deleteMessages(sent.ids, null, null, peer, 0, true, 0));
                    return false;
                }
            }
            return true;
        } catch (DirectCopy.Failure e) {
            FileLog.e("VortexGram: premium emoji through Saved Messages: " + e.error);
            return false;
        } finally {
            if (!ids.isEmpty()) {
                delete(account, server, ids);
            }
        }
    }

    static TLRPC.TL_messages_forwardMessages forwardSaved(List<Integer> ids, DirectCopy.Target target) {
        TLRPC.TL_messages_forwardMessages req = new TLRPC.TL_messages_forwardMessages();
        req.from_peer = new TLRPC.TL_inputPeerSelf();
        req.to_peer = target.peer;
        req.silent = target.silent;
        for (Integer id : ids) {
            req.id.add(id);
            req.random_id.add(Utilities.random.nextLong());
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
        return req;
    }

    /** @param linksFor the chat to send the emoji to as links, 0 to send them as they are. Returns null if nothing was sent. */
    private static Sent send(int account, DirectCopy server, List<MessageObject> unit, DirectCopy.Target target, long linksFor) throws InterruptedException {
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                Sent sent = new Sent();
                TLObject req = request(account, unit, target, linksFor);
                if (linksFor != 0) {
                    TLObject response = server.call(req, true, sent::read);
                    if (response instanceof TLRPC.TL_updateShortSentMessage) {
                        // Carries only the id, the message itself comes with the difference.
                        MessagesController.getInstance(account).getDifference();
                    }
                } else {
                    // Not shown in Saved Messages, where it stays for a moment only.
                    TLObject response = server.call(req, false);
                    sent.read(response);
                    countUpdates(account, response);
                }
                return sent;
            } catch (DirectCopy.Failure e) {
                FileLog.e("VortexGram: premium emoji, sending failed: " + e.error);
                if (attempt > 0 || !FileRefController.isFileRefError(e.error)) {
                    return null;
                }
                for (MessageObject message : unit) {
                    try {
                        if (!isText(message)) {
                            server.refresh(message);
                        }
                    } catch (DirectCopy.Failure gone) {
                        return null;
                    }
                }
            }
        }
        return null;
    }

    /** The same entities, as they are sent. */
    private static ArrayList<TLRPC.MessageEntity> input(int account, List<TLRPC.MessageEntity> entities) {
        ArrayList<TLRPC.MessageEntity> result = new ArrayList<>();
        if (entities == null) {
            return result;
        }
        for (TLRPC.MessageEntity entity : entities) {
            if (entity instanceof TLRPC.TL_messageEntityMentionName) {
                TLRPC.InputUser user = MessagesController.getInstance(account).getInputUser(((TLRPC.TL_messageEntityMentionName) entity).user_id);
                if (user == null || user instanceof TLRPC.TL_inputUserEmpty) {
                    continue;
                }
                TLRPC.TL_inputMessageEntityMentionName mention = new TLRPC.TL_inputMessageEntityMentionName();
                mention.offset = entity.offset;
                mention.length = entity.length;
                mention.user_id = user;
                entity = mention;
            }
            result.add(entity);
        }
        return result;
    }

    static TLObject request(int account, List<MessageObject> unit, DirectCopy.Target target, long linksFor) {
        ArrayList<DirectCopy.Item> items = new ArrayList<>();
        ArrayList<TLRPC.InputMedia> media = new ArrayList<>();
        for (MessageObject message : unit) {
            ArrayList<TLRPC.MessageEntity> entities = input(account, message.messageOwner.entities);
            if (linksFor != 0) {
                LocalCustomEmojiUtils.replaceCustomEmojis(account, linksFor, entities);
            }
            items.add(new DirectCopy.Item(message, message.messageOwner.message, entities));
            if (!isText(message)) {
                TLRPC.MessageMedia existing = message.messageOwner.media;
                media.add(existing instanceof TLRPC.TL_messageMediaPhoto ? DirectCopy.ofPhoto(existing.photo) : DirectCopy.ofDocument(existing.document));
            }
        }
        if (!media.isEmpty()) {
            return DirectCopy.request(items, media, target, true);
        }
        MessageObject message = unit.get(0);
        TLRPC.TL_messages_sendMessage req = new TLRPC.TL_messages_sendMessage();
        req.peer = target.peer;
        req.message = message.messageOwner.message;
        req.random_id = Utilities.random.nextLong();
        req.silent = target.silent;
        req.invert_media = message.messageOwner.invert_media;
        req.no_webpage = !(message.messageOwner.media instanceof TLRPC.TL_messageMediaWebPage);
        req.entities = items.get(0).entities;
        if (!req.entities.isEmpty()) {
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

    /** Tells the app that it has seen these updates, or it would ask for them again. */
    private static void countUpdates(int account, TLObject response) {
        MessagesController controller = MessagesController.getInstance(account);
        if (response instanceof TLRPC.TL_updateShortSentMessage) {
            TLRPC.TL_updateShortSentMessage sent = (TLRPC.TL_updateShortSentMessage) response;
            int pts = sent.pts, date = sent.date, count = sent.pts_count;
            Utilities.stageQueue.postRunnable(() -> controller.processNewDifferenceParams(-1, pts, date, count));
        } else if (response instanceof TLRPC.Updates) {
            int date = ((TLRPC.Updates) response).date;
            for (TLRPC.Update update : ((TLRPC.Updates) response).updates) {
                if (update instanceof TL_update.TL_updateNewMessage) {
                    int pts = ((TL_update.TL_updateNewMessage) update).pts, count = ((TL_update.TL_updateNewMessage) update).pts_count;
                    Utilities.stageQueue.postRunnable(() -> controller.processNewDifferenceParams(-1, pts, date, count));
                }
            }
        }
    }

    private static void delete(int account, DirectCopy server, List<Integer> ids) throws InterruptedException {
        TLRPC.TL_messages_deleteMessages req = new TLRPC.TL_messages_deleteMessages();
        req.revoke = true;
        req.id.addAll(ids);
        try {
            TLObject response = server.call(req, false);
            if (response instanceof TLRPC.TL_messages_affectedMessages) {
                int pts = ((TLRPC.TL_messages_affectedMessages) response).pts, count = ((TLRPC.TL_messages_affectedMessages) response).pts_count;
                Utilities.stageQueue.postRunnable(() -> MessagesController.getInstance(account).processNewDifferenceParams(-1, pts, -1, count));
            }
        } catch (DirectCopy.Failure e) {
            FileLog.e("VortexGram: a copy stays in Saved Messages: " + e.error);
        }
    }
}
