package tw.nekomimi.nekogram.settings;

import static org.telegram.messenger.LocaleController.formatString;
import static org.telegram.messenger.LocaleController.getString;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Process;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.core.content.FileProvider;
import androidx.recyclerview.widget.RecyclerView;

import com.vortexgram.BulkDownloader;
import com.vortexgram.CrashLogger;
import com.vortexgram.TransferService;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.NotificationsService;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.RecyclerListView;

import java.io.File;
import java.util.Arrays;

import tw.nekomimi.nekogram.NekoConfig;
import tw.nekomimi.nekogram.config.CellGroup;
import tw.nekomimi.nekogram.config.ConfigItem;
import tw.nekomimi.nekogram.config.cell.AbstractConfigCell;
import tw.nekomimi.nekogram.config.cell.ConfigCellCustom;
import tw.nekomimi.nekogram.config.cell.ConfigCellDivider;
import tw.nekomimi.nekogram.config.cell.ConfigCellHeader;
import tw.nekomimi.nekogram.config.cell.ConfigCellTextCheck;
import tw.nekomimi.nekogram.utils.AlertUtil;
import xyz.nextalone.nagram.NaConfig;

/** What VortexGram adds, and the switches people look for first, on one screen. */
@SuppressWarnings("unused")
public class VortexSettingsActivity extends BaseNekoXSettingsActivity {

    private static final int[] BATCH_SIZES = {0, 10, 20, 30, 50, 75, 100};
    private static final int[] BATCH_DELAYS = {3, 5, 10, 15, 30, 60, 120};

    private ListAdapter listAdapter;

    private final CellGroup cellGroup = new CellGroup(this);

    private final AbstractConfigCell headerChats = cellGroup.appendCell(new ConfigCellHeader(getString(R.string.VortexHeaderChats)));
    private final AbstractConfigCell keepLeftChatsRow = cellGroup.appendCell(new ConfigCellTextCheck(NaConfig.INSTANCE.getVortexKeepLeftChats(), getString(R.string.VortexKeepLeftChatsInfo)));
    private final AbstractConfigCell saveDeletedRow = cellGroup.appendCell(new ConfigCellTextCheck(NaConfig.INSTANCE.getEnableSaveDeletedMessages(), null, getString(R.string.VortexSaveDeleted)));
    private final AbstractConfigCell saveEditsRow = cellGroup.appendCell(new ConfigCellTextCheck(NaConfig.INSTANCE.getEnableSaveEditsHistory(), null, getString(R.string.VortexSaveEdits)));
    private final AbstractConfigCell dividerChats = cellGroup.appendCell(new ConfigCellDivider());

    private final AbstractConfigCell headerTransfers = cellGroup.appendCell(new ConfigCellHeader(getString(R.string.VortexHeaderTransfers)));
    private final AbstractConfigCell backgroundTransfersRow = cellGroup.appendCell(new ConfigCellTextCheck(NaConfig.INSTANCE.getVortexBackgroundTransfers(), getString(R.string.VortexBackgroundTransfersInfo)));
    private final AbstractConfigCell downloadBoostRow = cellGroup.appendCell(new ConfigCellTextCheck(NekoConfig.enhancedFileLoader, null, getString(R.string.VortexDownloadBoost)));
    private final AbstractConfigCell uploadBoostRow = cellGroup.appendCell(new ConfigCellTextCheck(NekoConfig.uploadBoost, null, getString(R.string.VortexUploadBoost)));
    private final AbstractConfigCell stopSavingRow = cellGroup.appendCell(new ConfigCellCustom("VortexStopSaving", CellGroup.ITEM_TYPE_TEXT_SETTINGS_CELL, true));
    private final AbstractConfigCell dividerTransfers = cellGroup.appendCell(new ConfigCellDivider());

