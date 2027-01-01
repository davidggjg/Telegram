package com.vortexgram;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.telegram.tgnet.TLRPC;
import org.telegram.tgnet.tl.TL_update;

import java.util.Arrays;

public class PremiumEmojiForwardTest {

    private static DirectCopy.Target target() {
        DirectCopy.Target target = new DirectCopy.Target();
        target.peer = new TLRPC.TL_inputPeerChannel();
        return target;
    }

    private static TLRPC.Message message(int id, boolean emoji) {
        TLRPC.TL_message message = new TLRPC.TL_message();
        message.id = id;
        if (emoji) {
            message.entities.add(new TLRPC.TL_messageEntityCustomEmoji());
        }
        return message;
    }

    @Test
    public void goesOnFromSavedMessages() {
        TLRPC.TL_messages_forwardMessages req = PremiumEmojiForward.forwardSaved(Arrays.asList(3, 4), target());
        assertTrue(req.from_peer instanceof TLRPC.TL_inputPeerSelf);
        assertEquals(Arrays.asList(3, 4), req.id);
        assertEquals(2, req.random_id.size());
        // The server takes the emoji out when it is told to leave out the author.
        assertFalse(req.drop_author);
        assertEquals(0, req.flags & (512 | 1024 | 8192));
    }

    @Test
    public void keepsTopicTimeAndSender() {
        DirectCopy.Target target = target();
        TLRPC.TL_inputReplyToMessage topic = new TLRPC.TL_inputReplyToMessage();
        topic.reply_to_msg_id = 12;
        target.replyTo = topic;
        target.scheduleDate = 99;
        target.sendAs = new TLRPC.TL_inputPeerChannel();
        TLRPC.TL_messages_forwardMessages req = PremiumEmojiForward.forwardSaved(Arrays.asList(3), target);
        assertEquals(12, req.top_msg_id);
        assertEquals(99, req.schedule_date);
        assertEquals(target.sendAs, req.send_as);
        assertEquals(512 | 1024 | 8192, req.flags & (512 | 1024 | 8192));
    }

    @Test
    public void readsWhatTheServerMadeOfIt() {
        TLRPC.TL_updates updates = new TLRPC.TL_updates();
        TL_update.TL_updateNewMessage first = new TL_update.TL_updateNewMessage();
        first.message = message(5, true);
        TL_update.TL_updateNewChannelMessage second = new TL_update.TL_updateNewChannelMessage();
        second.message = message(6, false);
        updates.updates.add(first);
        updates.updates.add(second);
        PremiumEmojiForward.Sent sent = new PremiumEmojiForward.Sent();
        sent.read(updates);
        assertEquals(Arrays.asList(5, 6), sent.ids);
        assertEquals(1, sent.emoji);
        assertFalse(sent.author);

        second.message.fwd_from = new TLRPC.TL_messageFwdHeader();
        sent = new PremiumEmojiForward.Sent();
        sent.read(updates);
        assertTrue(sent.author);
    }
}
