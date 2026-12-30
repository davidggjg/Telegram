/*
 * This is the source code of VortexGram for Android.
 *
 * Whether the sender of a message is in the group, whatever the list of members shows.
 */
package com.vortexgram;

import android.content.DialogInterface;
import android.text.TextUtils;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;

public final class MemberCheck {

    private MemberCheck() {
    }

    /** For those who can remove people from this group, about everybody but themselves. */
    public static boolean isAvailable(TLRPC.Chat chat, MessageObject message) {
        return ChatObject.isChannel(chat) && chat.megagroup && !chat.monoforum && ChatObject.canBlockUsers(chat)
                && message != null && message.messageOwner != null && message.getId() > 0 && !message.isOut()
                && message.messageOwner.from_id != null;
    }

    /** The same for the recent actions, where a message is still found after its sender deleted it. */
    public static boolean isAvailableInLog(TLRPC.Chat chat, MessageObject message) {
        return ChatObject.isChannel(chat) && chat.megagroup && !chat.monoforum && ChatObject.canBlockUsers(chat)
                && message != null && message.currentEvent != null && message.messageOwner != null && message.messageOwner.from_id != null
                && MessageObject.getPeerId(message.messageOwner.from_id) != UserConfig.getInstance(message.currentAccount).getClientUserId();
    }

    /** Must be called on the UI thread. */
    public static void show(BaseFragment fragment, TLRPC.Chat chat, MessageObject message) {
        if (isAvailable(chat, message)) {
            start(fragment, chat, message);
        }
    }

    /** Must be called on the UI thread. */
    public static void showFromLog(BaseFragment fragment, TLRPC.Chat chat, MessageObject message) {
        if (isAvailableInLog(chat, message)) {
            start(fragment, chat, message);
        }
    }

    private static void start(BaseFragment fragment, TLRPC.Chat chat, MessageObject message) {
        if (fragment.getParentActivity() == null) {
            return;
        }
        long senderId = MessageObject.getPeerId(message.messageOwner.from_id);
        if (senderId == -chat.id) {
            // An admin who writes in the name of the group.
            showResult(fragment, chat, senderId, null, LocaleController.getString(R.string.VortexSenderAnonymous), false);
            return;
        }
        ask(fragment, chat, senderId, inputPeer(fragment.getCurrentAccount(), chat, senderId, message.getRealId()), true);
    }

    /** A sender the app only knows from this message can be named to the server by the message alone. */
    private static TLRPC.InputPeer inputPeer(int account, TLRPC.Chat chat, long senderId, int messageId) {
        MessagesController controller = MessagesController.getInstance(account);
        if (senderId > 0) {
            TLRPC.User user = controller.getUser(senderId);
            if (user != null && !user.min && user.access_hash != 0) {
                return MessagesController.getInputPeer(user);
            }
            TLRPC.TL_inputPeerUserFromMessage peer = new TLRPC.TL_inputPeerUserFromMessage();
            peer.peer = controller.getInputPeer(-chat.id);
            peer.msg_id = messageId;
            peer.user_id = senderId;
            return peer;
        }
        TLRPC.Chat sender = controller.getChat(-senderId);
        if (sender != null && !sender.min && sender.access_hash != 0) {
            return MessagesController.getInputPeer(sender);
        }
        TLRPC.TL_inputPeerChannelFromMessage peer = new TLRPC.TL_inputPeerChannelFromMessage();
        peer.peer = controller.getInputPeer(-chat.id);
        peer.msg_id = messageId;
        peer.channel_id = -senderId;
        return peer;
    }