    private final AbstractConfigCell headerForward = cellGroup.appendCell(new ConfigCellHeader(getString(R.string.VortexHeaderForward)));
    private final AbstractConfigCell batchSizeRow = cellGroup.appendCell(new ConfigCellCustom("VortexForwardBatchSize", CellGroup.ITEM_TYPE_TEXT_SETTINGS_CELL, true));
    private final AbstractConfigCell batchDelayRow = cellGroup.appendCell(new ConfigCellCustom("VortexForwardBatchDelay", CellGroup.ITEM_TYPE_TEXT_SETTINGS_CELL, true));
    private final AbstractConfigCell dividerForward = cellGroup.appendCell(new ConfigCellDivider());

    private final AbstractConfigCell headerPremium = cellGroup.appendCell(new ConfigCellHeader(getString(R.string.VortexHeaderPremium)));
    private final AbstractConfigCell localPremiumRow = cellGroup.appendCell(new ConfigCellTextCheck(NekoConfig.localPremium, getString(R.string.VortexLocalPremiumInfo), getString(R.string.VortexLocalPremium)));
    private final AbstractConfigCell disableAdsRow = cellGroup.appendCell(new ConfigCellTextCheck(NekoConfig.disableAds, null, getString(R.string.VortexDisableAds)));
    private final AbstractConfigCell dividerPremium = cellGroup.appendCell(new ConfigCellDivider());

    private final AbstractConfigCell headerApp = cellGroup.appendCell(new ConfigCellHeader(getString(R.string.VortexHeaderApp)));
    private final AbstractConfigCell crashLogRow = cellGroup.appendCell(new ConfigCellCustom("VortexCrashLog", CellGroup.ITEM_TYPE_TEXT_SETTINGS_CELL, true));
    private final AbstractConfigCell shutdownRow = cellGroup.appendCell(new ConfigCellCustom("VortexShutdown", CellGroup.ITEM_TYPE_TEXT_SETTINGS_CELL, true));
    private final AbstractConfigCell dividerApp = cellGroup.appendCell(new ConfigCellDivider());

    public VortexSettingsActivity() {
        addRowsToMap(cellGroup);
    }

    @Override
    protected boolean useSimpleActionBar() {
        return true;
    }

    @Override
    protected RecyclerListView.SelectionAdapter getListAdapter() {
        return listAdapter;
    }

    @Override
    protected CellGroup getCellGroup() {
        return cellGroup;
    }

    @Override
    protected String getSettingsPrefix() {
        return "vortex";
    }

    @SuppressLint("NewApi")
    @Override
    public View createView(Context context) {
        View superView = super.createView(context);
        listAdapter = new ListAdapter(context);
        listView.setAdapter(listAdapter);
        setupDefaultListeners();
        cellGroup.callBackSettingsChanged = (key, newValue) -> {
            if (key.equals(NaConfig.INSTANCE.getVortexKeepLeftChats().getKey())) {
                getMessagesController().sortDialogs(null);
                getNotificationCenter().postNotificationName(NotificationCenter.dialogsNeedReload);
            } else if (key.equals(NaConfig.INSTANCE.getVortexBackgroundTransfers().getKey())) {
                TransferService.poke();
            }
        };
        return superView;
    }

    @Override
    protected void onCustomCellClick(View view, int position, float x, float y) {
        AbstractConfigCell row = cellGroup.rows.get(position);
        if (row == batchSizeRow) {
            choose(position, R.string.VortexForwardBatchSize, NaConfig.INSTANCE.getVortexForwardBatchSize(), BATCH_SIZES);
        } else if (row == batchDelayRow) {
            choose(position, R.string.VortexForwardBatchDelay, NaConfig.INSTANCE.getVortexForwardBatchDelay(), BATCH_DELAYS);
        } else if (row == stopSavingRow) {
            BulkDownloader.stopAll();
            BulletinFactory.of(this).createSimpleBulletin(R.raw.ic_delete, getString(R.string.VortexSaveChatStopped)).show();
        } else if (row == crashLogRow) {
            shareCrashLog();
        } else if (row == shutdownRow) {
            AlertUtil.showConfirm(getParentActivity(), getString(R.string.VortexShutdownInfo), R.drawable.msg_cancel, getString(R.string.VortexShutdown), true, this::shutdown);
        }
    }

