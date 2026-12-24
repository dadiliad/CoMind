package com.comind.feed;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.text.TextUtils;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * What the user is interested in right now, learned from 👍/👎 on posts.
 * Each rating adds its words and its channel with weight ±1; weights decay exponentially
 * (half-life {@link #HALF_LIFE_DAYS}), so recent ratings matter more than old ones.
 * A post's score is the sum of the current weights of its words (normalized by length) plus channel affinity.
 */
public final class InterestModel extends SQLiteOpenHelper {

    public static final double HALF_LIFE_DAYS = 7.0;
    private static final String NAME = "comind_interest.db";

    private static volatile InterestModel instance;

    public static InterestModel get() {
        InterestModel local = instance;
        if (local == null) {
            synchronized (InterestModel.class) {
                local = instance;
                if (local == null) {
                    instance = local = new InterestModel(ApplicationLoader.applicationContext);
                }
            }
        }
        return local;
    }

    private InterestModel(Context context) {
        super(context, NAME, null, 1);
        setWriteAheadLoggingEnabled(true);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE ratings(account INTEGER NOT NULL, dialog_id INTEGER NOT NULL, mid INTEGER NOT NULL, " +
                "ts INTEGER NOT NULL, value INTEGER NOT NULL, text TEXT, PRIMARY KEY(account, dialog_id, mid))");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
    }

    // ---- ratings ----

    /** @param value 1 = interesting, -1 = not interesting, 0 = remove the rating */
    public synchronized void rate(int account, long dialogId, int mid, String text, int value) {
        try {
            SQLiteDatabase db = getWritableDatabase();
            if (value == 0) {
                db.delete("ratings", "account = ? AND dialog_id = ? AND mid = ?",
                        new String[]{String.valueOf(account), String.valueOf(dialogId), String.valueOf(mid)});
            } else {
                ContentValues v = new ContentValues();
                v.put("account", account);
                v.put("dialog_id", dialogId);
                v.put("mid", mid);
                v.put("ts", System.currentTimeMillis());
                v.put("value", value);
                v.put("text", text);
                db.insertWithOnConflict("ratings", null, v, SQLiteDatabase.CONFLICT_REPLACE);
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        profiles.remove(account);
    }

    /** The current rating of a post: 1, -1 or 0. */
    public int ratingOf(int account, long dialogId, int mid) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT value FROM ratings WHERE account = ? AND dialog_id = ? AND mid = ?",
                new String[]{String.valueOf(account), String.valueOf(dialogId), String.valueOf(mid)})) {
            return c.moveToFirst() ? c.getInt(0) : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    public int ratingCount(int account) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT COUNT(*) FROM ratings WHERE account = ?",
                new String[]{String.valueOf(account)})) {
            return c.moveToFirst() ? c.getInt(0) : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    // ---- profile ----

    /** Decayed weights of words and channels. */
    public static final class Profile {
        public final HashMap<String, Double> terms = new HashMap<>();
        public final HashMap<Long, Double> channels = new HashMap<>();
        public final HashMap<Long, Integer> rated = new HashMap<>();
    }

    private final Map<Integer, Profile> profiles = Collections.synchronizedMap(new HashMap<>());

    public Profile profile(int account) {
        Profile p = profiles.get(account);
        if (p != null) {
            return p;
        }
        p = buildProfile(account, System.currentTimeMillis());
        profiles.put(account, p);
        return p;
    }

    Profile buildProfile(int account, long now) {
        Profile p = new Profile();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT dialog_id, mid, ts, value, text FROM ratings WHERE account = ? ORDER BY ts DESC LIMIT 3000",
                new String[]{String.valueOf(account)})) {
            while (c.moveToNext()) {
                long did = c.getLong(0);
                int mid = c.getInt(1);
                double ageDays = Math.max(0, now - c.getLong(2)) / 86_400_000.0;
                double w = c.getInt(3) * Math.pow(0.5, ageDays / HALF_LIFE_DAYS);
                p.rated.put(key(did, mid), c.getInt(3));
                Double ch = p.channels.get(did);
                p.channels.put(did, (ch == null ? 0 : ch) + w);
                HashSet<String> words = new HashSet<>(tokenize(c.getString(4)));
                if (words.isEmpty()) {
                    continue;
                }
                double per = w / Math.sqrt(words.size());
                for (String t : words) {
                    Double old = p.terms.get(t);
                    p.terms.put(t, (old == null ? 0 : old) + per);
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        return p;
    }

    static long key(long did, int mid) {
        return did * 31L + mid;
    }

    /** Score of a post for the "For you" feed; higher is more interesting. */
    public static double score(Profile p, long dialogId, String text) {
        double s = 0;
        List<String> words = tokenize(text);
        if (!words.isEmpty()) {
            HashSet<String> uniq = new HashSet<>(words);
            double sum = 0;
            for (String t : uniq) {
                Double w = p.terms.get(t);
                if (w != null) {
                    sum += w;
                }
            }
            s += sum / Math.sqrt(uniq.size());
        }
        Double ch = p.channels.get(dialogId);
        if (ch != null) {
            s += 0.3 * Math.tanh(ch / 3.0);
        }
        return s;
    }

    /** Words the user currently likes most (positive weight), strongest first. */
    public static List<Map.Entry<String, Double>> topTerms(Profile p, int n, boolean positive) {
        ArrayList<Map.Entry<String, Double>> list = new ArrayList<>();
        for (Map.Entry<String, Double> e : p.terms.entrySet()) {
            if (positive ? e.getValue() > 0.05 : e.getValue() < -0.05) {
                list.add(e);
            }
        }
        Collections.sort(list, (a, b) -> positive ? Double.compare(b.getValue(), a.getValue()) : Double.compare(a.getValue(), b.getValue()));
        return list.subList(0, Math.min(n, list.size()));
    }

    // ---- text ----

    private static final HashSet<String> STOP = new HashSet<>();

    static {
        String[] ru = ("это этот эта эти того тому тогда также такой такие только когда которые который которая которое " +
                "чтобы если или потому почему через после перед между более менее очень можно нужно будет было были быть " +
                "есть нет все всех всем весь всего свой свои своих наши наше наших ваши ваше вашего тоже уже еще ещё даже " +
                "где здесь там тут как так вот они она оно него неё нее ним ними нас вас вам нам мне меня тебя тебе себя себе " +
                "сегодня завтра вчера сейчас теперь один одна одно два три новый новая новые новых подписаться канал канале " +
                "ссылка ссылке подробнее читать смотреть").split(" ");
        String[] en = ("this that these those with from have has had will would there their what when which while about " +
                "into over under more most some such than then them they your yours just also only very been were being " +
                "here http https www com").split(" ");
        Collections.addAll(STOP, ru);
        Collections.addAll(STOP, en);
    }

    /** Lower-cased word stems (first 6 letters) of words with 4+ letters, without stop words. */
    public static List<String> tokenize(String text) {
        ArrayList<String> out = new ArrayList<>();
        if (TextUtils.isEmpty(text)) {
            return out;
        }
        String s = text.toLowerCase(Locale.ROOT).replace('ё', 'е');
        StringBuilder w = new StringBuilder();
        for (int i = 0, n = s.length(); i <= n; i++) {
            char ch = i < n ? s.charAt(i) : ' ';
            if (Character.isLetter(ch) || (Character.isDigit(ch) && w.length() > 0)) {
                w.append(ch);
            } else if (w.length() > 0) {
                if (w.length() >= 4) {
                    String word = w.toString();
                    if (!STOP.contains(word)) {
                        out.add(word.length() > 6 ? word.substring(0, 6) : word);
                    }
                }
                w.setLength(0);
            }
        }
        return out;
    }
}