    private static void ask(BaseFragment fragment, TLRPC.Chat chat, long senderId, TLRPC.InputPeer sender, boolean offerBan) {
        int account = fragment.getCurrentAccount();
        AlertDialog progress = new AlertDialog(fragment.getParentActivity(), AlertDialog.ALERT_TYPE_SPINNER);
        progress.showDelayed(300);
        TLRPC.TL_channels_getParticipant req = new TLRPC.TL_channels_getParticipant();
        req.channel = MessagesController.getInputChannel(chat);
        req.participant = sender;
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            progress.dismiss();
            if (fragment.getParentActivity() == null) {
                return;
            }
            if (response instanceof TLRPC.TL_channels_channelParticipant) {
                TLRPC.TL_channels_channelParticipant result = (TLRPC.TL_channels_channelParticipant) response;
                MessagesController.getInstance(account).putUsers(result.users, false);
                MessagesController.getInstance(account).putChats(result.chats, false);
                TLRPC.ChannelParticipant participant = result.participant;
                showResult(fragment, chat, senderId, sender, describe(account, chat, participant), canBan(participant) && (offerBan || !isBanned(participant)));
            } else if (error != null && "USER_NOT_PARTICIPANT".equals(error.text)) {
                showResult(fragment, chat, senderId, sender, describe(account, chat, null), true);
            } else {
                showError(fragment, error);
            }
        }));
    }

    private static boolean isBanned(TLRPC.ChannelParticipant participant) {
        return participant instanceof TLRPC.TL_channelParticipantBanned && participant.banned_rights != null && participant.banned_rights.view_messages;
    }

    private static boolean canBan(TLRPC.ChannelParticipant participant) {
        return !(participant instanceof TLRPC.TL_channelParticipantCreator)
                && !(participant instanceof TLRPC.TL_channelParticipantAdmin && !participant.can_edit);
    }

    private static String describe(int account, TLRPC.Chat chat, TLRPC.ChannelParticipant participant) {
        StringBuilder text = new StringBuilder();
        if (participant == null || participant instanceof TLRPC.TL_channelParticipantLeft) {
            text.append(LocaleController.getString(R.string.VortexSenderNotMember));
            if (!chat.join_to_send && (chat.has_link || ChatObject.isPublic(chat))) {
                text.append("\n\n").append(LocaleController.getString(R.string.VortexSenderOpenGroup));
            }
            return text.toString();
        }
        if (isBanned(participant)) {
            text.append(LocaleController.getString(R.string.VortexSenderBanned));
        } else if (participant instanceof TLRPC.TL_channelParticipantCreator) {
            text.append(LocaleController.getString(R.string.VortexSenderOwner));
        } else if (participant instanceof TLRPC.TL_channelParticipantAdmin) {
            text.append(LocaleController.getString(R.string.VortexSenderAdmin));
        } else if (participant instanceof TLRPC.TL_channelParticipantBanned) {
            text.append(LocaleController.getString(participant.left ? R.string.VortexSenderRestrictedLeft : R.string.VortexSenderRestricted));
        } else {
            text.append(LocaleController.getString(R.string.VortexSenderMember));
        }
        if (participant.date != 0) {
            text.append('\n').append(LocaleController.formatString(isBanned(participant) ? R.string.VortexSenderSince : R.string.VortexSenderJoined,
                    LocaleController.formatDateTime(participant.date, true)));
        }
        if (participant.kicked_by != 0) {
            text.append('\n').append(LocaleController.formatString(R.string.VortexSenderBannedBy, name(account, participant.kicked_by)));
        }
        return text.toString();
    }

    private static String name(int account, long id) {
        String name = DialogObject.getName(account, id);
        return TextUtils.isEmpty(name) ? Long.toString(Math.abs(id)) : name;
    }

    private static void showResult(BaseFragment fragment, TLRPC.Chat chat, long senderId, TLRPC.InputPeer sender, String status, boolean canBan) {
        StringBuilder text = new StringBuilder(status).append("\n\n");
        if (senderId < 0 && sender != null) {
            text.append(LocaleController.getString(R.string.VortexSenderChannel)).append("\n\n");
        }
        text.append("ID: ").append(Math.abs(senderId));
        AlertDialog.Builder builder = new AlertDialog.Builder(fragment.getParentActivity(), fragment.getResourceProvider());
        builder.setTitle(name(fragment.getCurrentAccount(), senderId));
        builder.setMessage(text.toString());
        builder.setPositiveButton(LocaleController.getString(R.string.OK), null);
        boolean ban = canBan && sender != null && senderId != UserConfig.getInstance(fragment.getCurrentAccount()).getClientUserId();
        if (ban) {
            builder.setNegativeButton(LocaleController.getString(R.string.VortexSenderBan), (dialog, which) -> confirmBan(fragment, chat, senderId, sender));
        }
        AlertDialog dialog = builder.create();
        fragment.showDialog(dialog);
        if (ban) {
            TextView button = (TextView) dialog.getButton(DialogInterface.BUTTON_NEGATIVE);
            if (button != null) {
                button.setTextColor(Theme.getColor(Theme.key_text_RedBold, fragment.getResourceProvider()));
            }
        }
    }

    private static void confirmBan(BaseFragment fragment, TLRPC.Chat chat, long senderId, TLRPC.InputPeer sender) {
        if (fragment.getParentActivity() == null) {
            return;
        }
        boolean delete = ChatObject.canUserDoAdminAction(chat, ChatObject.ACTION_DELETE_MESSAGES);
        AlertDialog.Builder builder = new AlertDialog.Builder(fragment.getParentActivity(), fragment.getResourceProvider());
        builder.setTitle(LocaleController.getString(R.string.VortexSenderBan));
        builder.setMessage(LocaleController.formatString(delete ? R.string.VortexSenderBanDeleteInfo : R.string.VortexSenderBanInfo,
                name(fragment.getCurrentAccount(), senderId)));
        builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        builder.setPositiveButton(LocaleController.getString(R.string.VortexSenderBan), (dialog, which) -> ban(fragment, chat, senderId, sender, delete));
        AlertDialog dialog = builder.create();
        fragment.showDialog(dialog);
        dialog.redPositive();
    }

    private static void ban(BaseFragment fragment, TLRPC.Chat chat, long senderId, TLRPC.InputPeer sender, boolean delete) {
        int account = fragment.getCurrentAccount();
        TLRPC.TL_channels_editBanned req = new TLRPC.TL_channels_editBanned();
        req.channel = MessagesController.getInputChannel(chat);
        req.participant = sender;
        TLRPC.TL_chatBannedRights rights = new TLRPC.TL_chatBannedRights();
        rights.view_messages = rights.send_messages = rights.send_media = rights.send_stickers = rights.send_gifs = rights.send_games = true;
        rights.send_inline = rights.embed_links = rights.send_polls = rights.change_info = rights.invite_users = rights.pin_messages = true;
        rights.edit_rank = rights.send_reactions = true;
        req.banned_rights = rights;
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
            if (error != null) {
                AndroidUtilities.runOnUIThread(() -> showError(fragment, error));
                return;
            }
            if (response instanceof TLRPC.Updates) {
                MessagesController.getInstance(account).processUpdates((TLRPC.Updates) response, false);
            }
            if (delete) {
                MessagesStorage.getInstance(account).deleteUserChatHistory(-chat.id, Math.abs(senderId));
                deleteMessages(account, chat, sender);
            }
            AndroidUtilities.runOnUIThread(() -> {
                MessagesController.getInstance(account).loadFullChat(chat.id, 0, true);
                if (fragment.getParentActivity() != null) {
                    // What the server says now, not what was asked of it.
                    ask(fragment, chat, senderId, sender, false);
                }
            }, 1000);
        });
    }

    private static void deleteMessages(int account, TLRPC.Chat chat, TLRPC.InputPeer sender) {
        TLRPC.TL_channels_deleteParticipantHistory req = new TLRPC.TL_channels_deleteParticipantHistory();
        req.channel = MessagesController.getInputChannel(chat);
        req.participant = sender;
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> {
            if (!(response instanceof TLRPC.TL_messages_affectedHistory)) {
                return;
            }
            TLRPC.TL_messages_affectedHistory result = (TLRPC.TL_messages_affectedHistory) response;
            MessagesController.getInstance(account).processNewChannelDifferenceParams(result.pts, result.pts_count, chat.id);
            if (result.offset > 0) {
                deleteMessages(account, chat, sender);
            }
        });
    }

    private static void showError(BaseFragment fragment, TLRPC.TL_error error) {
        if (fragment.getParentActivity() == null) {
            return;
        }
        String text = LocaleController.getString(R.string.VortexSenderFailed);
        BulletinFactory.of(fragment).createErrorBulletin(error != null && error.text != null ? text + "\n" + error.text : text).show();
    }
}
