/*
 * This is the source code of VortexGram for Android.
 *
 * Saves a chat as a page that any browser opens.
 */
package com.vortexgram;

import android.content.Intent;
import android.net.Uri;
import android.text.TextUtils;

import androidx.core.content.FileProvider;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.R;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.BulletinFactory;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.text.DateFormat;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public final class ChatExport {

    private static final String STYLE = "body{margin:0;background:#e6ebee;color:#111;font:16px/1.45 sans-serif}"
            + "main{max-width:760px;margin:auto;padding:16px}h1{font-size:22px;margin:8px 0 2px}.info{color:#5b6b76;margin-bottom:16px}"
            + ".day{text-align:center;color:#5b6b76;margin:18px 0 8px;font-size:14px}"
            + ".m{background:#fff;border-radius:12px;padding:8px 12px;margin:6px 0;overflow-wrap:anywhere}.out{background:#e2f7cf}"
            + ".s{background:none;text-align:center;color:#5b6b76;font-size:14px}.d{border:1px dashed #c33}"
            + ".n{font-weight:bold;color:#2a7ab8}.t{color:#7a8a94;font-size:12px}.f{color:#2a7ab8}.r{color:#5b6b76;font-size:14px}"
            + "@media(prefers-color-scheme:dark){body{background:#0e1621;color:#eee}.m{background:#182533}.out{background:#2b5278}.s{background:none}}";

    private static boolean running;

    private ChatExport() {
    }

    /** Must be called on the UI thread. */
    public static void start(BaseFragment fragment, long dialogId) {
        if (running) {
            return;
        }
        running = true;
        int account = fragment.getCurrentAccount();
        BulletinFactory.of(fragment).createSimpleBulletin(R.raw.ic_download, LocaleController.getString(R.string.VortexExportStarted)).show();
        StoredHistory.queue.postRunnable(() -> {
            File file = null;
            int[] count = new int[1];
            try {
                file = write(new StoredHistory(account, dialogId), count);
            } catch (Throwable e) {
                FileLog.e(e);
            }
            File result = count[0] == 0 ? null : file;
            AndroidUtilities.runOnUIThread(() -> {
                running = false;
                if (result == null) {
                    BulletinFactory.global().createSimpleBulletin(R.raw.error, LocaleController.getString(R.string.VortexNothingStored)).show();
                    return;
                }
                MediaController.saveFile(result.getPath(), ApplicationLoader.applicationContext, 2, result.getName(), "text/html", null, false);
                BulletinFactory.global().createSimpleBulletin(R.raw.ic_save_to_gallery, LocaleController.formatString(R.string.VortexExportDone, count[0]),
                        LocaleController.getString(R.string.VortexExportShare), () -> share(result)).show();
            });
        });
    }

    private static void share(File file) {
        try {
            Uri uri = FileProvider.getUriForFile(ApplicationLoader.applicationContext, ApplicationLoader.getApplicationId() + ".provider", file);
            Intent intent = new Intent(Intent.ACTION_SEND).setType("text/html").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            ApplicationLoader.applicationContext.startActivity(Intent.createChooser(intent, file.getName()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private static File write(StoredHistory history, int[] count) throws Exception {
        File dir = new File(FileLoader.getDirectory(FileLoader.MEDIA_DIR_CACHE), "export");
        if (!dir.exists() && !dir.mkdirs()) {
            return null;
        }
        // The copy in Downloads is the one to keep.
        File[] old = dir.listFiles();
        for (int a = 0; old != null && a < old.length; a++) {
            old[a].delete();
        }
        Locale locale = LocaleController.getInstance().getCurrentLocale();
        DateFormat time = new SimpleDateFormat("HH:mm", locale);
        DateFormat day = DateFormat.getDateInstance(DateFormat.FULL, locale);
        File body = new File(dir, "chat.tmp");
        String[] title = new String[1];
        try (BufferedWriter out = writer(body)) {
            String[] lastDay = new String[1];
            long self = org.telegram.messenger.UserConfig.getInstance(history.account).getClientUserId();
            history.read((message, deleted) -> {
                if (message instanceof TLRPC.TL_messageEmpty) {
                    return;
                }
                if (title[0] == null) {
                    title[0] = history.name(history.dialogId);
                }
                Date date = new Date(message.date * 1000L);
                String today = day.format(date);
                if (!today.equals(lastDay[0])) {
                    lastDay[0] = today;
                    out.write("<div class=day>" + escape(today) + "</div>\n");
                }
                writeMessage(out, history, message, deleted, time.format(date), self);
                count[0]++;
            });
        }
        String name = (title[0] == null ? "chat" : title[0]).replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        if (name.length() > 60) {
            name = name.substring(0, 60);
        }
        File file = new File(dir, name + " " + new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date()) + ".html");
        try (BufferedWriter out = writer(file)) {
            out.write("<!DOCTYPE html><html dir=" + (LocaleController.isRTL ? "rtl" : "ltr") + "><meta charset=utf-8>"
                    + "<meta name=viewport content='width=device-width,initial-scale=1'><title>" + escape(title[0]) + "</title><style>" + STYLE + "</style><main><h1 dir=auto>"
                    + escape(title[0]) + "</h1><div class=info>" + escape(LocaleController.formatString(R.string.VortexExportInfo, count[0], day.format(new Date()))) + "</div>\n");
            try (java.io.Reader in = new java.io.InputStreamReader(new java.io.FileInputStream(body), StandardCharsets.UTF_8)) {
                char[] buffer = new char[32 * 1024];
                int read;
                while ((read = in.read(buffer)) > 0) {
                    out.write(buffer, 0, read);
                }
            }
            out.write("</main></html>");
        } finally {
            body.delete();
        }
        return file;
    }

    private static BufferedWriter writer(File file) throws Exception {
        return new BufferedWriter(new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.UTF_8));
    }

    private static void writeMessage(BufferedWriter out, StoredHistory history, TLRPC.Message message, boolean deleted, String time, long self) throws Exception {
        MessageObject object = new MessageObject(history.account, message, history.users, history.chats, false, false);
        CharSequence label = object.messageText;
        if (message instanceof TLRPC.TL_messageService) {
            out.write("<div class='m s' dir=auto>" + escape(label) + "</div>\n");
            return;
        }
        long sender = history.senderId(message);
        out.write("<div id=m" + message.id + " class='m" + (sender == self ? " out" : "") + (deleted ? " d" : "") + "'>");
        out.write("<span class=n dir=auto>" + escape(history.name(sender)) + "</span> <span class=t>" + time
                + (message.edit_date != 0 ? " · " + escape(LocaleController.getString(R.string.EditedMessage)) : "")
                + (deleted ? " · " + escape(LocaleController.getString(R.string.VortexDeletedMark)) : "") + "</span>");
        if (message.fwd_from != null) {
            long from = message.fwd_from.from_id == null ? 0 : MessageObject.getPeerId(message.fwd_from.from_id);
            String name = from != 0 ? history.name(from) : message.fwd_from.from_name;
            if (!TextUtils.isEmpty(name)) {
                out.write("<div class=r dir=auto>↪ " + escape(name) + "</div>");
            }
        }
        if (message.reply_to != null && message.reply_to.reply_to_msg_id != 0) {
            out.write("<div class=r><a href='#m" + message.reply_to.reply_to_msg_id + "'>↩ " + message.reply_to.reply_to_msg_id + "</a></div>");
        }
        TLRPC.MessageMedia media = MessageObject.getMedia(message);
        if (media != null && !(media instanceof TLRPC.TL_messageMediaEmpty) && !(media instanceof TLRPC.TL_messageMediaWebPage)) {
            String name = media.document == null ? null : FileLoader.getDocumentFileName(media.document);
            out.write("<div class=f dir=auto>" + escape(TextUtils.equals(label, message.message) ? "📎" : label)
                    + (TextUtils.isEmpty(name) ? "" : " · " + escape(name))
                    + (media.document == null ? "" : " · " + escape(AndroidUtilities.formatFileSize(media.document.size))) + "</div>");
        }
        if (!TextUtils.isEmpty(message.message)) {
            out.write("<div dir=auto>" + escape(message.message).replace("\n", "<br>") + "</div>");
        }
        out.write("</div>\n");
    }

    private static String escape(CharSequence text) {
        return text == null ? "" : TextUtils.htmlEncode(text.toString());
    }
}
