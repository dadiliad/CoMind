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
    private static final int TYPE_ACTION = 3;

    private interface ValueGetter {
        String get();
    }

    private static final class Row {
        final int type;
        final String text;
        final Getter getter;
        final Setter setter;
        ValueGetter value;
        Runnable action;

        Row(int type, String text, Getter getter, Setter setter) {
            this.type = type;
            this.text = text;
            this.getter = getter;
            this.setter = setter;
        }
    }

    private Row action(String text, ValueGetter value, Runnable action) {
        Row row = new Row(TYPE_ACTION, text, null, null);
        row.value = value;
        row.action = action;
        return row;
    }

    private RecyclerListView listView;

    private final ArrayList<Row> rows = new ArrayList<>();

    private void buildRows() {
        rows.clear();
        rows.add(new Row(TYPE_HEADER, "ИИ-ассистент", null, null));
        rows.add(action("Открыть ассистента", () -> "", () -> presentFragment(new com.comind.agent.AssistantActivity())));
        rows.add(action("Модель ИИ", CoMindSettingsActivity::modelStatus, this::chooseModel));
        rows.add(new Row(TYPE_CHECK, "Выполнять действия без подтверждения",
                () -> com.comind.agent.AgentPrefs.trustActions(currentAccount), v -> com.comind.agent.AgentPrefs.setTrustActions(currentAccount, v)));
        rows.add(new Row(TYPE_CHECK, "Автоответы в разрешённых чатах",
                () -> com.comind.agent.AgentPrefs.autoRepliesEnabled(currentAccount), v -> com.comind.agent.AgentPrefs.setAutoRepliesEnabled(currentAccount, v)));
        rows.add(new Row(TYPE_CHECK, "Помечать автоответы 🤖",
                () -> com.comind.agent.AgentPrefs.signAutoReplies(currentAccount), v -> com.comind.agent.AgentPrefs.setSignAutoReplies(currentAccount, v)));
        rows.add(new Row(TYPE_INFO, "Модель работает прямо на телефоне, переписка никуда не отправляется. В каком чате ИИ может отвечать, выбирается в меню чата → «ИИ в этом чате». Голосовые команды распознаются встроенной диктовкой Telegram.", null, null));

        rows.add(new Row(TYPE_HEADER, "Звонки", null, null));
        rows.add(new Row(TYPE_CHECK, "Записывать звонки", CoMindConfig::recordCalls, CoMindConfig::setRecordCalls));
        rows.add(new Row(TYPE_INFO, "Звонки (личные и групповые) записываются автоматически с момента соединения в «Загрузки/CoMind/Calls» в формате M4A: левый канал — вы, правый — собеседник. Запись идёт из аудиопотока самого клиента, поэтому работает на любом телефоне. Во многих странах записывать разговор можно только с согласия собеседника — предупредите его.", null, null));

        rows.add(new Row(TYPE_HEADER, "Журнал событий", null, null));
        rows.add(action("Открыть журнал", () -> "", () -> presentFragment(new com.comind.journal.JournalActivity())));
        rows.add(new Row(TYPE_CHECK, "Вести журнал", CoMindConfig::journalEnabled, CoMindConfig::setJournalEnabled));
        rows.add(new Row(TYPE_CHECK, "Записывать статусы «в сети»", CoMindConfig::journalStatuses, CoMindConfig::setJournalStatuses));
        rows.add(action("Хранить", () -> CoMindConfig.journalKeepDays() == 0 ? "всегда" : CoMindConfig.journalKeepDays() + " дн.", this::chooseKeepDays));
        rows.add(new Row(TYPE_INFO, "Записываются сообщения, правки, удаления, прочтения, статусы, изменения профилей, звонки, реакции, вступления и выходы участников и действия ИИ. Всё хранится только на телефоне. Журнал одного чата — в меню чата → «Журнал чата».", null, null));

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
        listView = new RecyclerListView(context);
        listView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
        listView.setAdapter(new Adapter());
        listView.setOnItemClickListener((view, position) -> {
            Row row = rows.get(position);
            if (row.type == TYPE_ACTION && row.action != null) {
                row.action.run();
            } else if (row.type == TYPE_CHECK && view instanceof TextCheckCell) {
                boolean value = !row.getter.get();
                row.setter.set(value);
                ((TextCheckCell) view).setChecked(value);
            }
        });
        frame.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        fragmentView = frame;
        return fragmentView;
    }

    private static String modelStatus() {
        if (com.comind.ai.LlmEngine.backend() == com.comind.ai.LlmEngine.BACKEND_REMOTE) {
            return "сервер";
        }
        com.comind.ai.LlmEngine.ModelInfo m = com.comind.ai.LlmEngine.selectedModel();
        if (com.comind.ai.LlmEngine.isDownloading()) {
            return "скачивается…";
        }
        return m.id + (m.isDownloaded() ? "" : " (не скачана)");
    }

    private void refresh() {
        if (listView != null && listView.getAdapter() != null) {
            listView.getAdapter().notifyDataSetChanged();
        }
    }

    private void chooseModel() {
        if (getParentActivity() == null) {
            return;
        }
        com.comind.ai.LlmEngine.ModelInfo[] models = com.comind.ai.LlmEngine.MODELS;
        CharSequence[] items = new CharSequence[models.length + 1];
        for (int i = 0; i < models.length; i++) {
            boolean selected = com.comind.ai.LlmEngine.backend() == com.comind.ai.LlmEngine.BACKEND_LOCAL
                    && models[i].id.equals(com.comind.ai.LlmEngine.selectedModelId());
            items[i] = (selected ? "● " : "○ ") + models[i].title + (models[i].isDownloaded() ? " ✓" : "");
        }
        items[models.length] = (com.comind.ai.LlmEngine.backend() == com.comind.ai.LlmEngine.BACKEND_REMOTE ? "● " : "○ ")
                + "Свой сервер (Ollama / LM Studio / OpenAI-совместимый)…";
        org.telegram.ui.ActionBar.AlertDialog.Builder b = new org.telegram.ui.ActionBar.AlertDialog.Builder(getParentActivity());
        b.setTitle("Модель ИИ");
        b.setItems(items, (d, which) -> {
            if (which == models.length) {
                editRemote();
                return;
            }
            com.comind.ai.LlmEngine.ModelInfo m = models[which];
            com.comind.ai.LlmEngine.setBackend(com.comind.ai.LlmEngine.BACKEND_LOCAL);
            com.comind.ai.LlmEngine.setSelectedModelId(m.id);
            com.comind.ai.LlmEngine.unload();
            if (!m.isDownloaded()) {
                startDownload(m);
            }
            refresh();
        });
        showDialog(b.create());
    }

    private void startDownload(com.comind.ai.LlmEngine.ModelInfo m) {
        org.telegram.ui.Components.BulletinFactory.of(this).createSimpleBulletin(R.raw.ic_download, "Скачиваю модель " + m.id + "…").show();
        com.comind.ai.LlmEngine.download(m, new com.comind.ai.LlmEngine.ProgressListener() {
            @Override
            public void onProgress(long done, long total) {
                org.telegram.messenger.AndroidUtilities.runOnUIThread(() -> refresh());
            }

            @Override
            public void onDone(String error) {
                org.telegram.messenger.AndroidUtilities.runOnUIThread(() -> {
                    refresh();
                    if (getParentActivity() != null) {
                        org.telegram.ui.Components.BulletinFactory.of(CoMindSettingsActivity.this).createSimpleBulletin(
                                error == null ? R.raw.contact_check : R.raw.error,
                                error == null ? "Модель скачана" : "Ошибка скачивания: " + error).show();
                    }
                });
            }
        });
        refresh();
    }

    private void editRemote() {
        android.content.Context ctx = getParentActivity();
        android.widget.LinearLayout box = new android.widget.LinearLayout(ctx);
        box.setOrientation(android.widget.LinearLayout.VERTICAL);
        box.setPadding(org.telegram.messenger.AndroidUtilities.dp(20), 0, org.telegram.messenger.AndroidUtilities.dp(20), 0);
        android.widget.EditText url = field(ctx, "Адрес, напр. http://192.168.1.10:11434/v1", com.comind.ai.LlmEngine.remoteUrl());
        android.widget.EditText model = field(ctx, "Модель, напр. qwen2.5:7b", com.comind.ai.LlmEngine.remoteModel());
        android.widget.EditText key = field(ctx, "API-ключ (если нужен)", com.comind.ai.LlmEngine.remoteKey());
        box.addView(url);
        box.addView(model);
        box.addView(key);
        org.telegram.ui.ActionBar.AlertDialog.Builder b = new org.telegram.ui.ActionBar.AlertDialog.Builder(ctx);
        b.setTitle("Свой сервер модели");
        b.setView(box);
        b.setPositiveButton("Сохранить", (d, w) -> {
            com.comind.ai.LlmEngine.setRemote(url.getText().toString().trim(), model.getText().toString().trim(), key.getText().toString().trim());
            com.comind.ai.LlmEngine.setBackend(com.comind.ai.LlmEngine.BACKEND_REMOTE);
            refresh();
        });
        b.setNegativeButton("Отмена", null);
        showDialog(b.create());
    }

    private static android.widget.EditText field(android.content.Context ctx, String hint, String value) {
        android.widget.EditText e = new android.widget.EditText(ctx);
        e.setHint(hint);
        e.setText(value);
        e.setSingleLine(true);
        e.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        e.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint));
        return e;
    }

    private class Adapter extends RecyclerListView.SelectionAdapter {

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            return holder.getItemViewType() == TYPE_CHECK || holder.getItemViewType() == TYPE_ACTION;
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
            } else if (viewType == TYPE_ACTION) {
                view = new org.telegram.ui.Cells.TextSettingsCell(context);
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
            } else if (row.type == TYPE_ACTION) {
                ((org.telegram.ui.Cells.TextSettingsCell) holder.itemView).setTextAndValue(row.text, row.value.get(), true);
            } else if (row.type == TYPE_CHECK) {
                boolean nextIsCheck = position + 1 < rows.size() && rows.get(position + 1).type == TYPE_CHECK;
                ((TextCheckCell) holder.itemView).setTextAndCheck(row.text, row.getter.get(), nextIsCheck);
            } else {
                ((TextInfoPrivacyCell) holder.itemView).setText(row.text);
            }
        }
    }

    private void chooseKeepDays() {
        int[] values = {7, 30, 90, 365, 0};
        CharSequence[] names = {"7 дней", "30 дней", "90 дней", "1 год", "Всегда"};
        org.telegram.ui.ActionBar.AlertDialog.Builder b = new org.telegram.ui.ActionBar.AlertDialog.Builder(getParentActivity());
        b.setTitle("Хранить журнал");
        b.setItems(names, (d, which) -> {
            CoMindConfig.setJournalKeepDays(values[which]);
            if (listView != null && listView.getAdapter() != null) {
                listView.getAdapter().notifyDataSetChanged();
            }
        });
        showDialog(b.create());
    }
}
