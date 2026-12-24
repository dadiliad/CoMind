package com.comind.feed;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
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

import com.comind.history.HistoryRecorder;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ChatObject;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.messenger.R;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.ActionBarMenu;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.RecyclerListView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/** "For you": recent channel posts ranked by the user's current interests, with 👍/👎 to teach the ranking. */
public class FeedActivity extends BaseFragment {

    private static final int MENU_INTERESTS = 1;
    private static final int MENU_REFRESH = 2;
    private static final int DAYS = 3;

    public static final class Post {
        public long dialogId;
        public int mid;
        public int date;
        public String channel;
        public String text;
        public double score;
        public int rating;
        public String why;
    }

    private final ArrayList<Post> posts = new ArrayList<>();
    private RecyclerListView listView;
    private TextView emptyView;
    private boolean loading;

    @Override
    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle("Для вас");
        actionBar.setSubtitle("посты каналов по вашим интересам");
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                } else if (id == MENU_INTERESTS) {
                    showInterests();
                } else if (id == MENU_REFRESH) {
                    load();
                }
            }
        });
        ActionBarMenu menu = actionBar.createMenu();
        menu.addItem(MENU_REFRESH, R.drawable.msg_retry);
        menu.addItem(MENU_INTERESTS, R.drawable.msg_fave);

        FrameLayout frame = new FrameLayout(context);
        frame.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundGray));
        listView = new RecyclerListView(context);
        listView.setLayoutManager(new LinearLayoutManager(context, LinearLayoutManager.VERTICAL, false));
        listView.setAdapter(new Adapter());
        listView.setOnItemClickListener((view, position) -> {
            if (position >= 0 && position < posts.size()) {
                Post p = posts.get(position);
                Bundle args = new Bundle();
                args.putLong("chat_id", -p.dialogId);
                args.putInt("message_id", p.mid);
                presentFragment(new ChatActivity(args));
            }
        });
        frame.addView(listView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        emptyView = new TextView(context);
        emptyView.setGravity(Gravity.CENTER);
        emptyView.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        emptyView.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        emptyView.setPadding(AndroidUtilities.dp(32), 0, AndroidUtilities.dp(32), 0);
        emptyView.setText("Загрузка…");
        frame.addView(emptyView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        fragmentView = frame;
        load();
        return fragmentView;
    }

    private void load() {
        if (loading) {
            return;
        }
        loading = true;
        final int account = currentAccount;
        new Thread(() -> {
            ArrayList<Post> ranked = rank(account);
            AndroidUtilities.runOnUIThread(() -> {
                loading = false;
                posts.clear();
                posts.addAll(ranked);
                if (listView != null && listView.getAdapter() != null) {
                    listView.getAdapter().notifyDataSetChanged();
                }
                if (emptyView != null) {
                    emptyView.setText("Нет загруженных постов каналов за последние " + DAYS + " дня. Откройте несколько каналов, чтобы их посты попали в кэш.");
                    emptyView.setVisibility(posts.isEmpty() ? View.VISIBLE : View.GONE);
                }
            });
        }, "comindFeed").start();
    }

    /** Builds the ranked feed; also used by the AI assistant. Blocking. */
    public static ArrayList<Post> rank(int account) {
        int since = (int) (System.currentTimeMillis() / 1000) - DAYS * 86400;
        ArrayList<TLRPC.Message> msgs = MessagesStorage.getInstance(account).comindChannelPosts(since, 3000);
        MessagesController mc = MessagesController.getInstance(account);
        InterestModel.Profile profile = InterestModel.get().profile(account);
        long nowSec = System.currentTimeMillis() / 1000;
        ArrayList<Post> out = new ArrayList<>();
        HashSet<Long> groups = new HashSet<>();
        for (TLRPC.Message m : msgs) {
            TLRPC.Chat chat = mc.getChat(-m.dialog_id);
            if (chat == null || !ChatObject.isChannelAndNotMegaGroup(chat)) {
                continue;
            }
            if (m.grouped_id != 0) {
                if (TextUtils.isEmpty(m.message) || !groups.add(m.grouped_id)) {
                    continue;
                }
            }
            String text = HistoryRecorder.describe(m);
            if (TextUtils.isEmpty(text) || text.length() < 3) {
                continue;
            }
            Post p = new Post();
            p.dialogId = m.dialog_id;
            p.mid = m.id;
            p.date = m.date;
            p.channel = chat.title;
            p.text = text;
            Integer r = profile.rated.get(InterestModel.key(p.dialogId, p.mid));
            p.rating = r == null ? 0 : r;
            double ageHours = Math.max(0, nowSec - m.date) / 3600.0;
            p.score = InterestModel.score(profile, p.dialogId, text) + 0.15 * Math.exp(-ageHours / 24.0);
            p.why = explain(profile, text);
            out.add(p);
        }
        Collections.sort(out, (a, b) -> Double.compare(b.score, a.score));
        if (out.size() > 300) {
            return new ArrayList<>(out.subList(0, 300));
        }
        return out;
    }

    private static String explain(InterestModel.Profile profile, String text) {
        ArrayList<String> hits = new ArrayList<>();
        for (String t : new HashSet<>(InterestModel.tokenize(text))) {
            Double w = profile.terms.get(t);
            if (w != null && w > 0.1) {
                hits.add(t);
            }
            if (hits.size() >= 4) {
                break;
            }
        }
        return hits.isEmpty() ? null : "совпадает с интересами: " + TextUtils.join(", ", hits);
    }

    private void rate(Post p, int value) {
        int newValue = p.rating == value ? 0 : value;
        p.rating = newValue;
        final int account = currentAccount;
        new Thread(() -> InterestModel.get().rate(account, p.dialogId, p.mid, p.text, newValue), "comindRate").start();
        if (listView != null && listView.getAdapter() != null) {
            listView.getAdapter().notifyItemChanged(posts.indexOf(p));
        }
    }

    private void showInterests() {
        final int account = currentAccount;
        new Thread(() -> {
            InterestModel.Profile p = InterestModel.get().profile(account);
            List<Map.Entry<String, Double>> plus = InterestModel.topTerms(p, 15, true);
            List<Map.Entry<String, Double>> minus = InterestModel.topTerms(p, 10, false);
            int count = InterestModel.get().ratingCount(account);
            StringBuilder sb = new StringBuilder();
            sb.append("Оценено постов: ").append(count).append(". Старые оценки теряют вес вдвое каждые ")
                    .append((int) InterestModel.HALF_LIFE_DAYS).append(" дней.\n\n");
            sb.append("Интересно сейчас:\n");
            if (plus.isEmpty()) {
                sb.append("— пока ничего; ставьте 👍 интересным постам\n");
            }
            for (Map.Entry<String, Double> e : plus) {
                sb.append("• ").append(e.getKey()).append(String.format(java.util.Locale.US, "  %.2f", e.getValue())).append('\n');
            }
            if (!minus.isEmpty()) {
                sb.append("\nНеинтересно:\n");
                for (Map.Entry<String, Double> e : minus) {
                    sb.append("• ").append(e.getKey()).append('\n');
                }
            }
            String text = sb.toString();
            AndroidUtilities.runOnUIThread(() -> {
                if (getParentActivity() == null) {
                    return;
                }
                AlertDialog.Builder b = new AlertDialog.Builder(getParentActivity());
                b.setTitle("Мои интересы");
                b.setMessage(text);
                b.setPositiveButton("OK", null);
                showDialog(b.create());
            });
        }, "comindInterests").start();
    }

    private class Adapter extends RecyclerListView.SelectionAdapter {

        @Override
        public boolean isEnabled(RecyclerView.ViewHolder holder) {
            return true;
        }

        @Override
        public int getItemCount() {
            return posts.size();
        }

        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(ViewGroup parent, int viewType) {
            return new RecyclerListView.Holder(new PostCell(parent.getContext()));
        }

        @Override
        public void onBindViewHolder(RecyclerView.ViewHolder holder, int position) {
            Post p = posts.get(position);
            PostCell cell = (PostCell) holder.itemView;
            cell.channel.setText(p.channel);
            cell.time.setText(LocaleController.formatDateTime(p.date, true));
            cell.text.setText(p.text);
            cell.why.setText(p.why == null ? "" : p.why);
            cell.why.setVisibility(p.why == null ? View.GONE : View.VISIBLE);
            cell.bind(p);
        }
    }

    private class PostCell extends LinearLayout {
        final TextView channel;
        final TextView time;
        final TextView text;
        final TextView why;
        final TextView like;
        final TextView dislike;
        Post post;

        PostCell(Context context) {
            super(context);
            setOrientation(VERTICAL);
            RecyclerView.LayoutParams lp = new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(AndroidUtilities.dp(8), AndroidUtilities.dp(4), AndroidUtilities.dp(8), AndroidUtilities.dp(4));
            setLayoutParams(lp);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(Theme.getColor(Theme.key_windowBackgroundWhite));
            bg.setCornerRadius(AndroidUtilities.dp(12));
            setBackground(bg);
            int p = AndroidUtilities.dp(14);
            setPadding(p, AndroidUtilities.dp(10), p, AndroidUtilities.dp(6));

            LinearLayout top = new LinearLayout(context);
            channel = makeText(context, 15, Theme.key_windowBackgroundWhiteBlueText);
            channel.setTypeface(AndroidUtilities.bold());
            channel.setSingleLine(true);
            channel.setEllipsize(TextUtils.TruncateAt.END);
            time = makeText(context, 12, Theme.key_windowBackgroundWhiteGrayText);
            top.addView(channel, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
            top.addView(time, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, Gravity.CENTER_VERTICAL));
            addView(top);

            text = makeText(context, 15, Theme.key_windowBackgroundWhiteBlackText);
            text.setMaxLines(8);
            text.setEllipsize(TextUtils.TruncateAt.END);
            text.setPadding(0, AndroidUtilities.dp(6), 0, AndroidUtilities.dp(4));
            addView(text);

            why = makeText(context, 12, Theme.key_windowBackgroundWhiteGrayText);
            addView(why);

            LinearLayout buttons = new LinearLayout(context);
            buttons.setGravity(Gravity.END);
            like = makeButton(context, "👍 Интересно");
            dislike = makeButton(context, "👎 Неинтересно");
            like.setOnClickListener(v -> rate(post, 1));
            dislike.setOnClickListener(v -> rate(post, -1));
            buttons.addView(dislike);
            buttons.addView(like);
            addView(buttons, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }

        void bind(Post p) {
            post = p;
            style(like, p.rating == 1);
            style(dislike, p.rating == -1);
        }

        private void style(TextView b, boolean selected) {
            GradientDrawable d = new GradientDrawable();
            d.setCornerRadius(AndroidUtilities.dp(16));
            d.setColor(selected ? Theme.getColor(Theme.key_featuredStickers_addButton) : 0x14000000);
            b.setBackground(d);
            b.setTextColor(selected ? 0xFFFFFFFF : Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        }

        private TextView makeButton(Context context, String label) {
            TextView b = makeText(context, 13, Theme.key_windowBackgroundWhiteBlackText);
            b.setText(label);
            b.setPadding(AndroidUtilities.dp(12), AndroidUtilities.dp(6), AndroidUtilities.dp(12), AndroidUtilities.dp(6));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(AndroidUtilities.dp(6), AndroidUtilities.dp(4), 0, AndroidUtilities.dp(4));
            b.setLayoutParams(lp);
            return b;
        }

        private TextView makeText(Context context, int sizeDp, int colorKey) {
            TextView tv = new TextView(context);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_DIP, sizeDp);
            tv.setTextColor(Theme.getColor(colorKey));
            return tv;
        }
    }
}
