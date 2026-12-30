/*
 * This is the source code of VortexGram for Android.
 *
 * Keeps downloads and uploads going after you leave the app.
 */
package com.vortexgram;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.NotificationsController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.LaunchActivity;

import xyz.nextalone.nagram.NaConfig;

/**
 * A foreground service that exists while files are being transferred: Android may freeze an app that is not on
 * screen, and that is what broke transfers once you left.
 * <p>
 * It asks the loaders what is running instead of keeping count of starts and ends, since one missed end would
 * leave the notification up forever. It is only ever stopped by itself, after startForeground(): stopping it
 * from outside before that call crashes the app.
 */
public class TransferService extends Service {

    private static final int NOTIFICATION_ID = 38001;
    private static final String ACTION_STOP = "com.vortexgram.STOP_SAVING";
    /** Transfers shorter than this never get a notification. */
    private static final long START_DELAY_MS = 1500;
    private static final long TICK_MS = 1000;

    // UI thread only
    private static boolean checkScheduled;
    private static boolean started;

    private int idleTicks;
    private String shownText;
    private PowerManager.WakeLock wakeLock;
    private final Runnable tick = this::tick;

    /** Something may have started transferring. Cheap, and callable from any thread. */
    public static void poke() {
        AndroidUtilities.runOnUIThread(() -> {
            if (checkScheduled || started) {
                return;
            }
            checkScheduled = true;
            AndroidUtilities.runOnUIThread(TransferService::startIfNeeded, START_DELAY_MS);
        });
    }

    private static void startIfNeeded() {
        checkScheduled = false;
        if (started || !NaConfig.INSTANCE.getVortexBackgroundTransfers().Bool() || !isActive(count())) {
            return;
        }
        try {
            started = true;
            // Not startForegroundService: Android kills the app if a service started that way does not come to the
            // foreground in time, and it refuses that once the six hours a day are used up.
            ApplicationLoader.applicationContext.startService(
                    new Intent(ApplicationLoader.applicationContext, TransferService.class));
        } catch (Throwable e) {
            // Refused when the app is already in the background. The transfer goes on for as long as Android lets it.
            started = false;
            FileLog.e(e);
        }
    }

    private static int[] count() {
        int[] result = new int[2];
        boolean all = BulkDownloader.isAnyRunning();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            if (UserConfig.getInstance(a).isClientActivated()) {
                FileLoader.getInstance(a).countTransfers(result, all);
            }
        }
        if (DirectCopy.isAnyRunning()) {
            result[1]++;
        }
        return result;
    }

    private static boolean isActive(int[] transfers) {
        return transfers[0] > 0 || transfers[1] > 0 || BulkDownloader.isAnyRunning() || DirectCopy.isAnyRunning();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            BulkDownloader.stopAll();
        }
        started = true;
        try {
            int[] transfers = count();
            shownText = describe(transfers);
            Notification notification = buildNotification(shownText);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTIFICATION_ID, notification);
            }
        } catch (Throwable e) {
            FileLog.e(e);
            stopSelf();
            return START_NOT_STICKY;
        }
        idleTicks = 0;
        AndroidUtilities.cancelRunOnUIThread(tick);
        AndroidUtilities.runOnUIThread(tick, TICK_MS);
        return START_NOT_STICKY;
    }

    private void tick() {
        int[] transfers = count();
        boolean active = isActive(transfers);
        idleTicks = active ? 0 : idleTicks + 1;
        if (idleTicks >= 3) {
            stopSelf();
            return;
        }
        holdCpu(active && ApplicationLoader.isNetworkOnline());
        if (active) {
            String text = describe(transfers);
            if (!text.equals(shownText)) {
                shownText = text;
                try {
                    NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, buildNotification(text));
                } catch (Throwable e) {
                    FileLog.e(e);
                }
            }
        }
        AndroidUtilities.runOnUIThread(tick, TICK_MS);
    }

    private void holdCpu(boolean hold) {
        try {
            if (hold && wakeLock == null) {
                PowerManager manager = (PowerManager) getSystemService(POWER_SERVICE);
                wakeLock = manager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vortexgram:transfer");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire(6L * 60 * 60 * 1000);
            } else if (!hold && wakeLock != null) {
                wakeLock.release();
                wakeLock = null;
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    /** Android limits this kind of service to six hours a day and kills the app if it stays longer. */
    @Override
    public void onTimeout(int startId, int fgsType) {
        stopSelf();
    }

    @Override
    public void onDestroy() {
        AndroidUtilities.cancelRunOnUIThread(tick);
        holdCpu(false);
        started = false;
        super.onDestroy();
    }

    private Notification buildNotification(String text) {
        NotificationsController.checkOtherNotificationsChannel();
        Intent open = new Intent(this, LaunchActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, NotificationsController.OTHER_NOTIFICATIONS_CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(LocaleController.getString(R.string.AppName))
                .setContentText(text)
                .setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE))
                .setOngoing(true)
                .setShowWhen(false)
                .setSilent(true)
                .setOnlyAlertOnce(true);
        if (BulkDownloader.isAnyRunning()) {
            int[] progress = BulkDownloader.getProgress();
            builder.setProgress(progress[1], progress[0], progress[1] == 0);
            Intent stop = new Intent(this, TransferService.class).setAction(ACTION_STOP);
            builder.addAction(0, LocaleController.getString(R.string.VortexStop),
                    PendingIntent.getService(this, 1, stop, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        } else {
            builder.setProgress(0, 0, true);
        }
        return builder.build();
    }

    private static String describe(int[] transfers) {
        if (BulkDownloader.isAnyRunning()) {
            int[] progress = BulkDownloader.getProgress();
            return LocaleController.formatString(R.string.VortexTransferSaving, progress[0], progress[1]);
        }
        if (transfers[0] > 0 && transfers[1] > 0) {
            return LocaleController.formatString(R.string.VortexTransferBoth, transfers[0], transfers[1]);
        }
        if (transfers[1] > 0) {
            return LocaleController.formatString(R.string.VortexTransferUploading, transfers[1]);
        }
        return LocaleController.formatString(R.string.VortexTransferDownloading, transfers[0]);
    }
}
