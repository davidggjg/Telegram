/*
 * This is the source code of VortexGram for Android.
 *
 * What was deleted lately, from all chats together.
 */
package com.vortexgram;

import android.content.Context;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.radolyn.ayugram.database.entities.DeletedMessage;
import com.radolyn.ayugram.database.entities.DeletedMessageFull;
import com.radolyn.ayugram.messages.AyuMessagesController;
import com.radolyn.ayugram.ui.AyuViewDeleted;
import com.radolyn.ayugram.utils.AyuMessageUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.DialogCell;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;

import java.util.ArrayList;
import java.util.List;

public class DeletedMessagesActivity extends BaseFragment {

    private static final int LIMIT = 500;

    private static class Row {
        MessageObject message;
        long dialogId, topicId;
        int deletedAt;
    }

    private ArrayList<Row> rows = new ArrayList<>();
    private RecyclerListView listView;
    private TextView emptyView;
    private Adapter adapter;
    private String query = "";
    private int request;
    private final Runnable load = this::load;

    @Override
    public boolean onFragmentCreate() {
        load();
        return super.onFragmentCreate();
    }

    @Override
    public void onFragmentDestroy() {
        request++;
        AndroidUtilities.cancelRunOnUIThread(load);
        super.onFragmentDestroy();
    }

    @Override
    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle(LocaleController.getString(R.string.VortexDeletedAll));
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                }
            }
        });
        ActionBarMenuItem search = actionBar.createMenu().addItem(0, R.drawable.ic_ab_search).setIsSearchField(true);
        search.setSearchFieldHint(LocaleController.getString(R.string.Search));
        search.setContentDescription(LocaleController.getString(R.string.Search));
        search.setActionBarMenuItemSearchListener(new ActionBarMenuItem.ActionBarMenuItemSearchListener() {
            @Override
            public void onSearchCollapse() {
                find("");
            }

            @Override
            public void onTextChanged(EditText editText) {
                find(editText.getText().toString().trim());
            }
        });

        FrameLayout content = new FrameLayout(context);
        content.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
        fragmentView = content;

        emptyView = new TextView(context);
        emptyView.setTextColor(Theme.getColor(Theme.key_emptyListPlaceholder));
        emptyView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setPadding(AndroidUtilities.dp(32), 0, AndroidUtilities.dp(32), 0);
        content.addView(emptyView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        listView = new RecyclerListView(context);
        listView.setLayoutManager(new LinearLayoutManager(context));
        listView.setAdapter(adapter = new Adapter(context));
        listView.setClipToPadding(false);
        listView.setOnItemClickListener((view, position) -> {
            if (position >= 0 && position < rows.size()) {
                Row row = rows.get(position);
                presentFragment(new AyuViewDeleted(currentAccount, row.dialogId, row.topicId));
            }
        });
        content.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        return fragmentView;
    }

    @Override
    public boolean isSupportEdgeToEdge() {
        return true;
    }

    @Override
    public void onInsets(int left, int top, int right, int bottom) {
        listView.setPadding(0, 0, 0, bottom);
    }

    private void find(String text) {
        if (!TextUtils.equals(text, query)) {
            query = text;
            AndroidUtilities.cancelRunOnUIThread(load);
            AndroidUtilities.runOnUIThread(load, 250);
        }
    }

    private void load() {
        int id = ++request;
        int account = currentAccount;
        String text = query;
        StoredHistory.queue.postRunnable(() -> {
            ArrayList<Row> result = new ArrayList<>();
            StoredHistory names = new StoredHistory(account, 0);
            try {
                read(account, text, names, result);
            } catch (Throwable e) {
                FileLog.e(e);
            }
            AndroidUtilities.runOnUIThread(() -> {
                if (id != request) {
                    return;
                }
                // The rows ask for names and photos by id.
                getMessagesController().putUsers(new ArrayList<>(names.users.values()), true);
                getMessagesController().putChats(new ArrayList<>(names.chats.values()), true);
                rows = result;
                if (adapter != null) {
                    adapter.notifyDataSetChanged();
                    emptyView.setText(LocaleController.getString(text.isEmpty() ? R.string.VortexDeletedAllEmpty : R.string.NoResult));
                    emptyView.setVisibility(rows.isEmpty() ? View.VISIBLE : View.GONE);
                }
            });
        });
    }

    private static void read(int account, String text, StoredHistory names, ArrayList<Row> result) throws Exception {
        String pattern = text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
        List<DeletedMessageFull> found = AyuMessagesController.getInstance().getRecentlyDeleted(UserConfig.getInstance(account).getClientUserId(), pattern, LIMIT);
        ArrayList<TLRPC.Message> messages = new ArrayList<>();
        for (DeletedMessageFull full : found) {
            DeletedMessage source = full.message;
            TLRPC.TL_message message = new TLRPC.TL_message();
            AyuMessageUtils.map(source, message, account);
            AyuMessageUtils.mapMedia(source, message, account);
            message.dialog_id = source.dialogId;
            messages.add(message);
        }
        names.loadNames(messages);
        for (int a = 0; a < messages.size(); a++) {
            DeletedMessage source = found.get(a).message;
            Row row = new Row();
            row.message = new MessageObject(account, messages.get(a), names.users, names.chats, false, false);
            row.dialogId = source.dialogId;
            row.topicId = source.topicId;
            row.deletedAt = source.entityCreateDate;
            result.add(row);
        }
    }

    private class Adapter extends RecyclerListView.SelectionAdapter {

        private final Context context;

        Adapter(Context context) {
            this.context = context;
        }

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            return true;
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            DialogCell cell = new DialogCell(null, context, false, true) {
                @Override
                public boolean isForumCell() {
                    return false;
                }
            };
            cell.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return new RecyclerListView.Holder(cell);
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            DialogCell cell = (DialogCell) holder.itemView;
            Row row = rows.get(position);
            cell.useSeparator = position != rows.size() - 1;
            cell.setDialog(row.dialogId, row.message, row.deletedAt, false, false);
        }

        @Override
        public int getItemCount() {
            return rows.size();
        }
    }
}
