package com.comind.agent;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.speech.RecognizerIntent;
import android.text.InputType;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.comind.CoMindSettingsActivity;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Dictation.DictationRecognizer;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The "Assistant" chat: talk to the on-device AI by text or voice, as with a person.
 * Actions the AI wants to take show up as buttons to confirm.
 */
public class AssistantActivity extends BaseFragment {

    private static final int MENU_CLEAR = 1;
    private static final int MENU_SETTINGS = 2;
    private static final int MENU_TASKS = 3;
    private static final int REQUEST_SPEECH = 7310;
    private static final ExecutorService worker = Executors.newSingleThreadExecutor();

    private final ArrayList<AssistantStore.Message> items = new ArrayList<>();
    private RecyclerListView listView;
    private LinearLayoutManager layoutManager;
    private EditText input;
    private ImageView micButton;
    private ImageView sendButton;
    private DictationRecognizer recognizer;
    private boolean busy;
    private String statusText;
    private final Runnable reloadListener = this::reload;

    @Override
    public boolean onFragmentCreate() {
        AssistantChatEvents.add(reloadListener);
        return super.onFragmentCreate();
    }

    @Override
    public void onFragmentDestroy() {
        AssistantChatEvents.remove(reloadListener);
        if (recognizer != null) {
            recognizer.cancel();
            recognizer = null;
        }
        super.onFragmentDestroy();
    }

