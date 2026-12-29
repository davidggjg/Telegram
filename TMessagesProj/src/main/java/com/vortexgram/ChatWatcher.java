/*
 * This is the source code of VortexGram for Android.
 *
 * Looks at every message that arrives: words to be told about, and chats whose media is saved at once.
 */
package com.vortexgram;

import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.text.TextUtils;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

import com.radolyn.ayugram.messages.AyuSavePreferences;
import com.radolyn.ayugram.utils.AyuMessageUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.DialogObject;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.ConnectionsManager;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.LaunchActivity;

import java.util.ArrayList;
import java.util.Locale;

import tw.nekomimi.nekogram.helpers.MessageHelper;
import xyz.nextalone.nagram.NaConfig;

public final class ChatWatcher {

    private static final String CHANNEL = "vortex_words";
    /** After a day without a connection, what was written long ago is no news. */
    private static final int MAX_AGE_SECONDS = 24 * 60 * 60;

    private static final long MB = 1024 * 1024;
    private static final long MIN_FREE_BYTES = 2048 * MB;
    private static final int FETCH_AGE_SECONDS = 60 * 60;

    private static String parsedFrom;
    private static String[] words = new String[0];

    private ChatWatcher() {
    }

    /** Called on the UI thread for messages that arrived, not for history that was loaded. */
    public static void onNewMessages(int account, long dialogId, ArrayList<MessageObject> messages) {
        try {
            if (isAutoSave(account, dialogId)) {
                BulkDownloader.saveNew(account, dialogId, messages, false);
            } else {
                BulkDownloader.saveNew(account, dialogId, worthFetching(account, dialogId, messages), true);
            }
            String[] words = getWords();
            if (words.length == 0) {
                return;
            }
            int now = ConnectionsManager.getInstance(account).getCurrentTime();
            for (int a = 0; a < messages.size(); a++) {
                MessageObject message = messages.get(a);
                if (message.isOut() || message.messageOwner == null || message.messageOwner.date < now - MAX_AGE_SECONDS) {
                    continue;
                }
                String word = find(message.messageOwner.message, words);
                if (word != null && !isOnScreen(account, dialogId) && !MessageHelper.getInstance(account).isBlockedOrFiltered(message)) {
                    show(account, dialogId, message, word);
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    // --- words

    /** One word or phrase per line, or separated by commas. */
    static String[] getWords() {
        String setting = NaConfig.INSTANCE.getVortexWords().String();
        if (!TextUtils.equals(setting, parsedFrom)) {
            ArrayList<String> result = new ArrayList<>();
            for (String word : (setting == null ? "" : setting).split("[,\\n]")) {
                word = word.trim().toLowerCase(Locale.ROOT);
                if (!word.isEmpty() && !result.contains(word)) {
                    result.add(word);
                }
            }
            words = result.toArray(new String[0]);
            parsedFrom = setting;
        }
        return words;
    }

    public static int getWordsCount() {
        return getWords().length;
    }

    /** Anywhere in the text, because in Hebrew "the", "and" or "in" are written together with the word. */
    static String find(String text, String[] words) {
        if (TextUtils.isEmpty(text)) {
            return null;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        for (String word : words) {
            if (lower.contains(word)) {
                return word;
            }
        }
        return null;
    }

    private static boolean isOnScreen(int account, long dialogId) {
        if (ApplicationLoader.mainInterfacePaused || !ApplicationLoader.isScreenOn) {
            return false;
        }
        BaseFragment fragment = LaunchActivity.getSafeLastFragment();
        return fragment instanceof ChatActivity && fragment.getCurrentAccount() == account && ((ChatActivity) fragment).getDialogId() == dialogId;
    }

    private static void show(int account, long dialogId, MessageObject message, String word) {
        Context context = ApplicationLoader.applicationContext;
        String title = LocaleController.formatString(R.string.VortexWordFound, word);
        NotificationCompat.Builder builder = new NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.notification)
                .setContentTitle(title)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setWhen(message.messageOwner.date * 1000L)
                .setShowWhen(true);
        if (!AndroidUtilities.needShowPasscode()) {
            long sender = message.getSenderId();
            String chat = DialogObject.getName(account, dialogId);
            String from = sender == dialogId ? chat : DialogObject.getName(account, sender) + " · " + chat;
            builder.setContentText(from + ": " + message.messageOwner.message)
                    .setStyle(new NotificationCompat.BigTextStyle().setSummaryText(chat).bigText(from + "\n" + message.messageOwner.message));
        }
        Intent intent = new Intent(context, LaunchActivity.class);
        intent.setAction("com.tmessages.openchat" + account + "_" + dialogId + "_" + message.getId());
        intent.setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (DialogObject.isEncryptedDialog(dialogId)) {
            intent.putExtra("encId", DialogObject.getEncryptedChatId(dialogId));
        } else if (dialogId > 0) {
            intent.putExtra("userId", dialogId);
        } else {
            intent.putExtra("chatId", -dialogId);
        }
        if (message.getId() > 0) {
            intent.putExtra("message_id", message.getId());
        }
        intent.putExtra("currentAccount", account);
        builder.setContentIntent(PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(CHANNEL, LocaleController.getString(R.string.VortexWords), NotificationManager.IMPORTANCE_HIGH);
            context.getSystemService(NotificationManager.class).createNotificationChannel(channel);
        }
        NotificationManagerCompat.from(context).notify("vortex_word_" + account + "_" + dialogId, message.getId(), builder.build());
    }

    // --- fetching ahead

    /** A deleted picture can only be kept if it was here before it was deleted. */
    private static ArrayList<MessageObject> worthFetching(int account, long dialogId, ArrayList<MessageObject> messages) {
        ArrayList<MessageObject> result = new ArrayList<>();
        int scope = NaConfig.INSTANCE.getVortexFetchAhead().Int();
        if (scope == 0 || dialogId == 0 || DialogObject.isEncryptedDialog(dialogId) || dialogId == UserConfig.getInstance(account).getClientUserId()) {
            return result;
        }
        if (dialogId < 0) {
            TLRPC.Chat chat = MessagesController.getInstance(account).getChat(-dialogId);
            if (scope < (ChatObject.isChannelAndNotMegaGroup(chat) ? 3 : 2)) {
                return result;
            }
        }
        if (!AyuSavePreferences.saveDeletedMessageFor(account, dialogId, 0) || !AyuMessageUtils.shouldSaveMedia(account, dialogId)
                || FileLoader.getDirectory(FileLoader.MEDIA_DIR_CACHE).getUsableSpace() < MIN_FREE_BYTES) {
            return result;
        }
        boolean wifi = ApplicationLoader.isConnectedToWiFi();
        long limit = dialogId > 0 ? (wifi ? 64 : 16) * MB : (wifi ? 20 : 2) * MB;
        int now = ConnectionsManager.getInstance(account).getCurrentTime();
        for (int a = 0; a < messages.size(); a++) {
            MessageObject message = messages.get(a);
            if (message.isOut() || message.messageOwner == null || message.messageOwner.date < now - FETCH_AGE_SECONDS) {
                continue;
            }
            TLRPC.MessageMedia media = MessageObject.getMedia(message.messageOwner);
            if (media != null && media.ttl_seconds == 0 && (media.photo != null || media.document != null) && MessageObject.getMediaSize(media) <= limit) {
                result.add(message);
            }
        }
        return result;
    }

    // --- saving at once

    private static SharedPreferences autoSaveChats() {
        return ApplicationLoader.applicationContext.getSharedPreferences("vortex_auto_save", Context.MODE_PRIVATE);
    }

    private static String key(int account, long dialogId) {
        return UserConfig.getInstance(account).getClientUserId() + "_" + dialogId;
    }

    public static boolean isAutoSave(int account, long dialogId) {
        return autoSaveChats().getBoolean(key(account, dialogId), false);
    }

    public static void setAutoSave(int account, long dialogId, boolean on) {
        SharedPreferences.Editor editor = autoSaveChats().edit();
        if (on) {
            editor.putBoolean(key(account, dialogId), true);
            LeftChats.keepMedia(account, dialogId, MessagesController.getInstance(account).getChat(-dialogId));
        } else {
            editor.remove(key(account, dialogId));
        }
        editor.apply();
    }
}
