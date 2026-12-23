package com.comind.history;

import android.content.Context;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;

import java.util.ArrayList;

/** List of messages deleted in one chat, newest first. Tap an item to see its earlier edits. */
public class DeletedMessagesActivity extends BaseFragment {

    private final long dialogId;
    private final ArrayList<HistoryDb.Entry> items = new ArrayList<>();
    private RecyclerListView listView;
    private TextView emptyView;

    public DeletedMessagesActivity(long dialogId) {
        this.dialogId = dialogId;
    }

    @Override
    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle("Удалённые сообщения");
        actionBar.setSubtitle(getMessagesController().getPeerName(dialogId));
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                }
            }
        });

        FrameLayout frame = new FrameLayout(context);
        frame.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));

        listView = new RecyclerListView(context);
        listView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
        listView.setAdapter(new Adapter());
        listView.setOnItemClickListener((view, position) -> {
            if (position >= 0 && position < items.size()) {
                showEdits(items.get(position));
            }
        });
        frame.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        emptyView = new TextView(context);
        emptyView.setText("Здесь появятся сообщения, которые удалят собеседники.\nСохраняются только сообщения, уже загруженные на это устройство.");
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        emptyView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        emptyView.setPadding(AndroidUtilities.dp(32), 0, AndroidUtilities.dp(32), 0);
        frame.addView(emptyView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        fragmentView = frame;
        load();
        return fragmentView;
    }

    private void load() {
        final int account = currentAccount;
        new Thread(() -> {
            ArrayList<HistoryDb.Entry> loaded = HistoryDb.get().getDeleted(account, dialogId, 1000);
            AndroidUtilities.runOnUIThread(() -> {
                items.clear();
                items.addAll(loaded);
                if (listView != null && listView.getAdapter() != null) {
                    listView.getAdapter().notifyDataSetChanged();
                }
                if (emptyView != null) {
                    emptyView.setVisibility(items.isEmpty() ? View.VISIBLE : View.GONE);
                }
            });
        }, "comindDeletedLoad").start();
    }

    private void showEdits(HistoryDb.Entry entry) {
        final int account = currentAccount;
        new Thread(() -> {
            ArrayList<HistoryDb.Entry> edits = HistoryDb.get().getEdits(account, entry.dialogId, entry.mid);
            AndroidUtilities.runOnUIThread(() -> {
                StringBuilder sb = new StringBuilder();
                for (HistoryDb.Entry e : edits) {
                    sb.append(LocaleController.formatDateTime(e.date, true)).append('\n')
                            .append(e.text).append("\n\n");
                }
                sb.append("Последняя версия:\n").append(entry.text);
                org.telegram.ui.ActionBar.AlertDialog.Builder b = new org.telegram.ui.ActionBar.AlertDialog.Builder(getParentActivity());
                b.setTitle(edits.isEmpty() ? "Сообщение" : "История правок");
                b.setMessage(sb.toString());
                b.setPositiveButton("OK", null);
                showDialog(b.create());
            });
        }, "comindEditsLoad").start();
    }

    private String authorName(long fromId) {
        String name = getMessagesController().getPeerName(fromId);
        return TextUtils.isEmpty(name) ? String.valueOf(fromId) : name;
    }

    private class Adapter extends RecyclerListView.SelectionAdapter {

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            return true;
        }

        @Override
        public int getItemCount() {
            return items.size();
        }

        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            return new RecyclerListView.Holder(new EntryCell(parent.getContext()));
        }

        @Override
        public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {
            HistoryDb.Entry e = items.get(position);
            EntryCell cell = (EntryCell) holder.itemView;
            cell.header.setText(authorName(e.fromId) + " · " + LocaleController.formatDateTime(e.date, true));
            cell.text.setText(TextUtils.isEmpty(e.text) ? "(пусто)" : e.text);
            cell.footer.setText("удалено " + LocaleController.formatDateTime(e.savedAt / 1000, true));
        }
    }

    private static class EntryCell extends LinearLayout {
        final TextView header;
        final TextView text;
        final TextView footer;

        EntryCell(Context context) {
            super(context);
            setOrientation(VERTICAL);
            setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
            int p = AndroidUtilities.dp(16);
            setPadding(p, AndroidUtilities.dp(10), p, AndroidUtilities.dp(10));
            setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            header = makeText(context, 13, Theme.key_windowBackgroundWhiteGrayText);
            text = makeText(context, 16, Theme.key_windowBackgroundWhiteBlackText);
            text.setPadding(0, AndroidUtilities.dp(4), 0, AndroidUtilities.dp(4));
            footer = makeText(context, 12, Theme.key_windowBackgroundWhiteGrayText);
            addView(header);
            addView(text);
            addView(footer);
        }

        private static TextView makeText(Context context, int sizeDp, int colorKey) {
            TextView tv = new TextView(context);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, sizeDp);
            tv.setTextColor(Theme.getColor(colorKey));
            tv.setTextIsSelectable(false);
            return tv;
        }
    }
}