    @Override
    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setTitle("Ассистент");
        actionBar.setSubtitle("локальный ИИ CoMind");
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                } else if (id == MENU_CLEAR) {
                    AssistantStore.get().clearMessages(currentAccount);
                    reload();
                } else if (id == MENU_SETTINGS) {
                    presentFragment(new CoMindSettingsActivity());
                } else if (id == MENU_TASKS) {
                    send("Покажи список моих задач", false);
                }
            }
        });
        ActionBarMenu menu = actionBar.createMenu();
        ActionBarMenuItem more = menu.addItem(0, R.drawable.ic_ab_other);
        more.addSubItem(MENU_TASKS, R.drawable.msg_recent, "Задачи по таймеру");
        more.addSubItem(MENU_SETTINGS, R.drawable.msg_settings, "Модель и настройки ИИ");
        more.addSubItem(MENU_CLEAR, R.drawable.msg_delete, "Очистить переписку");

        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));

        listView = new RecyclerListView(context);
        layoutManager = new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false);
        layoutManager.setStackFromEnd(true);
        listView.setLayoutManager(layoutManager);
        listView.setAdapter(new Adapter());
        listView.setPadding(0, AndroidUtilities.dp(6), 0, AndroidUtilities.dp(6));
        listView.setClipToPadding(false);
        root.addView(listView, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f));

        LinearLayout bar = new LinearLayout(context);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setBackgroundColor(Theme.getColor(Theme.key_chat_messagePanelBackground));
        bar.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(4), AndroidUtilities.dp(4), AndroidUtilities.dp(4));

        input = new EditText(context);
        input.setHint("Сообщение ассистенту");
        input.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
        input.setTextColor(Theme.getColor(Theme.key_chat_messagePanelText));
        input.setHintTextColor(Theme.getColor(Theme.key_chat_messagePanelHint));
        input.setBackground(null);
        input.setMaxLines(6);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        bar.addView(input, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));

        micButton = makeButton(context, R.drawable.input_mic);
        micButton.setOnClickListener(v -> toggleVoice());
        bar.addView(micButton, LayoutHelper.createLinear(48, 48));

        sendButton = makeButton(context, R.drawable.ic_send);
        sendButton.setColorFilter(Theme.getColor(Theme.key_chat_messagePanelSend));
        sendButton.setOnClickListener(v -> {
            String text = input.getText().toString().trim();
            if (!text.isEmpty()) {
                input.setText("");
                send(text, false);
            }
        });
        bar.addView(sendButton, LayoutHelper.createLinear(48, 48));
        root.addView(bar, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        fragmentView = root;
        reload();
        if (items.isEmpty()) {
            AssistantStore.get().addMessage(currentAccount, AssistantStore.ROLE_ASSISTANT,
                    "Привет! Я ассистент CoMind и работаю прямо на телефоне. Могу пересказать чаты, ответить кому-то, " +
                            "выключить уведомления, разложить чаты по папкам или напоминать о чём-то по расписанию. " +
                            "Пишите или нажмите 🎤 и говорите.\n\nНапример: «что нового в непрочитанных?», «заглуши рабочие чаты до утра», " +
                            "«каждый день в 9:00 делай сводку непрочитанного».", null, false);
            reload();
        }
        return fragmentView;
    }

    private ImageView makeButton(Context context, int icon) {
        ImageView b = new ImageView(context);
        b.setImageResource(icon);
        b.setScaleType(ImageView.ScaleType.CENTER);
        b.setColorFilter(Theme.getColor(Theme.key_chat_messagePanelIcons));
        b.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector), Theme.RIPPLE_MASK_CIRCLE_20DP));
        return b;
    }

    private void reload() {
        items.clear();
        items.addAll(AssistantStore.get().messages(currentAccount, 300));
        if (listView != null && listView.getAdapter() != null) {
            listView.getAdapter().notifyDataSetChanged();
            listView.scrollToPosition(Math.max(0, getRowCount() - 1));
        }
    }

    private int getRowCount() {
        return items.size() + (busy ? 1 : 0);
    }

    private void setStatus(String status) {
        AndroidUtilities.runOnUIThread(() -> {
            statusText = status;
            if (listView != null && listView.getAdapter() != null && busy) {
                listView.getAdapter().notifyItemChanged(items.size());
            }
        });
    }

    private void send(String text, boolean voice) {
        if (busy) {
            return;
        }
        final ArrayList<AssistantStore.Message> history = new ArrayList<>(items);
        AssistantStore.get().addMessage(currentAccount, AssistantStore.ROLE_USER, text, null, voice);
        busy = true;
        statusText = "думаю…";
        reload();
        final int account = currentAccount;
        worker.execute(() -> {
            Agent.Result r = Agent.run(account, history, text, false, this::setStatus);
            AssistantStore.get().addMessage(account, AssistantStore.ROLE_ASSISTANT, r.text,
                    r.actions == null ? null : r.actions.toString(), false);
            AndroidUtilities.runOnUIThread(() -> {
                busy = false;
                reload();
            });
        });
    }

    // ---- confirmations ----

    private void runAction(AssistantStore.Message msg, int index) {
        final int account = currentAccount;
        worker.execute(() -> {
            try {
                JSONArray arr = new JSONArray(msg.actions);
                JSONObject a = arr.getJSONObject(index);
                if (a.optBoolean("done") || a.optBoolean("cancelled")) {
                    return;
                }
                String res = AgentTools.execute(account, a);
                a.put("done", true);
                AssistantStore.get().setActions(msg.id, arr.toString());
                AssistantStore.get().addMessage(account, AssistantStore.ROLE_SYSTEM, "✅ " + a.optString("desc") + " — " + res, null, false);
            } catch (Exception e) {
                FileLog.e(e);
                AssistantStore.get().addMessage(account, AssistantStore.ROLE_SYSTEM, "⚠️ Не удалось: " + e.getMessage(), null, false);
            }
            AndroidUtilities.runOnUIThread(this::reload);
        });
    }

    private void cancelActions(AssistantStore.Message msg) {
        try {
            JSONArray arr = new JSONArray(msg.actions);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject a = arr.getJSONObject(i);
                if (!a.optBoolean("done")) {
                    a.put("cancelled", true);
                }
            }
            AssistantStore.get().setActions(msg.id, arr.toString());
        } catch (Exception e) {
            FileLog.e(e);
        }
        reload();
    }

    // ---- voice ----

    private void toggleVoice() {
        if (recognizer != null) {
            recognizer.stop();
            return;
        }
        Activity activity = getParentActivity();
        if (activity == null) {
            return;
        }
        if (Build.VERSION.SDK_INT >= 23 && activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            activity.requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 3);
            return;
        }
        micButton.setColorFilter(Theme.getColor(Theme.key_chat_recordedVoiceDot));
        input.setHint("Слушаю… нажмите 🎤 ещё раз, чтобы закончить");
        long dialog = UserConfig.getInstance(currentAccount).getClientUserId();
        recognizer = new DictationRecognizer(activity, currentAccount, dialog, false, new DictationRecognizer.Listener() {
            @Override
            public void onLevel(float level) {
            }

            @Override
            public void onText(String full) {
                if (input != null) {
                    input.setText(full);
                    input.setSelection(input.length());
                }
            }

            @Override
            public void onStopped(String full, String error) {
                recognizer = null;
                micButton.setColorFilter(Theme.getColor(Theme.key_chat_messagePanelIcons));
                input.setHint("Сообщение ассистенту");
                if (error != null && TextUtils.isEmpty(full)) {
                    systemSpeechFallback();
                    return;
                }
                if (!TextUtils.isEmpty(full)) {
                    input.setText("");
                    send(full.trim(), true);
                }
            }
        });
        try {
            recognizer.start();
        } catch (Throwable t) {
            FileLog.e(t);
            recognizer = null;
            systemSpeechFallback();
        }
    }

    /** When Telegram's on-device recognizer has no model: the system speech service (offline if possible). */
    private void systemSpeechFallback() {
        try {
            Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            i.putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true);
            i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag());
            i.putExtra(RecognizerIntent.EXTRA_PROMPT, "Говорите");
            startActivityForResult(i, REQUEST_SPEECH);
        } catch (Exception e) {
            AssistantStore.get().addMessage(currentAccount, AssistantStore.ROLE_SYSTEM,
                    "Распознавание речи недоступно. Скачайте языковую модель: Настройки → Конфиденциальность/Речь (диктовка Telegram).", null, false);
            reload();
        }
    }

    @Override
    public void onActivityResultFragment(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQUEST_SPEECH && resultCode == Activity.RESULT_OK && data != null) {
            ArrayList<String> res = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
            if (res != null && !res.isEmpty() && !TextUtils.isEmpty(res.get(0))) {
                send(res.get(0), true);
            }
        }
    }

    // ---- list ----

    private class Adapter extends RecyclerListView.SelectionAdapter {

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            return false;
        }

        @Override
        public int getItemCount() {
            return getRowCount();
        }

        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            return new RecyclerListView.Holder(new BubbleCell(parent.getContext()));
        }

        @Override
        public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {
            BubbleCell cell = (BubbleCell) holder.itemView;
            if (position >= items.size()) {
                cell.bindStatus(statusText == null ? "думаю…" : statusText);
            } else {
                cell.bind(items.get(position));
            }
        }
    }

    private class BubbleCell extends FrameLayout {
        private final LinearLayout bubble;
        private final TextView text;
        private final TextView time;
        private final LinearLayout buttons;

        BubbleCell(Context context) {
            super(context);
            setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            bubble = new LinearLayout(context);
            bubble.setOrientation(LinearLayout.VERTICAL);
            bubble.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(8), AndroidUtilities.dp(12), AndroidUtilities.dp(6));
            text = new TextView(context);
            text.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
            text.setTextIsSelectable(true);
            bubble.addView(text);
            time = new TextView(context);
            time.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 11);
            time.setGravity(Gravity.END);
            bubble.addView(time, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            buttons = new LinearLayout(context);
            buttons.setOrientation(LinearLayout.VERTICAL);
            bubble.addView(buttons, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
            addView(bubble, LayoutHelper.createFrame(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.LEFT, 10, 3, 60, 3));
        }

        private void style(int role) {
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(AndroidUtilities.dp(16));
            int textColor;
            int gravity;
            if (role == AssistantStore.ROLE_USER) {
                bg.setColor(Theme.getColor(Theme.key_chat_outBubble));
                textColor = Theme.getColor(Theme.key_chat_messageTextOut);
                gravity = Gravity.RIGHT;
            } else if (role == AssistantStore.ROLE_ASSISTANT) {
                bg.setColor(Theme.getColor(Theme.key_chat_inBubble));
                textColor = Theme.getColor(Theme.key_chat_messageTextIn);
                gravity = Gravity.LEFT;
            } else {
                bg.setColor(Theme.getColor(Theme.key_chat_serviceBackground));
                textColor = Theme.getColor(Theme.key_chat_serviceText);
                gravity = Gravity.CENTER_HORIZONTAL;
            }
            bubble.setBackground(bg);
            text.setTextColor(textColor);
            time.setTextColor((textColor & 0x00FFFFFF) | 0x99000000);
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) bubble.getLayoutParams();
            lp.gravity = gravity;
            int big = AndroidUtilities.dp(60), small = AndroidUtilities.dp(10);
            lp.leftMargin = gravity == Gravity.RIGHT ? big : small;
            lp.rightMargin = gravity == Gravity.LEFT ? big : small;
            bubble.setLayoutParams(lp);
        }

        void bindStatus(String status) {
            style(AssistantStore.ROLE_ASSISTANT);
            text.setText("⏳ " + status);
            time.setText("");
            buttons.removeAllViews();
        }

        void bind(AssistantStore.Message m) {
            style(m.role);
            text.setText(m.voice ? "🎤 " + m.text : m.text);
            time.setText(new SimpleDateFormat("HH:mm", Locale.US).format(new Date(m.date)));
            buttons.removeAllViews();
            if (TextUtils.isEmpty(m.actions)) {
                return;
            }
            try {
                JSONArray arr = new JSONArray(m.actions);
                boolean anyOpen = false;
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject a = arr.getJSONObject(i);
                    final int idx = i;
                    String label;
                    boolean open = !a.optBoolean("done") && !a.optBoolean("cancelled");
                    if (a.optBoolean("done")) {
                        label = "✅ " + a.optString("desc");
                    } else if (a.optBoolean("cancelled")) {
                        label = "✖ " + a.optString("desc");
                    } else {
                        label = "▶ Выполнить: " + a.optString("desc");
                        anyOpen = true;
                    }
                    TextView b = actionButton(label, open);
                    if (open) {
                        b.setOnClickListener(v -> runAction(m, idx));
                    }
                    buttons.addView(b, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 0));
                }
                if (anyOpen) {
                    TextView cancel = actionButton("Отменить", true);
                    cancel.setOnClickListener(v -> cancelActions(m));
                    buttons.addView(cancel, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 6, 0, 0));
                }
            } catch (Exception e) {
                FileLog.e(e);
            }
        }

        private TextView actionButton(String label, boolean enabled) {
            TextView b = new TextView(getContext());
            b.setText(label);
            b.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            b.setPadding(AndroidUtilities.dp(10), AndroidUtilities.dp(8), AndroidUtilities.dp(10), AndroidUtilities.dp(8));
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(AndroidUtilities.dp(10));
            bg.setColor(enabled ? Theme.getColor(Theme.key_featuredStickers_addButton) : 0x33888888);
            b.setBackground(bg);
            b.setTextColor(enabled ? Theme.getColor(Theme.key_featuredStickers_buttonText) : Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            return b;
        }
    }
}
