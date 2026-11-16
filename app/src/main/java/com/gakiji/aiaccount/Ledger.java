package com.gakiji.aiaccount;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.ArrayList;
import java.util.List;

final class Ledger extends SQLiteOpenHelper {
    private static Ledger instance;
    private volatile long generation;

    long generation() { return generation; }
    void invalidateTasks() { generation++; }
    static synchronized Ledger get(Context context) {
        if (instance == null) instance = new Ledger(context.getApplicationContext());
        return instance;
    }

    private final Context context;

    private Ledger(Context context) {
        super(context, "ledger.db", null, 5);
        this.context = context;
    }

    @Override public void onConfigure(SQLiteDatabase db) { db.setForeignKeyConstraintsEnabled(true); }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("""
                CREATE TABLE accounts (id INTEGER PRIMARY KEY, name TEXT NOT NULL UNIQUE,
                opening INTEGER NOT NULL, match_payment TEXT NOT NULL DEFAULT '')
                """);
        db.execSQL("""
                CREATE TABLE entries (id INTEGER PRIMARY KEY, fingerprint TEXT UNIQUE,
                source TEXT NOT NULL, merchant TEXT NOT NULL, payment TEXT NOT NULL,
                tail TEXT NOT NULL, trade_time TEXT NOT NULL, cents INTEGER NOT NULL CHECK(cents>0),
                direction INTEGER NOT NULL CHECK(direction IN (-1,1)), created INTEGER NOT NULL,
                category TEXT NOT NULL DEFAULT 'uncategorized', method TEXT NOT NULL DEFAULT '',
                bank TEXT NOT NULL DEFAULT '', state INTEGER NOT NULL CHECK(state IN (0,1,2)),
                account INTEGER REFERENCES accounts(id), revision INTEGER NOT NULL DEFAULT 0, refund_of TEXT)
                """);
        db.execSQL("CREATE TABLE rules (merchant TEXT NOT NULL, direction INTEGER NOT NULL,"
                + " category TEXT NOT NULL, PRIMARY KEY(merchant,direction))");
        createNotifyTables(db);
    }

    @Override public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 2) db.execSQL("ALTER TABLE entries ADD COLUMN refund_of TEXT");
        if (oldVersion < 3) backfillAccounts(db);
        if (oldVersion < 4) postCompleteDrafts(db);
        if (oldVersion < 5) createNotifyTables(db);
    }

    private void createNotifyTables(SQLiteDatabase db) {
        db.execSQL("""
                CREATE TABLE IF NOT EXISTS notify_rules (id INTEGER PRIMARY KEY,
                pkg TEXT NOT NULL UNIQUE, name TEXT NOT NULL DEFAULT '',
                enabled INTEGER NOT NULL DEFAULT 1, direction INTEGER NOT NULL DEFAULT -1,
                category TEXT NOT NULL DEFAULT 'other_expense', merchant TEXT NOT NULL DEFAULT '',
                keywords TEXT NOT NULL DEFAULT '', amount TEXT NOT NULL DEFAULT '',
                payment TEXT NOT NULL DEFAULT '', account INTEGER REFERENCES accounts(id))
                """);
        db.execSQL("""
                CREATE TABLE IF NOT EXISTS account_rules (merchant TEXT NOT NULL,
                direction INTEGER NOT NULL, account INTEGER NOT NULL, PRIMARY KEY(merchant, direction))
                """);
        for (NotifyRule rule : NotifyRules.builtin()) insertNotifyRule(db, rule, true);
    }

    /** 支付宝账单详情不再要求交易单号，升级时把当前设置下本来会直接入账的草稿入账。 */
    private void postCompleteDrafts(SQLiteDatabase db) {
        boolean history = Cloud.prefs(context).getBoolean("history", false);
        var now = java.time.Instant.now();
        var zone = java.time.ZoneId.systemDefault();
        var posting = new ArrayList<Long>();
        try (Cursor rows = db.query("entries",
                new String[]{"id", "cents", "direction", "merchant", "payment", "trade_time"},
                "state=0 AND source=? AND trade_time<>'' AND payment<>''",
                new String[]{Bill.ALIPAY}, null, null, null)) {
            while (rows.moveToNext()) {
                var bill = new Bill(Bill.ALIPAY, "", rows.getLong(1), rows.getInt(2), rows.getString(3),
                        rows.getString(4), "", rows.getString(5), false);
                if (bill.shouldPost(history, now, zone)) posting.add(rows.getLong(0));
            }
        }
        for (long id : posting) {
            db.execSQL("UPDATE entries SET state=1 WHERE id=? AND state=0", new Object[]{id});
        }
    }

    /** 账户别名匹配放宽后，按新规则给此前未分配的流水补上账户。 */
    private void backfillAccounts(SQLiteDatabase db) {
        var updates = new ArrayList<long[]>();
        try (Cursor rows = db.query("entries", new String[]{"id", "payment"},
                "state IN (0,1) AND account IS NULL AND payment<>''", null, null, null, null)) {
            while (rows.moveToNext()) {
                long account = matchingAccount(db, rows.getString(1));
                if (account != 0) updates.add(new long[]{rows.getLong(0), account});
            }
        }
        for (long[] update : updates) {
            db.execSQL("UPDATE entries SET account=? WHERE id=? AND account IS NULL",
                    new Object[]{update[1], update[0]});
        }
    }

    record Entry(long id, String source, String merchant, String payment, String tail,
                 String tradeTime, long cents, int direction, long created, String category,
                 String method, String bank, int state, long account, int revision, String refundOf) {
        boolean refund() { return refundOf != null; }
    }
    record Account(long id, String name, long opening, long balance, String matchPayment) {}

    static final int DRAFT = 0, POSTED = 1, REMOVED = 2;
    private static final String[] COLUMNS = {"id", "source", "merchant", "payment", "tail",
            "trade_time", "cents", "direction", "created", "category", "method", "bank", "state",
            "account", "revision", "refund_of"};

    long add(Bill bill, boolean post) {
        return add(bill, post, "");
    }

    /** category 非空时优先于按商家学到的分类，通知规则用自己的分类。 */
    long add(Bill bill, boolean post, String category) {
        ContentValues values = new ContentValues();
        if (!bill.source().isEmpty()) values.put("fingerprint", bill.fingerprint());
        values.put("source", bill.source());
        if (bill.refund()) values.put("refund_of", bill.originalFingerprint());
        values.put("merchant", bill.merchant());
        values.put("payment", bill.payment());
        values.put("tail", bill.lastFour());
        values.put("trade_time", bill.tradeTime());
        values.put("cents", bill.cents());
        values.put("direction", bill.direction());
        values.put("created", System.currentTimeMillis());
        values.put("state", post ? POSTED : DRAFT);
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            if (!category.isEmpty()) {
                values.put("category", category);
            } else {
                try (Cursor rows = db.query("rules", new String[]{"category"}, "merchant=? AND direction=?",
                        new String[]{bill.merchant(), String.valueOf(bill.direction())}, null, null, null)) {
                    if (rows.moveToFirst()) values.put("category", rows.getString(0));
                }
            }
            if (!bill.payment().isEmpty()) {
                long match = matchingAccount(db, bill.payment());
                if (match != 0) values.put("account", match);
            } else {
                long match = merchantAccount(db, bill.merchant(), bill.direction());
                if (match != 0) values.put("account", match);
            }
            if (bill.refund() && post && !canPostRefund(db, bill.originalFingerprint(), bill.cents(), 0)) {
                values.put("state", DRAFT);
            }
            if (values.containsKey("fingerprint")) {
                db.execSQL("UPDATE entries SET fingerprint=NULL WHERE state=? AND fingerprint=?",
                        new Object[]{REMOVED, values.getAsString("fingerprint")});
            }
            long id = db.insertWithOnConflict("entries", null, values, SQLiteDatabase.CONFLICT_IGNORE);
            db.setTransactionSuccessful();
            return id;
        } finally {
            db.endTransaction();
        }
    }

    long addManual(Bill bill, String category, long account, boolean remember) {
        var db = getWritableDatabase();
        db.beginTransaction();
        try {
            long id = add(bill, false);
            Entry entry = id > 0 ? entry(id) : null;
            if (entry == null || !save(entry, bill.merchant(), bill.payment(), bill.cents(), category, account, remember)) {
                return -1;
            }
            db.setTransactionSuccessful();
            return id;
        } finally {
            db.endTransaction();
        }
    }

    private long matchingAccount(SQLiteDatabase db, String payment) {
        var candidates = new ArrayList<Account>();
        try (Cursor rows = db.query("accounts", new String[]{"id", "name", "opening", "match_payment"},
                "match_payment<>''", null, null, null, null)) {
            while (rows.moveToNext()) {
                candidates.add(new Account(rows.getLong(0), rows.getString(1), rows.getLong(2), 0,
                        rows.getString(3)));
            }
        }
        return bestAccount(candidates, payment);
    }

    /** 取别名匹配得分最高的账户；最高分被多个账户同时命中时留空，不猜。 */
    static long bestAccount(List<Account> accounts, String payment) {
        long match = 0;
        int bestScore = 0;
        for (Account account : accounts) {
            int score = PaymentAliases.match(account.matchPayment(), payment);
            if (score > bestScore) {
                match = account.id();
                bestScore = score;
            } else if (score == bestScore && score > 0) {
                match = 0;
            }
        }
        return match;
    }

    private long merchantAccount(SQLiteDatabase db, String merchant, int direction) {
        if (merchant.isBlank()) return 0;
        try (Cursor rows = db.query("account_rules", new String[]{"account"}, "merchant=? AND direction=?",
                new String[]{merchant, String.valueOf(direction)}, null, null, null)) {
            return rows.moveToFirst() ? rows.getLong(0) : 0;
        }
    }

    long merchantAccount(String merchant, int direction) {
        return merchantAccount(getReadableDatabase(), merchant, direction);
    }

    /** 用户勾选「记住」后，按商家记住这笔归属于哪个账户。 */
    void rememberAccount(String merchant, int direction, long account) {
        if (merchant.isBlank() || account <= 0) return;
        var values = new ContentValues();
        values.put("merchant", merchant);
        values.put("direction", direction);
        values.put("account", account);
        getWritableDatabase().insertWithOnConflict("account_rules", null, values,
                SQLiteDatabase.CONFLICT_REPLACE);
    }

    List<NotifyRule> notifyRules() {
        var result = new ArrayList<NotifyRule>();
        try (Cursor c = getReadableDatabase().query("notify_rules",
                new String[]{"id", "pkg", "name", "enabled", "direction", "category", "merchant",
                        "keywords", "amount", "payment", "account"},
                null, null, null, null, "enabled DESC, id")) {
            while (c.moveToNext()) {
                result.add(new NotifyRule(c.getLong(0), c.getString(1), c.getString(2), c.getInt(3) == 1,
                        c.getInt(4), c.getString(5), c.getString(6), c.getString(7), c.getString(8),
                        c.getString(9), c.isNull(10) ? 0 : c.getLong(10), ""));
            }
        }
        return result;
    }

    void saveNotifyRule(NotifyRule rule) {
        insertNotifyRule(getWritableDatabase(), rule, false);
    }

    /** 旧备份里没有通知规则表，恢复后补回内置规则（默认不启用）。 */
    void ensureBuiltinNotifyRules() {
        var db = getWritableDatabase();
        try (Cursor c = db.rawQuery("SELECT COUNT(*) FROM notify_rules", null)) {
            if (c.moveToFirst() && c.getLong(0) > 0) return;
        }
        for (NotifyRule rule : NotifyRules.builtin()) insertNotifyRule(db, rule, true);
    }

    private void insertNotifyRule(SQLiteDatabase db, NotifyRule rule, boolean keepExisting) {
        var values = new ContentValues();
        values.put("pkg", rule.pkg());
        values.put("name", rule.name());
        values.put("enabled", rule.enabled() ? 1 : 0);
        values.put("direction", rule.direction());
        values.put("category", rule.category());
        values.put("merchant", rule.merchant());
        values.put("keywords", rule.keywords());
        values.put("amount", rule.amount());
        values.put("payment", rule.payment());
        if (rule.account() == 0) values.putNull("account"); else values.put("account", rule.account());
        if (keepExisting) {
            db.insertWithOnConflict("notify_rules", null, values, SQLiteDatabase.CONFLICT_IGNORE);
        } else {
            db.execSQL("DELETE FROM notify_rules WHERE pkg=?", new Object[]{rule.pkg()});
            db.insertWithOnConflict("notify_rules", null, values, SQLiteDatabase.CONFLICT_REPLACE);
        }
    }

    void setNotifyRuleEnabled(long id, boolean enabled) {
        var values = new ContentValues();
        values.put("enabled", enabled ? 1 : 0);
        getWritableDatabase().update("notify_rules", values, "id=?", new String[]{String.valueOf(id)});
    }

    void deleteNotifyRule(long id) {
        getWritableDatabase().delete("notify_rules", "id=?", new String[]{String.valueOf(id)});
    }

    /** created 为新建账单，promoted 为合并时补齐信息后由草稿转为入账。 */
    record Notify(long id, boolean created, boolean promoted) {}

    /**
     * 通知账单入口。一笔自动扣款可能连收应用、支付应用、短信、银行 App、云闪付等多条通知，
     * 五分钟内金额与方向一致的按同一笔记账：不重复入账，只把更具体的信息补进已有账单。
     */
    Notify addFromNotify(Bill bill, long account, String category) {
        SQLiteDatabase db = getWritableDatabase();
        synchronized (this) {
            db.beginTransaction();
            try {
                long recent = recentSameAmount(db, bill.cents(), bill.direction(), 5 * 60_000L);
                if (recent != 0) {
                    Entry existing = entry(recent);
                    boolean promoted = false;
                    if (existing != null && existing.state() != REMOVED) {
                        var patch = new ContentValues();
                        if (existing.payment().isBlank() && !bill.payment().isBlank()) {
                            patch.put("payment", bill.payment());
                            patch.put("tail", bill.lastFour());
                        }
                        long owner = account != 0 ? account : matchingAccount(db, bill.payment());
                        if (existing.account() == 0 && owner != 0) patch.put("account", owner);
                        String fallback = Categories.fallback(bill.direction());
                        if (existing.category().equals(fallback) && !category.equals(fallback)) {
                            patch.put("category", category);
                            if (!bill.merchant().isBlank() && !bill.merchant().equals(existing.merchant())) {
                                patch.put("merchant", bill.merchant());
                            }
                        }
                        // 只在这次合并补齐了账户时才入账，用户特意留着的草稿不擅自处理。
                        if (existing.state() == DRAFT && patch.containsKey("account")) {
                            patch.put("state", POSTED);
                            promoted = true;
                        }
                        if (!patch.isEmpty()) {
                            patch.put("revision", existing.revision() + 1);
                            db.update("entries", patch, "id=? AND state<>2", new String[]{String.valueOf(recent)});
                        }
                    }
                    db.setTransactionSuccessful();
                    return new Notify(recent, false, promoted);
                }
                long id = add(bill, account != 0, category);
                if (id > 0 && account != 0) {
                    var values = new ContentValues();
                    values.put("account", account);
                    db.update("entries", values, "id=?", new String[]{String.valueOf(id)});
                }
                db.setTransactionSuccessful();
                return new Notify(id, true, false);
            } finally {
                db.endTransaction();
            }
        }
    }

    private long recentSameAmount(SQLiteDatabase db, long cents, int direction, long window) {
        try (Cursor c = db.query("entries", new String[]{"id"},
                "state<>2 AND cents=? AND direction=? AND created>=?",
                new String[]{String.valueOf(cents), String.valueOf(direction),
                        String.valueOf(System.currentTimeMillis() - window)},
                null, null, "id DESC", "1")) {
            return c.moveToFirst() ? c.getLong(0) : 0;
        }
    }

    private Entry read(Cursor c) {
        return new Entry(c.getLong(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4),
                c.getString(5), c.getLong(6), c.getInt(7), c.getLong(8), c.getString(9),
                c.getString(10), c.getString(11), c.getInt(12), c.getLong(13), c.getInt(14), c.getString(15));
    }

    Entry entry(long id) {
        try (Cursor c = getReadableDatabase().query("entries", COLUMNS, "id=?",
                new String[]{String.valueOf(id)}, null, null, null)) {
            return c.moveToFirst() ? read(c) : null;
        }
    }

    int draftCount() {
        try (Cursor count = getReadableDatabase().rawQuery("SELECT COUNT(*) FROM entries WHERE state=0", null)) {
            return count.moveToFirst() ? count.getInt(0) : 0;
        }
    }

    List<Entry> entries(int state, String search, int direction, int limit) {
        return entries(state, search, direction, limit, 0);
    }

    List<Entry> accountEntries(long account) {
        return entries(POSTED, "", 0, -1, account);
    }

    private List<Entry> entries(int state, String search, int direction, int limit, long account) {
        List<Entry> result = new ArrayList<>();
        String match = "state=? AND instr(lower(merchant || ' ' || payment || ' ' || bank || ' ' || method),lower(?))>0";
        if (direction > 0) match += " AND direction=1 AND refund_of IS NULL";
        if (direction < 0) match += " AND (direction=-1 OR refund_of IS NOT NULL)";
        String[] args;
        if (account == 0) {
            match += " AND category<>'" + Categories.BALANCE_ONLY + "'";
            args = new String[]{String.valueOf(state), search};
        } else {
            match += " AND account=?";
            args = new String[]{String.valueOf(state), search, String.valueOf(account)};
        }
        try (Cursor c = getReadableDatabase().query("entries", COLUMNS, match, args, null, null, "id DESC", limit < 0 ? null : String.valueOf(limit))) {
            while (c.moveToNext()) result.add(read(c));
        }
        return result;
    }

    synchronized boolean enrich(Entry entry, String category, String method, String bank, long generation) {
        if (this.generation != generation) return false;
        ContentValues values = new ContentValues();
        if (entry.category().equals(Categories.UNKNOWN)) values.put("category", category);
        values.put("method", method);
        values.put("bank", bank);
        return getWritableDatabase().update("entries", values, "id=? AND revision=? AND state=1",
                new String[]{String.valueOf(entry.id()), String.valueOf(entry.revision())}) == 1;
    }

    boolean save(Entry entry, String merchant, String payment, long cents, String category,
                 long account, boolean remember) {
        if (Categories.adjustment(entry.category())) {
            category = entry.category();
            account = entry.account();
            remember = false;
        }
        ContentValues values = new ContentValues();
        values.put("merchant", merchant);
        values.put("payment", payment);
        if (!entry.payment().equals(payment)) {
            values.put("method", "");
            values.put("bank", "");
            values.put("tail", "");
        }
        values.put("cents", cents);
        values.put("category", category);
        if (account == 0) values.putNull("account"); else values.put("account", account);
        values.put("state", POSTED);
        values.put("revision", entry.revision() + 1);

        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            if (entry.refund() && !canPostRefund(db, entry.refundOf(), cents, entry.id())) return false;
            try (Cursor c = db.rawQuery("""
                    SELECT COALESCE(SUM(r.cents),0) FROM entries p JOIN entries r ON r.refund_of=p.fingerprint
                    WHERE p.id=? AND r.state=1
                    """, new String[]{String.valueOf(entry.id())})) {
                if (c.moveToFirst() && c.getLong(0) > cents) return false;
            }
            boolean saved = db.update("entries", values, "id=? AND revision=? AND state<>2",
                    new String[]{String.valueOf(entry.id()), String.valueOf(entry.revision())}) == 1;
            if (saved && remember && !merchant.isBlank() && !category.equals(Categories.UNKNOWN)) {
                ContentValues rule = new ContentValues();
                rule.put("merchant", merchant);
                rule.put("direction", entry.direction());
                rule.put("category", category);
                db.insertWithOnConflict("rules", null, rule, SQLiteDatabase.CONFLICT_REPLACE);
            }
            db.setTransactionSuccessful();
            return saved;
        } finally {
            db.endTransaction();
        }
    }

    boolean postDrafts(java.util.List<Long> ids, long account) {
        if (ids.isEmpty() || account <= 0) return false;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            try (Cursor match = db.query("accounts", new String[]{"id"}, "id=?",
                    new String[]{String.valueOf(account)}, null, null, null)) {
                if (!match.moveToFirst()) return false;
            }
            var drafts = new ArrayList<Entry>();
            for (long id : ids) {
                Entry draft = entry(id);
                if (draft == null || draft.state() != DRAFT) return false;
                drafts.add(draft);
            }
            // A selected original purchase must post before its refunds.
            drafts.sort(java.util.Comparator.comparing(Entry::refund));
            for (Entry draft : drafts) {
                if (!save(draft, draft.merchant(), draft.payment(), draft.cents(),
                        draft.category(), account, false)) return false;
            }
            db.setTransactionSuccessful();
            return true;
        } finally {
            db.endTransaction();
        }
    }

    void remove(long id) {
        ContentValues values = new ContentValues();
        values.put("state", REMOVED);
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            String[] key = {String.valueOf(id)};
            db.update("entries", values, "id=?", key);
            db.execSQL("""
                    UPDATE entries SET state=0, revision=revision+1
                    WHERE state=1 AND refund_of=(SELECT fingerprint FROM entries WHERE id=?)
                    """, key);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    private boolean canPostRefund(SQLiteDatabase db, String original, long cents, long id) {
        try (Cursor c = db.rawQuery("""
                SELECT p.cents-COALESCE(SUM(r.cents),0)
                FROM entries p LEFT JOIN entries r ON r.refund_of=p.fingerprint AND r.state=1 AND r.id<>?
                WHERE p.fingerprint=? AND p.state=1 AND p.direction=-1 AND p.refund_of IS NULL
                GROUP BY p.id
                """, new String[]{String.valueOf(id), original})) {
            return c.moveToFirst() && c.getLong(0) >= cents;
        }
    }

    List<Account> accounts() {
        List<Account> result = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery("""
                SELECT a.id,a.name,a.opening,a.opening+COALESCE(SUM(e.cents*e.direction),0),a.match_payment
                FROM accounts a LEFT JOIN entries e ON e.account=a.id AND e.state=1
                GROUP BY a.id ORDER BY a.id
                """, null)) {
            while (c.moveToNext()) result.add(new Account(c.getLong(0), c.getString(1),
                    c.getLong(2), c.getLong(3), c.getString(4)));
        }
        return result;
    }

    boolean adjustBalance(long account, long target, boolean includeInStatistics) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            long current;
            try (Cursor c = db.rawQuery("""
                    SELECT a.opening+COALESCE(SUM(e.cents*e.direction),0)
                    FROM accounts a LEFT JOIN entries e ON e.account=a.id AND e.state=1
                    WHERE a.id=? GROUP BY a.id
                    """, new String[]{String.valueOf(account)})) {
                if (!c.moveToFirst()) return false;
                current = c.getLong(0);
            }
            long difference = Math.subtractExact(target, current);
            if (difference != 0) {
                if (difference < -99_999_999_999L || difference > 99_999_999_999L) return false;
                String category = includeInStatistics ? Categories.RECONCILIATION : Categories.BALANCE_ONLY;
                var time = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
                var bill = new Bill("", "", Math.abs(difference), difference < 0 ? -1 : 1,
                        "", "", "", time, false);
                if (addManual(bill, category, account, false) < 0) return false;
            }
            db.setTransactionSuccessful();
            return true;
        } catch (ArithmeticException outOfRange) {
            return false;
        } finally {
            db.endTransaction();
        }
    }

    boolean saveAccount(long id, String name, long opening, String payment) {
        ContentValues values = new ContentValues();
        values.put("name", name);
        if (id == 0) values.put("opening", opening);
        values.put("match_payment", PaymentAliases.save(payment));
        SQLiteDatabase db = getWritableDatabase();
        return id == 0 ? db.insertWithOnConflict("accounts", null, values, SQLiteDatabase.CONFLICT_IGNORE) != -1
                : db.updateWithOnConflict("accounts", values, "id=?", new String[]{String.valueOf(id)},
                SQLiteDatabase.CONFLICT_IGNORE) == 1;
    }
}
