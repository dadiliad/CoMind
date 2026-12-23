package com.comind;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.HeaderCell;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Cells.TextInfoPrivacyCell;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;

import java.util.ArrayList;

/** Settings of CoMind's own features. */
public class CoMindSettingsActivity extends BaseFragment {

    private interface Getter {
        boolean get();
    }

    private interface Setter {
        void set(boolean value);
    }

    private static final int TYPE_HEADER = 0;
    private static final int TYPE_CHECK = 1;
    private static final int TYPE_INFO = 2;

    private static final class Row {
        final int type;
        final String text;
        final Getter getter;
        final Setter setter;

        Row(int type, String text, Getter getter, Setter setter) {
            this.type = type;
            this.text = text;
            this.getter = getter;
            this.setter = setter;
        }
    }

    private final ArrayList<Row> rows = new ArrayList<>();

    private void buildRows() {
        rows.clear();
        rows.add(new Row(TYPE_HEADER, "История сообщений", null, null));
        rows.add(new Row(TYPE_CHECK, "Сохранять удалённые сообщения",
                CoMindConfig::saveDeletedMessages, CoMindConfig::setSaveDeletedMessages));
        rows.add(new Row(TYPE_CHECK, "Сохранять историю правок",
                CoMindConfig::saveEditedMessages, CoMindConfig::setSaveEditedMessages));
        rows.add(new Row(TYPE_INFO, "Сохраняются сообщения, уже загруженные на устройство. Посмотреть их можно в меню чата → «Удалённые сообщения».", null, null));

        rows.add(new Row(TYPE_HEADER, "Истории", null, null));
        rows.add(new Row(TYPE_CHECK, "Полоска историй над списком чатов",
                CoMindConfig::storiesInChatList, CoMindConfig::setStoriesInChatList));
        rows.add(new Row(TYPE_CHECK, "Кольца историй на аватарках в чатах",
                CoMindConfig::storiesAvatarRings, CoMindConfig::setStoriesAvatarRings));
        rows.add(new Row(TYPE_CHECK, "Истории в профиле",
                CoMindConfig::storiesInProfile, CoMindConfig::setStoriesInProfile));
        rows.add(new Row(TYPE_INFO, "Например, чтобы видеть истории только в профиле, выключите первые два пункта. Полностью отключить истории можно в настройках Nagram → «Экспериментальные». Изменения применяются при следующем открытии экрана.", null, null));
    }

    @Override
    public View createView(Context context) {
        buildRows();
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setTitle("CoMind");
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
        RecyclerListView listView = new RecyclerListView(context);
        listView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
        listView.setAdapter(new Adapter());
        listView.setOnItemClickListener((view, position) -> {
            Row row = rows.get(position);
            if (row.type == TYPE_CHECK && view instanceof TextCheckCell) {
                boolean value = !row.getter.get();
                row.setter.set(value);
                ((TextCheckCell) view).setChecked(value);
            }
        });
        frame.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        fragmentView = frame;
        return fragmentView;
    }

    private class Adapter extends RecyclerListView.SelectionAdapter {

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            return holder.getItemViewType() == TYPE_CHECK;
        }

        @Override
        public int getItemCount() {
            return rows.size();
        }

        @Override
        public int getItemViewType(int position) {
            return rows.get(position).type;
        }

        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            Context context = parent.getContext();
            View view;
            if (viewType == TYPE_HEADER) {
                view = new HeaderCell(context);
                view.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
            } else if (viewType == TYPE_CHECK) {
                view = new TextCheckCell(context);
                view.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite));
            } else {
                view = new TextInfoPrivacyCell(context);
            }
            view.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            return new RecyclerListView.Holder(view);
        }

        @Override
        public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {
            Row row = rows.get(position);
            if (row.type == TYPE_HEADER) {
                ((HeaderCell) holder.itemView).setText(row.text);
            } else if (row.type == TYPE_CHECK) {
                boolean nextIsCheck = position + 1 < rows.size() && rows.get(position + 1).type == TYPE_CHECK;
                ((TextCheckCell) holder.itemView).setTextAndCheck(row.text, row.getter.get(), nextIsCheck);
            } else {
                ((TextInfoPrivacyCell) holder.itemView).setText(row.text);
            }
        }
    }
}
