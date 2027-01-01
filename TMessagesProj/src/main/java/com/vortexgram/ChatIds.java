/*
 * This is the source code of VortexGram for Android.
 *
 * The id of a chat, in the places where the profile with its id row is out of reach.
 */
package com.vortexgram;

import android.text.TextUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.BulletinFactory;

import tw.nekomimi.nekogram.NekoConfig;
import xyz.nextalone.nagram.NaConfig;

public final class ChatIds {

    private ChatIds() {
    }

    /** As the profile writes it: with the prefix that bots use when the setting says so. */
    public static long of(TLRPC.Chat chat) {
        return of(chat.id, ChatObject.isChannel(chat), NaConfig.INSTANCE.getIdDcType().Int() == NekoConfig.ID_TYPE_BOT_API);
    }

    static long of(long id, boolean channel, boolean forBots) {
        return !forBots ? id : channel ? -1000000000000L - id : -id;
    }

    /** Null if there is nothing to show. */
    public static CharSequence menuText(TLRPC.User user, TLRPC.Chat chat) {
        if (chat == null && user == null) {
            return null;
        }
        // The id is a number in a line that may be written from the right: keep the minus in front of it.
        return LocaleController.formatString(R.string.VortexChatId, "\u2066" + (chat != null ? of(chat) : user.id) + "\u2069");
    }

    public static void copy(BaseFragment fragment, TLRPC.User user, TLRPC.Chat chat) {
        if (chat == null && user == null) {
            return;
        }
        String id = String.valueOf(chat != null ? of(chat) : user.id);
        if (!TextUtils.isEmpty(id) && AndroidUtilities.addToClipboard(id)) {
            BulletinFactory.of(fragment).createCopyBulletin(LocaleController.formatString(R.string.VortexChatIdCopied, id)).show();
        }
    }
}