    private void choose(int position, int title, ConfigItem config, int[] values) {
        String[] names = new String[values.length];
        int selected = -1;
        for (int i = 0; i < values.length; i++) {
            names[i] = valueName(config, values[i]);
            if (values[i] == config.Int()) {
                selected = i;
            }
        }
        showSingleChoiceDialog(getParentActivity(), title, names, selected, getResourceProvider(), i -> {
            config.setConfigInt(values[i]);
            listAdapter.notifyItemChanged(position);
        });
    }

    private static String valueName(ConfigItem config, int value) {
        if (config == NaConfig.INSTANCE.getVortexForwardBatchSize()) {
            return value == 0 ? getString(R.string.VortexForwardBatchOff) : formatString(R.string.VortexForwardBatchMessages, value);
        }
        return formatString(R.string.VortexForwardBatchSeconds, value);
    }

    private void shareCrashLog() {
        File[] logs = CrashLogger.getLogDir().listFiles();
        if (logs == null || logs.length == 0) {
            BulletinFactory.of(this).createSimpleBulletin(R.raw.info, getString(R.string.VortexCrashLogNone)).show();
            return;
        }
        Arrays.sort(logs, (a, b) -> Long.compare(b.lastModified(), a.lastModified()));
        try {
            Uri uri = FileProvider.getUriForFile(getParentActivity(), ApplicationLoader.getApplicationId() + ".provider", logs[0]);
            Intent intent = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            getParentActivity().startActivity(Intent.createChooser(intent, getString(R.string.VortexCrashLog)));
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    /** Closes the app for real: no downloads, no connection, no notifications until it is opened again. */
    private void shutdown() {
        BulkDownloader.stopAll();
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            UserConfig.getInstance(a).saveConfig(false);
        }
        Activity activity = getParentActivity();
        // The process has to end before the service hears that it was stopped, because it would start itself again.
        Context context = ApplicationLoader.applicationContext;
        activity.finishAndRemoveTask();
        context.stopService(new Intent(context, TransferService.class));
        context.stopService(new Intent(context, NotificationsService.class));
        Process.killProcess(Process.myPid());
    }

    @Override
    public int getBaseGuid() {
        return 19000;
    }

    @Override
    public int getDrawable() {
        return R.drawable.msg_customize;
    }

    @Override
    public String getTitle() {
        return getString(R.string.VortexSettings);
    }

    private class ListAdapter extends BaseListAdapter {

        public ListAdapter(Context context) {
            super(context);
        }

        @Override
        protected void onBindCustomViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            if (!(holder.itemView instanceof TextSettingsCell cell)) {
                return;
            }
            AbstractConfigCell row = cellGroup.rows.get(position);
            cell.setTextColor(Theme.getColor(row == shutdownRow || row == stopSavingRow ? Theme.key_text_RedRegular : Theme.key_windowBackgroundWhiteBlackText));
            if (row == batchSizeRow) {
                ConfigItem config = NaConfig.INSTANCE.getVortexForwardBatchSize();
                cell.setTextAndValue(getString(R.string.VortexForwardBatchSize), valueName(config, config.Int()), true);
            } else if (row == batchDelayRow) {
                ConfigItem config = NaConfig.INSTANCE.getVortexForwardBatchDelay();
                cell.setTextAndValue(getString(R.string.VortexForwardBatchDelay), valueName(config, config.Int()), false);
            } else if (row == stopSavingRow) {
                cell.setText(getString(R.string.VortexStopSaving), false);
            } else if (row == crashLogRow) {
                cell.setText(getString(R.string.VortexCrashLog), true);
            } else if (row == shutdownRow) {
                cell.setText(getString(R.string.VortexShutdown), false);
            }
        }
    }
}
