package com.comind.agent;

import android.content.Context;
import android.text.TextUtils;
import android.widget.EditText;
import android.widget.FrameLayout;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.LayoutHelper;

/** Chat menu → "AI in this chat": what the AI may do here and how it should write. */
public final class ChatAiDialog {

    private ChatAiDialog() {
    }

    public static void show(BaseFragment fragment, long dialogId) {
        Context ctx = fragment.getParentActivity();
        if (ctx == null) {
            return;
        }
        int account = fragment.getCurrentAccount();
        int mode = AgentPrefs.chatMode(account, dialogId);
        String persona = AgentPrefs.chatPersona(account, dialogId);
        CharSequence[] items = {
                (mode == AgentPrefs.MODE_OFF ? "● " : "○ ") + "Выключено",
                (mode == AgentPrefs.MODE_DRAFT ? "● " : "○ ") + "Черновик — ИИ готовит ответ, вы отправляете",
                (mode == AgentPrefs.MODE_AUTO ? "● " : "○ ") + "Автоответ — ИИ отвечает сам",
                "Указания для ИИ…" + (TextUtils.isEmpty(persona) ? "" : " (" + persona + ")"),
        };
        AlertDialog.Builder b = new AlertDialog.Builder(ctx);
        b.setTitle("ИИ в этом чате");
        b.setItems(items, (d, which) -> {
            if (which <= 2) {
                AgentPrefs.setChatMode(account, dialogId, which);
                AutoResponder.init();
                String msg = which == AgentPrefs.MODE_OFF ? "ИИ в этом чате выключен"
                        : which == AgentPrefs.MODE_DRAFT ? "ИИ будет готовить черновики ответов"
                        : "ИИ будет отвечать сам (не больше " + AgentPrefs.maxAutoRepliesPerHour(account) + " раз в час)";
                BulletinFactory.of(fragment).createSimpleBulletin(org.telegram.messenger.R.raw.contact_check, msg).show();
            } else {
                editPersona(fragment, account, dialogId);
            }
        });
        fragment.showDialog(b.create());
    }

    private static void editPersona(BaseFragment fragment, int account, long dialogId) {
        Context ctx = fragment.getParentActivity();
        EditText edit = new EditText(ctx);
        edit.setText(AgentPrefs.chatPersona(account, dialogId));
        edit.setHint("Например: это мой начальник, пиши вежливо и на «вы»");
        edit.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        edit.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint));
        FrameLayout frame = new FrameLayout(ctx);
        frame.setPadding(AndroidUtilities.dp(20), 0, AndroidUtilities.dp(20), 0);
        frame.addView(edit, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        AlertDialog.Builder b = new AlertDialog.Builder(ctx);
        b.setTitle("Указания для ИИ");
        b.setView(frame);
        b.setPositiveButton("Сохранить", (d, w) -> AgentPrefs.setChatPersona(account, dialogId, edit.getText().toString().trim()));
        b.setNegativeButton("Отмена", null);
        fragment.showDialog(b.create());
    }
}
