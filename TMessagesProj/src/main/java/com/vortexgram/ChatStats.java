/*
 * This is the source code of VortexGram for Android.
 *
 * Who writes, when and how much.
 */
package com.vortexgram;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.R;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.BulletinFactory;

import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

public final class ChatStats {

    private static final int TOP = 10;

    private ChatStats() {
    }

    private static class Result {
        int messages, photos, videos, voices, files, deleted;
        int first, last;
        final int[] hours = new int[24];
        final int[] days = new int[8];
        final HashMap<Long, Integer> senders = new HashMap<>();
    }

    /** Must be called on the UI thread. */
    public static void show(BaseFragment fragment, long dialogId) {
        if (fragment.getParentActivity() == null) {
            return;
        }
        AlertDialog progress = new AlertDialog(fragment.getParentActivity(), AlertDialog.ALERT_TYPE_SPINNER);
        progress.showDelayed(300);
        int account = fragment.getCurrentAccount();
        StoredHistory.queue.postRunnable(() -> {
            StoredHistory history = new StoredHistory(account, dialogId);
            String text = null;
            try {
                Result result = count(history);
                if (result.messages > 0) {
                    text = describe(history, result);
                }
            } catch (Throwable e) {
                FileLog.e(e);
            }
            String finalText = text;
            AndroidUtilities.runOnUIThread(() -> {
                progress.dismiss();
                if (fragment.getParentActivity() == null) {
                    return;
                }
                if (finalText == null) {
                    BulletinFactory.of(fragment).createSimpleBulletin(R.raw.error, LocaleController.getString(R.string.VortexNothingStored)).show();
                    return;
                }
                AlertDialog.Builder builder = new AlertDialog.Builder(fragment.getParentActivity(), fragment.getResourceProvider());
                builder.setTitle(LocaleController.getString(R.string.VortexStats));
                builder.setMessage(finalText);
                builder.setPositiveButton(LocaleController.getString(R.string.OK), null);
                builder.setNeutralButton(LocaleController.getString(R.string.Copy), (dialog, which) -> {
                    AndroidUtilities.addToClipboard(finalText);
                    BulletinFactory.of(fragment).createCopyBulletin(LocaleController.getString(R.string.TextCopied)).show();
                });
                fragment.showDialog(builder.create());
            });
        });
    }

    private static Result count(StoredHistory history) throws Exception {
        Result result = new Result();
        Calendar calendar = Calendar.getInstance();
        history.read((message, deleted) -> {
            if (message instanceof TLRPC.TL_messageEmpty || message instanceof TLRPC.TL_messageService) {
                return;
            }
            result.messages++;
            if (deleted) {
                result.deleted++;
            }
            if (result.first == 0) {
                result.first = message.date;
            }
            result.last = message.date;
            calendar.setTimeInMillis(message.date * 1000L);
            result.hours[calendar.get(Calendar.HOUR_OF_DAY)]++;
            result.days[calendar.get(Calendar.DAY_OF_WEEK)]++;
            result.senders.merge(history.senderId(message), 1, Integer::sum);
            TLRPC.MessageMedia media = MessageObject.getMedia(message);
            if (media instanceof TLRPC.TL_messageMediaPhoto) {
                result.photos++;
            } else if (media != null && media.document != null) {
                TLRPC.Document document = media.document;
                if (MessageObject.isVoiceDocument(document)) {
                    result.voices++;
                } else if (MessageObject.isVideoDocument(document) || MessageObject.isRoundVideoDocument(document)) {
                    result.videos++;
                } else if (!MessageObject.isStickerDocument(document) && !MessageObject.isAnimatedStickerDocument(document, true) && !MessageObject.isVideoSticker(document)) {
                    result.files++;
                }
            }
        });
        return result;
    }

    private static String describe(StoredHistory history, Result result) {
        Locale locale = LocaleController.getInstance().getCurrentLocale();
        DateFormat date = DateFormat.getDateInstance(DateFormat.MEDIUM, locale);
        StringBuilder text = new StringBuilder();
        line(text, R.string.VortexStatsMessages, number(result.messages));
        line(text, R.string.VortexStatsPeriod, date.format(new Date(result.first * 1000L)) + " – " + date.format(new Date(result.last * 1000L)));
        int days = Math.max(1, (result.last - result.first) / 86400 + 1);
        line(text, R.string.VortexStatsPerDay, number(Math.round(result.messages / (float) days)));
        int hour = largest(result.hours);
        line(text, R.string.VortexStatsHour, String.format(Locale.US, "%02d:00–%02d:00", hour, (hour + 1) % 24));
        line(text, R.string.VortexStatsWeekday, new java.text.DateFormatSymbols(locale).getWeekdays()[largest(result.days)]);
        line(text, R.string.VortexStatsPhotos, number(result.photos));
        line(text, R.string.VortexStatsVideos, number(result.videos));
        line(text, R.string.VortexStatsVoices, number(result.voices));
        line(text, R.string.VortexStatsFiles, number(result.files));
        if (result.deleted > 0) {
            line(text, R.string.VortexStatsDeleted, number(result.deleted));
        }
        if (result.senders.size() > 1) {
            text.append('\n').append(LocaleController.getString(R.string.VortexStatsTop)).append('\n');
            ArrayList<Map.Entry<Long, Integer>> top = new ArrayList<>(result.senders.entrySet());
            top.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
            for (int a = 0; a < Math.min(TOP, top.size()); a++) {
                text.append(a + 1).append(". ").append(history.name(top.get(a).getKey())).append(" – ").append(number(top.get(a).getValue())).append('\n');
            }
        }
        return text.append('\n').append(LocaleController.getString(R.string.VortexStatsInfo)).toString();
    }

    private static void line(StringBuilder text, int label, String value) {
        text.append(LocaleController.formatString(label, value)).append('\n');
    }

    private static int largest(int[] values) {
        int best = 0;
        for (int a = 1; a < values.length; a++) {
            if (values[a] > values[best]) {
                best = a;
            }
        }
        return best;
    }

    private static String number(int value) {
        return String.format(Locale.US, "%,d", value);
    }
}
