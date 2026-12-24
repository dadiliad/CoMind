package com.comind.journal;

import android.content.Context;
import android.os.Bundle;
import android.os.Environment;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;

import java.io.File;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;

/** The event journal: everything CoMind recorded, newest first, with search, type filter and export. */
public class JournalActivity extends BaseFragment {

    private static final int PAGE = 200;
    private static final int MENU_FILTER = 1;
    private static final int MENU_EXPORT = 2;
    private static final int MENU_CLEAR = 3;

    private final long dialogId;
    private final ArrayList<JournalDb.Event> items = new ArrayList<>();
    private final boolean[] enabledTypes = new boolean[Journal.ALL_TYPES.length];
    private String query = "";
    private boolean loading;
    private boolean endReached;
    private int generation;

    private RecyclerListView listView;
    private TextView emptyView;

    public JournalActivity() {
        this(0);
    }

    /** @param dialogId show one chat or user only, or 0 for everything */
    public JournalActivity(long dialogId) {
        this.dialogId = dialogId;
        java.util.Arrays.fill(enabledTypes, true);
    }

    @Override
    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle("Журнал событий");
        if (dialogId != 0) {
            actionBar.setSubtitle(getMessagesController().getPeerName(dialogId));
        }
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                } else if (id == MENU_FILTER) {
                    showFilter();
                } else if (id == MENU_EXPORT) {
                    export();
                } else if (id == MENU_CLEAR) {
                    confirmClear();
                }
            }
        });
        ActionBarMenu menu = actionBar.createMenu();
        ActionBarMenuItem search = menu.addItem(0, R.drawable.msg_search).setIsSearchField(true)
                .setActionBarMenuItemSearchListener(new ActionBarMenuItem.ActionBarMenuItemSearchListener() {
                    @Override
                    public void onTextChanged(EditText editText) {
                        query = editText.getText().toString().trim();
                        reload();
                    }

                    @Override
                    public void onSearchCollapse() {
                        query = "";
                        reload();
                    }
                });
        search.setSearchFieldHint("Поиск по журналу");
        ActionBarMenuItem other = menu.addItem(10, R.drawable.ic_ab_other);
        other.addSubItem(MENU_FILTER, R.drawable.msg_list, "Типы событий");
        other.addSubItem(MENU_EXPORT, R.drawable.msg_download, "Экспорт в JSON");
        other.addSubItem(MENU_CLEAR, R.drawable.msg_delete, "Очистить журнал");

        FrameLayout frame = new FrameLayout(context);
        frame.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));

        listView = new RecyclerListView(context);
        LinearLayoutManager lm = new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false);
        listView.setLayoutManager(lm);
        listView.setAdapter(new Adapter());
        listView.setOnItemClickListener((view, position) -> {
            if (position >= 0 && position < items.size()) {
                open(items.get(position));
            }
        });
        listView.setOnScrollListener(new RecyclerView.OnScrollListener() {
            @Override
            public void onScrolled(RecyclerView recyclerView, int dx, int dy) {
                if (!loading && !endReached && lm.findLastVisibleItemPosition() > items.size() - 20) {
                    load(false);
                }
            }
        });
        frame.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        emptyView = new TextView(context);
        emptyView.setText("Пока пусто. Здесь появятся сообщения, правки, удаления, прочтения, статусы «в сети», " +
                "изменения профилей, звонки, реакции и действия ИИ-ассистента.");
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        emptyView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        emptyView.setPadding(AndroidUtilities.dp(32), 0, AndroidUtilities.dp(32), 0);
        emptyView.setVisibility(View.GONE);
        frame.addView(emptyView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        fragmentView = frame;
        reload();
        return fragmentView;
    }

    private int[] selectedTypes() {
        int n = 0;
        for (boolean b : enabledTypes) {
            if (b) n++;
        }
        if (n == enabledTypes.length) {
            return null;
        }
        int[] t = new int[n];
        for (int i = 0, j = 0; i < enabledTypes.length; i++) {
            if (enabledTypes[i]) t[j++] = Journal.ALL_TYPES[i];
        }
        return t;
    }

    private void reload() {
        generation++;
        items.clear();
        endReached = false;
        loading = false;
        if (listView != null && listView.getAdapter() != null) {
            listView.getAdapter().notifyDataSetChanged();
        }
        load(true);
    }

    private void load(boolean first) {
        if (loading || endReached) {
            return;
        }
        loading = true;
        final int gen = generation;
        final int account = currentAccount;
        final int[] types = selectedTypes();
        final String q = query;
        final long before = items.isEmpty() ? 0 : items.get(items.size() - 1).ts;
        new Thread(() -> {
            ArrayList<JournalDb.Event> page = (types != null && types.length == 0) ? new ArrayList<>()
                    : JournalDb.get().query(account, types, dialogId, q, before, PAGE);
            AndroidUtilities.runOnUIThread(() -> {
                if (gen != generation) {
                    return;
                }
                loading = false;
                endReached = page.size() < PAGE;
                int start = items.size();
                items.addAll(page);
                if (listView != null && listView.getAdapter() != null) {
                    if (first) {
                        listView.getAdapter().notifyDataSetChanged();
                    } else {
                        listView.getAdapter().notifyItemRangeInserted(start, page.size());
                    }
                }
                if (emptyView != null) {
                    emptyView.setVisibility(items.isEmpty() ? View.VISIBLE : View.GONE);
                }
            });
        }, "comindJournalLoad").start();
    }

    private void showFilter() {
        CharSequence[] names = new CharSequence[Journal.ALL_TYPES.length];
        for (int i = 0; i < names.length; i++) {
            names[i] = Journal.typeName(Journal.ALL_TYPES[i]);
        }
        boolean[] checked = enabledTypes.clone();
        android.app.AlertDialog.Builder b = new android.app.AlertDialog.Builder(getParentActivity());
        b.setTitle("Показывать события");
        b.setMultiChoiceItems(names, checked, (d, which, isChecked) -> checked[which] = isChecked);
        b.setPositiveButton("Готово", (d, w) -> {
            System.arraycopy(checked, 0, enabledTypes, 0, checked.length);
            reload();
        });
        b.setNegativeButton("Отмена", null);
        b.show();
    }

    private void export() {
        final int account = currentAccount;
        final int[] types = selectedTypes();
        final String q = query;
        Toast.makeText(getParentActivity(), "Экспорт…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            String result;
            try {
                ArrayList<JournalDb.Event> all = JournalDb.get().query(account, types, dialogId, q, 0, 1_000_000);
                JSONArray arr = new JSONArray();
                SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US);
                for (JournalDb.Event e : all) {
                    arr.put(new JSONObject()
                            .put("time", f.format(new Date(e.ts)))
                            .put("type", Journal.typeName(e.type))
                            .put("chat_id", e.dialogId)
                            .put("user_id", e.userId)
                            .put("message_id", e.msgId)
                            .put("title", e.title)
                            .put("text", e.text));
                }
                File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "CoMind");
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
                File file = new File(dir, "journal-" + new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + ".json");
                try (FileOutputStream out = new FileOutputStream(file)) {
                    out.write(arr.toString(1).getBytes("UTF-8"));
                }
                result = "Сохранено " + all.size() + " событий: " + file.getAbsolutePath();
            } catch (Exception e) {
                result = "Не удалось экспортировать: " + e.getMessage();
            }
            String msg = result;
            AndroidUtilities.runOnUIThread(() -> {
                if (getParentActivity() != null) {
                    Toast.makeText(getParentActivity(), msg, Toast.LENGTH_LONG).show();
                }
            });
        }, "comindJournalExport").start();
    }

    private void confirmClear() {
        AlertDialog.Builder b = new AlertDialog.Builder(getParentActivity());
        b.setTitle("Очистить журнал?");
        b.setMessage("Все записанные события этого аккаунта будут удалены.");
        b.setPositiveButton("Очистить", (d, w) -> {
            final int account = currentAccount;
            new Thread(() -> {
                JournalDb.get().clear(account);
                AndroidUtilities.runOnUIThread(this::reload);
            }, "comindJournalClear").start();
        });
        b.setNegativeButton("Отмена", null);
        showDialog(b.create());
    }

    private void open(JournalDb.Event e) {
        long did = e.dialogId != 0 ? e.dialogId : e.userId;
        if (did == 0) {
            return;
        }
        Bundle args = new Bundle();
        if (did > 0) {
            args.putLong("user_id", did);
        } else {
            args.putLong("chat_id", -did);
        }
        if (e.msgId > 0 && e.type != Journal.DELETE) {
            args.putInt("message_id", e.msgId);
        }
        presentFragment(new ChatActivity(args));
    }

    private static int typeColor(int type) {
        switch (type) {
            case Journal.DELETE: return 0xFFE53935;
            case Journal.EDIT: return 0xFFFB8C00;
            case Journal.MSG_OUT: return 0xFF43A047;
            case Journal.STATUS: return 0xFF8E8E93;
            case Journal.CALL: return 0xFF1E88E5;
            case Journal.AI: return 0xFF7C4DFF;
            default: return Theme.getColor(Theme.key_windowBackgroundWhiteBlueText);
        }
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
            return new RecyclerListView.Holder(new EventCell(parent.getContext()));
        }

        @Override
        public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {
            JournalDb.Event e = items.get(position);
            EventCell cell = (EventCell) holder.itemView;
            cell.type.setText(Journal.typeName(e.type));
            cell.type.setTextColor(typeColor(e.type));
            cell.time.setText(LocaleController.formatDateTime(e.ts / 1000, true));
            cell.title.setText(TextUtils.isEmpty(e.title) ? "—" : e.title);
            cell.text.setText(TextUtils.isEmpty(e.text) ? "" : e.text);
        }
    }

    private static class EventCell extends LinearLayout {
        final TextView type;
        final TextView time;
        final TextView title;
        final TextView text;

        EventCell(Context context) {
            super(context);
            setOrientation(VERTICAL);
            setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
            int p = AndroidUtilities.dp(16);
            setPadding(p, AndroidUtilities.dp(8), p, AndroidUtilities.dp(8));
            setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            LinearLayout top = new LinearLayout(context);
            top.setOrientation(HORIZONTAL);
            type = makeText(context, 12, Theme.key_windowBackgroundWhiteBlueText);
            type.setTypeface(AndroidUtilities.bold());
            time = makeText(context, 12, Theme.key_windowBackgroundWhiteGrayText);
            time.setGravity(Gravity.END);
            top.addView(type, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
            top.addView(time, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
            addView(top);

            title = makeText(context, 15, Theme.key_windowBackgroundWhiteBlackText);
            title.setTypeface(AndroidUtilities.bold());
            title.setSingleLine(true);
            title.setEllipsize(TextUtils.TruncateAt.END);
            addView(title);

            text = makeText(context, 14, Theme.key_windowBackgroundWhiteBlackText);
            text.setMaxLines(4);
            text.setEllipsize(TextUtils.TruncateAt.END);
            addView(text);
        }

        private static TextView makeText(Context context, int sizeDp, int colorKey) {
            TextView tv = new TextView(context);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, sizeDp);
            tv.setTextColor(Theme.getColor(colorKey));
            return tv;
        }
    }
}
