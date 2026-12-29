/*
 * This is the source code of VortexGram for Android.
 *
 * When an account was registered, and when a group or channel was created.
 */
package com.vortexgram;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.Cells.UserInfoCell;

import java.util.HashMap;
import java.util.HashSet;

import tw.nekomimi.nekogram.helpers.ProfileDateHelper;

public final class BirthDates {

    /** What to show in a profile: the date, and what it is the date of. */
    public static final class Entry {
        public final String date, label;

        private Entry(String date, String label) {
            this.date = date;
            this.label = label;
        }
    }

    private static final class Creation {
        int date;
        boolean upgraded;
    }

    // UI thread only
    private static final HashMap<Long, Creation> CREATED = new HashMap<>();
    private static final HashSet<Long> ASKED = new HashSet<>();

    private BirthDates() {
    }

    /**
     * Telegram tells the month only about strangers who wrote first. For everybody else it follows from the id,
     * because ids are given out in order, give or take a few months.
     */
    public static Entry ofUser(int account, long userId, TLRPC.UserFull info) {
        if (userId <= 0) {
            return null;
        }
        String month = info != null && info.settings != null ? info.settings.registration_month : null;
        if (month == null) {
            TLRPC.PeerSettings settings = MessagesController.getInstance(account).getPeerSettings(userId);
            month = settings != null ? settings.registration_month : null;
        }
        String label = LocaleController.getString(R.string.VortexRegistered);
        if (month != null) {
            try {
                return new Entry(UserInfoCell.displayDate(month), label);
            } catch (NumberFormatException ignore) {
            }
        }
        ProfileDateHelper.Estimate estimate = ProfileDateHelper.estimate(userId);
        if (estimate == null) {
            return null;
        }
        String date = LocaleController.formatYearMont(estimate.date, true);
        int format = estimate.position < 0 ? R.string.VortexRegisteredBefore : estimate.position > 0 ? R.string.VortexRegisteredAfter : R.string.VortexRegisteredAbout;
        return new Entry(LocaleController.formatString(format, date), label);
    }

    public static Entry ofChat(TLRPC.Chat chat) {
        if (chat == null) {
            return null;
        }
        // While we are in a channel its date is the day we joined.
        boolean joined = ChatObject.isChannel(chat) && ChatObject.isInChat(chat) && !chat.creator;
        Creation created = CREATED.get(chat.id);
        if (created != null) {
            String label = LocaleController.getString(created.upgraded ? R.string.VortexUpgraded : R.string.VortexCreated);
            if (joined && chat.date != 0) {
                label = LocaleController.formatString(R.string.VortexCreatedJoined, label, day(chat.date));
            }
            return new Entry(day(created.date), label);
        }
        if (chat.date == 0) {
            return null;
        }
        return new Entry(day(chat.date), LocaleController.getString(joined ? R.string.VortexJoined : R.string.VortexCreated));
    }

    private static String day(int date) {
        return LocaleController.formatYearMonthDay(date, true);
    }

    /** The first message of every channel and supergroup is the one about its creation. */
    public static void loadChat(int account, TLRPC.Chat chat, Runnable done) {
        if (!ChatObject.isChannel(chat) || LeftChats.isUnreachable(account, -chat.id) || CREATED.containsKey(chat.id) || !ASKED.add(chat.id)) {
            return;
        }
        long chatId = chat.id;
        TLRPC.TL_channels_getMessages req = new TLRPC.TL_channels_getMessages();
        req.channel = MessagesController.getInstance(account).getInputChannel(chatId);
        req.id.add(1);
        ConnectionsManager.getInstance(account).sendRequest(req, (response, error) -> AndroidUtilities.runOnUIThread(() -> {
            if (!(response instanceof TLRPC.messages_Messages)) {
                ASKED.remove(chatId);
                return;
            }
            for (TLRPC.Message message : ((TLRPC.messages_Messages) response).messages) {
                boolean upgraded = message.action instanceof TLRPC.TL_messageActionChannelMigrateFrom;
                if (message.id == 1 && message.date != 0 && (upgraded || message.action instanceof TLRPC.TL_messageActionChannelCreate)) {
                    Creation created = new Creation();
                    created.date = message.date;
                    created.upgraded = upgraded;
                    CREATED.put(chatId, created);
                    done.run();
                }
            }
        }));
    }
}
