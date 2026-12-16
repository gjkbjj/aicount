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
        super(context, "ledger.db", null, 13);
        this.context = context;
    }

    @Override public void onConfigure(SQLiteDatabase db) { db.setForeignKeyConstraintsEnabled(true); }

    @Override public void onOpen(SQLiteDatabase db) {
        var preferences = Cloud.prefs(context);
        if (!preferences.contains("manage_accounts")) {
            try (Cursor accounts = db.rawQuery("SELECT 1 FROM accounts LIMIT 1", null)) {
                setAccountManagementEnabled(accounts.moveToFirst());
            }
        }
    }

    boolean accountManagementEnabled() {
        var preferences = Cloud.prefs(context);
        if (!preferences.contains("manage_accounts")) getReadableDatabase();
        return preferences.getBoolean("manage_accounts", false);
    }

    void setAccountManagementEnabled(boolean enabled) {
        Cloud.prefs(context).edit().putBoolean("manage_accounts", enabled).apply();
    }

    @Override public void onCreate(SQLiteDatabase db) {
        db.execSQL("""
                CREATE TABLE accounts (id INTEGER PRIMARY KEY, name TEXT NOT NULL UNIQUE,
                opening INTEGER NOT NULL, match_payment TEXT NOT NULL DEFAULT '',
                    campus_key TEXT UNIQUE, campus_sync TEXT NOT NULL DEFAULT '',
                    include_total INTEGER NOT NULL DEFAULT 1 CHECK(include_total IN (0,1)),
                    plugin_id TEXT UNIQUE, plugin_latest INTEGER, plugin_settled INTEGER,
                    plugin_slot TEXT NOT NULL DEFAULT '')
                """);
        db.execSQL("""
                CREATE TABLE entries (id INTEGER PRIMARY KEY, fingerprint TEXT UNIQUE,
                source TEXT NOT NULL, merchant TEXT NOT NULL, payment TEXT NOT NULL,
                tail TEXT NOT NULL, trade_time TEXT NOT NULL, cents INTEGER NOT NULL CHECK(cents>0),
                direction INTEGER NOT NULL CHECK(direction IN (-1,1)), created INTEGER NOT NULL,
                category TEXT NOT NULL DEFAULT 'uncategorized', method TEXT NOT NULL DEFAULT '',
                bank TEXT NOT NULL DEFAULT '', state INTEGER NOT NULL CHECK(state IN (0,1,2)),
                account INTEGER REFERENCES accounts(id), revision INTEGER NOT NULL DEFAULT 0, refund_of TEXT,
                node_dump TEXT NOT NULL DEFAULT '', transfer_to INTEGER REFERENCES accounts(id))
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
        if (oldVersion < 6) {
            db.execSQL("ALTER TABLE accounts ADD COLUMN campus_key TEXT");
            db.execSQL("ALTER TABLE accounts ADD COLUMN campus_sync TEXT NOT NULL DEFAULT ''");
            db.execSQL("CREATE UNIQUE INDEX accounts_campus_key ON accounts(campus_key)");
        }
        if (oldVersion < 7) {
            db.execSQL("""
                    UPDATE entries SET category='food'
                    WHERE source=? AND direction=-1 AND category='other_expense' AND revision=0
                    """, new Object[]{CampusSyncProvider.SOURCE});
        }
        if (oldVersion < 8 && newVersion >= 8) {
            db.execSQL("ALTER TABLE accounts ADD COLUMN include_total INTEGER NOT NULL DEFAULT 1 CHECK(include_total IN (0,1))");
            db.execSQL("ALTER TABLE accounts ADD COLUMN plugin_id TEXT");
            db.execSQL("CREATE UNIQUE INDEX accounts_plugin_id ON accounts(plugin_id)");
            db.execSQL("ALTER TABLE accounts ADD COLUMN plugin_latest INTEGER");
            db.execSQL("ALTER TABLE accounts ADD COLUMN plugin_settled INTEGER");
            db.execSQL("ALTER TABLE accounts ADD COLUMN plugin_slot TEXT NOT NULL DEFAULT ''");
        }
        if (oldVersion < 9) addColumn(db, "entries", "node_dump", "TEXT NOT NULL DEFAULT ''");
        if (oldVersion < 10) {
            removeSupersededDrafts(db);
            postPaymentDrafts(db);
        }
        if (oldVersion < 11) addColumn(db, "entries", "transfer_to", "INTEGER REFERENCES accounts(id)");
        if (oldVersion < 12) removeSupersededResultPages(db);
        if (oldVersion < 13 && newVersion >= 13) detachRefunds(db);
    }

    // 保留旧备份的列结构和退款指纹，不改变余额、账户或确认状态。
    static void detachRefunds(SQLiteDatabase db) {
        db.execSQL("UPDATE entries SET category=?, refund_of=NULL WHERE refund_of IS NOT NULL AND direction=1",
                new Object[]{Categories.REFUND});
    }

    /** 老备份恢复或重复升级时列可能已经在了，迁移只补缺的那一列。 */
    private void addColumn(SQLiteDatabase db, String table, String column, String type) {
        try (Cursor c = db.rawQuery("PRAGMA table_info(" + table + ")", null)) {
            while (c.moveToNext()) {
                if (column.equals(c.getString(1))) return;
            }
        }
        db.execSQL("ALTER TABLE " + table + " ADD COLUMN " + column + " " + type);
    }

    /**
     * 早期版本把同一笔支付识别成两条：弹窗留下的待确认账单，加上完整账单的正常记录。
     * 升级时移除这些已被正常记录覆盖的待确认，避免用户重复确认。
     */
    private void removeSupersededDrafts(SQLiteDatabase db) {
        var ids = new ArrayList<Long>();
        try (Cursor rows = db.rawQuery("""
                SELECT d.id FROM entries d JOIN entries p
                ON p.state=1 AND p.source=d.source AND p.cents=d.cents AND p.direction=d.direction
                AND (p.merchant=d.merchant OR p.merchant='' OR d.merchant='')
                AND abs(p.created-d.created) <= 1800000
                WHERE d.state=0
                """, null)) {
            while (rows.moveToNext()) ids.add(rows.getLong(0));
        }
        for (long id : ids) {
            db.execSQL("UPDATE entries SET state=2 WHERE id=?", new Object[]{id});
        }
    }

    /**
     * 支付宝付款结果页顶部的金额可能只是原订单金额，扣掉优惠后的实付要等账单详情。
     * 早期版本把这类结果页按原价入账，详情页到达后又多出一笔正确记录。
     * 升级时移除已被同一商家、同方向、付款当时采集且带实付金额的详情覆盖的结果页记录。
     */
    private void removeSupersededResultPages(SQLiteDatabase db) {
        var zone = java.time.ZoneId.systemDefault();
        var details = new ArrayList<Entry>();
        try (Cursor rows = db.query("entries", COLUMNS,
                "state=? AND direction=-1 AND source=? AND trade_time<>'' AND payment<>''",
                new String[]{String.valueOf(POSTED), Bill.ALIPAY}, null, null, null)) {
            while (rows.moveToNext()) details.add(read(rows));
        }
        if (details.isEmpty()) return;
        var remove = new ArrayList<Long>();
        try (Cursor rows = db.query("entries", COLUMNS,
                "state=? AND direction=-1 AND source=? AND trade_time=''",
                new String[]{String.valueOf(POSTED), Bill.ALIPAY}, null, null, null)) {
            while (rows.moveToNext()) {
                Entry resultPage = read(rows);
                for (Entry detail : details) {
                    if (!sameMerchant(resultPage.merchant(), detail.merchant())) continue;
                    long paid = LedgerStatistics.ledgerTime(detail.tradeTime(), detail.created(), zone)
                            .atZone(zone).toInstant().toEpochMilli();
                    // 结果页在付款当时采集，和详情页的支付时间应当几乎一致。
                    if (Math.abs(paid - resultPage.created()) > MERGE_TIGHT) continue;
                    if (!discountedSameAmount(resultPage.cents(), detail.cents())) continue;
                    remove.add(resultPage.id());
                    break;
                }
            }
        }
        for (long id : remove) {
            db.execSQL("UPDATE entries SET state=?, fingerprint=NULL WHERE id=?", new Object[]{REMOVED, id});
        }
    }

    /** 支付宝付款结果页没有交易单号与支付时间，规则放宽后把已带付款方式的草稿直接入账。 */
    private void postPaymentDrafts(SQLiteDatabase db) {
        db.execSQL("UPDATE entries SET state=1, node_dump='', revision=revision+1"
                + " WHERE state=0 AND source=? AND payment<>'' AND refund_of IS NULL",
                new Object[]{Bill.ALIPAY});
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

    /** 支付宝账单详情不再要求交易单号，升级时把本来会直接入账的草稿入账。 */
    private void postCompleteDrafts(SQLiteDatabase db) {
        var posting = new ArrayList<Long>();
        try (Cursor rows = db.query("entries",
                new String[]{"id", "cents", "direction", "merchant", "payment", "trade_time"},
                "state=0 AND source=? AND trade_time<>'' AND payment<>''",
                new String[]{Bill.ALIPAY}, null, null, null)) {
            while (rows.moveToNext()) {
                var bill = new Bill(Bill.ALIPAY, "", rows.getLong(1), rows.getInt(2), rows.getString(3),
                        rows.getString(4), "", rows.getString(5), false);
                if (bill.shouldPost()) posting.add(rows.getLong(0));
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
                 String method, String bank, int state, long account, int revision, long transferTo) {
        boolean refund() { return Categories.REFUND.equals(category); }
        boolean fixedCategory() { return refund() || Categories.TRANSFER_EXPENSE.equals(category); }

        /** 自己的账户互转：account 是转出账户，transferTo 是转入账户。 */
        boolean transfer() { return Categories.transfer(category); }
    }
    record Account(long id, String name, long opening, long balance, String matchPayment, boolean includeTotal, boolean pluginBalance) {
        Account(long id, String name, long opening, long balance, String matchPayment) {
            this(id, name, opening, balance, matchPayment, true, false);
        }
    }

    static final int DRAFT = 0, POSTED = 1, REMOVED = 2;
    /** 明细筛选里只看账户互转，既不在收入也不在支出里。 */
    static final int TRANSFER_FILTER = 2;
    private static final String[] COLUMNS = {"id", "source", "merchant", "payment", "tail",
            "trade_time", "cents", "direction", "created", "category", "method", "bank", "state",
            "account", "revision", "transfer_to"};

    /**
     * 自动采集落账。dump 是识别时的无障碍节点快照，只要识别成功就随记录保存，
     * 正式入账的账单也能事后回看当时的页面，核对金额、优惠和付款方式是否漏读。
     */
    long addCaptured(Bill bill, String dump) {
        boolean manageAccounts = accountManagementEnabled();
        var now = java.time.Instant.now();
        var zone = java.time.ZoneId.systemDefault();
        boolean transfer = bill.transfer();
        long from = manageAccounts ? captureAccount(bill.payment(), bill.merchant(), bill.direction()) : 0;
        long to = manageAccounts && transfer ? matchingAccount(getReadableDatabase(), bill.transferTo()) : 0;
        boolean resolved = !manageAccounts || from != 0 && (!transfer || to != 0);
        // 账户管理开启时，收入没落到账户就留待确认，免得收款进了账却没有账户；
        // 转账要两边账户都明确才入账；支出沿用原规则：付款方式未知又没有按商家记住账户的
        // 微信弹窗先留待确认，这样账户余额不会凭空少一笔；其余识别结果直接入账。
        boolean post = bill.shouldPost(!resolved) && (resolved || bill.direction() < 0 && !transfer);
        // 转账靠提现单号判重，按商家金额合并会让同额的两次互转混成一笔。
        long merged = transfer ? 0 : mergeCapture(bill, post, manageAccounts, dump);
        if (merged != 0) {
            pruneNodeDumps();
            return merged;
        }
        long id = add(bill, post, "", from, manageAccounts, bill.fingerprint(now, zone), to);
        if (id > 0 && bill.feeCents() > 0) {
            // 提现手续费从转出账户单独扣走，独立成一笔支出，账户不明时同样进待确认。
            var fee = new Bill(bill.source(), "", bill.feeCents(), -1, "提现服务费", bill.payment(),
                    "", bill.tradeTime(), false);
            long feeAccount = manageAccounts
                    ? from != 0 ? from : captureAccount(fee.payment(), fee.merchant(), -1) : 0;
            add(fee, !manageAccounts || feeAccount != 0, "", feeAccount, false, bill.feeFingerprint());
        }
        if (id > 0 && dump != null && !dump.isBlank()) {
            getWritableDatabase().execSQL("UPDATE entries SET node_dump=? WHERE id=?",
                    new Object[]{dump, id});
            pruneNodeDumps();
        }
        return id;
    }

    /** 页面快照只留最近若干笔，够回看最近的解析结果，又不会把数据库撑大。 */
    private static final int KEEP_NODE_DUMPS = 50;

    private void pruneNodeDumps() {
        getWritableDatabase().execSQL("UPDATE entries SET node_dump='' WHERE node_dump<>'' AND id NOT IN ("
                + "SELECT id FROM entries WHERE node_dump<>'' ORDER BY id DESC LIMIT " + KEEP_NODE_DUMPS + ")");
    }

    /** 采集账单的账户归属：支付方式唯一匹配，其次按商家记住的账户。 */
    private long captureAccount(String payment, String merchant, int direction) {
        SQLiteDatabase db = getReadableDatabase();
        return payment.isBlank() ? merchantAccount(db, merchant, direction) : matchingAccount(db, payment);
    }

    /** 两次识别都带支付时间时，交易时间必须几乎一致；只有一方带时间时放宽到弹窗到账单页的间隔。 */
    private static final long MERGE_WINDOW = 30 * 60_000L;
    private static final long MERGE_TIGHT = 3 * 60_000L;
    /** 待确认草稿可能过上一天才被点开账单详情，比对方是正常记录时宽松得多。 */
    private static final long MERGE_DRAFT_WINDOW = 24 * 60 * 60_000L;

    /**
     * 两次识别的时间差是否足以认定同一笔：都是正常记录时收紧；
     * 没有支付时间的待确认草稿最宽松，其余只有一方带时间时取中间值。
     */
    static boolean sameTransactionTime(long left, boolean leftTimed, long right, boolean rightTimed,
                                       boolean draft) {
        long window = draft && !leftTimed ? MERGE_DRAFT_WINDOW
                : leftTimed && rightTimed ? MERGE_TIGHT : MERGE_WINDOW;
        return Math.abs(left - right) <= window;
    }

    /**
     * 同一笔支付常被识别两次：先是支付成功弹窗（微信只有商家与金额，支付宝只有金额与付款方式），
     * 之后是完整账单页。命中同来源、同金额、同方向、时间相近的既有记录时不再新增记录，
     * 而是把更完整的信息补进原记录，让前一条待确认账单直接变成正常账单。
     *
     * @return 0 表示没有可合并的记录，-1 表示已有更完整的记录（本次识别视为重复），
     *         正数为被补全的记录 ID
     */
    private long mergeCapture(Bill bill, boolean post, boolean manageAccounts, String dump) {
        if (!bill.fixedCategory().isEmpty()) return 0;
        var zone = java.time.ZoneId.systemDefault();
        long observed = System.currentTimeMillis();
        long billTime = LedgerStatistics.ledgerTime(bill.tradeTime(), observed, zone)
                .atZone(zone).toInstant().toEpochMilli();
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            Entry entry = sameTransaction(db, bill, billTime, zone);
            if (entry == null) {
                db.setTransactionSuccessful();
                return 0;
            }
            boolean richer = (entry.payment().isBlank() && !bill.payment().isBlank())
                    || (entry.tradeTime().isBlank() && !bill.tradeTime().isBlank())
                    || (entry.merchant().isBlank() && !bill.merchant().isBlank())
                    || (entry.state() == DRAFT && post);
            if (entry.state() == POSTED) {
                // 正常记录已经在了，同额同时间同商家的残留待确认一并去掉，
                // 免得上一条弹窗账单一直留在待确认里。
                removeDraftDuplicates(db, bill, billTime, zone, entry.id());
            }
            if (!richer) {
                // 这次识别并没有带来新信息：已有记录更完整时按重复处理，否则交给指纹判重，
                // 免得同一商家同一金额的两笔真实付款被合成一笔。
                boolean weaker = (!entry.payment().isBlank() && bill.payment().isBlank())
                        || (!entry.tradeTime().isBlank() && bill.tradeTime().isBlank())
                        || (entry.state() == POSTED && !post);
                db.setTransactionSuccessful();
                return weaker ? -1 : 0;
            }
            var patch = new ContentValues();
            if (entry.payment().isBlank() && !bill.payment().isBlank()) {
                patch.put("payment", bill.payment());
                patch.put("tail", bill.lastFour());
            }
            if (entry.tradeTime().isBlank() && !bill.tradeTime().isBlank()) {
                patch.put("trade_time", bill.tradeTime());
            }
            if (entry.cents() != bill.cents()) {
                // 结果页给的是未扣优惠的原订单金额，以账单详情的实付为准。
                patch.put("cents", bill.cents());
            }
            if (entry.merchant().isBlank() && !bill.merchant().isBlank()) {
                patch.put("merchant", bill.merchant());
            }
            if (entry.category().equals(Categories.fallback(bill.direction()))) {
                String learned = category(db, bill.merchant(), bill.direction());
                if (!learned.isEmpty()) patch.put("category", learned);
            }
            if (manageAccounts && entry.account() == 0) {
                long owner = bill.payment().isBlank()
                        ? merchantAccount(db, bill.merchant(), bill.direction())
                        : matchingAccount(db, bill.payment());
                if (owner != 0) patch.put("account", owner);
            }
            if (entry.state() == DRAFT && post) {
                patch.put("state", POSTED);
            }
            // 补齐时留下更完整的那一页，之后回看就能确认优惠与付款方式有没有读漏。
            if (dump != null && !dump.isBlank()) patch.put("node_dump", dump);
            // 有单号或支付时间才值得改成更精确的指纹，否则保留原来的采集时段指纹。
            if (!bill.order().isEmpty() || !bill.tradeTime().isBlank()) {
                String fingerprint = bill.fingerprint();
                long owner = fingerprintOwner(db, fingerprint, entry.id());
                if (owner != 0) {
                    // 这笔交易已经有更完整的记录，当前这条是弹窗留下的重复账单。
                    db.execSQL("UPDATE entries SET state=?, fingerprint=NULL WHERE id=?",
                            new Object[]{REMOVED, entry.id()});
                    db.setTransactionSuccessful();
                    return owner;
                }
                patch.put("fingerprint", fingerprint);
            }
            patch.put("revision", entry.revision() + 1);
            db.update("entries", patch, "id=? AND state<>2", new String[]{String.valueOf(entry.id())});
            db.setTransactionSuccessful();
            return entry.id();
        } finally {
            db.endTransaction();
        }
    }

    private Entry sameTransaction(SQLiteDatabase db, Bill bill, long billTime, java.time.ZoneId zone) {
        var matches = sameTransactions(db, bill, billTime, zone);
        return matches.isEmpty() ? null : matches.get(0);
    }

    /** 同来源、同金额、同方向、同商家且时间相近的记录，正常账单排在待确认草稿前面。 */
    private ArrayList<Entry> sameTransactions(SQLiteDatabase db, Bill bill, long billTime,
                                              java.time.ZoneId zone) {
        var matches = new ArrayList<Entry>();
        collectTransactions(db, bill, billTime, zone, POSTED, MERGE_WINDOW, matches);
        collectTransactions(db, bill, billTime, zone, DRAFT, MERGE_DRAFT_WINDOW, matches);
        // 支付宝付款结果页只有原订单金额，扣掉优惠的实付在账单详情里：金额差一笔优惠也认作同一笔。
        if (matches.isEmpty() && bill.direction() < 0 && !bill.tradeTime().isBlank()) {
            collectResultPages(db, bill, billTime, POSTED, matches);
            collectResultPages(db, bill, billTime, DRAFT, matches);
        }
        return matches;
    }

    /**
     * 付款结果页不提供支付时间，采集时间就是付款当时，用它和详情页的支付时间对齐。
     * 金额只允许差一笔优惠，免得把同一商家先后两笔真实付款合成一笔。
     */
    private void collectResultPages(SQLiteDatabase db, Bill bill, long billTime, int state,
                                    ArrayList<Entry> matches) {
        try (Cursor c = db.query("entries", COLUMNS,
                "state=? AND source=? AND direction=? AND cents<>? AND trade_time='' AND created BETWEEN ? AND ?",
                new String[]{String.valueOf(state), bill.source(), String.valueOf(bill.direction()),
                        String.valueOf(bill.cents()),
                        String.valueOf(billTime - MERGE_TIGHT), String.valueOf(billTime + MERGE_TIGHT)},
                null, null, "id DESC", "40")) {
            while (c.moveToNext()) {
                Entry entry = read(c);
                if (entry.fixedCategory() || !sameMerchant(entry.merchant(), bill.merchant())) continue;
                if (!discountedSameAmount(entry.cents(), bill.cents())) continue;
                matches.add(entry);
            }
        }
    }

    /** 结果页的原订单金额与详情页的实付差一笔优惠，差额不超过较大金额的两成时仍算同一笔。 */
    static boolean discountedSameAmount(long left, long right) {
        if (left == right) return true;
        return Math.abs(left - right) * 5 <= Math.max(left, right);
    }

    private void collectTransactions(SQLiteDatabase db, Bill bill, long billTime, java.time.ZoneId zone,
                                     int state, long window, ArrayList<Entry> matches) {
        long since = Math.min(billTime, System.currentTimeMillis()) - window;
        try (Cursor c = db.query("entries", COLUMNS,
                "state=? AND source=? AND cents=? AND direction=? AND created>=?",
                new String[]{String.valueOf(state), bill.source(), String.valueOf(bill.cents()),
                        String.valueOf(bill.direction()), String.valueOf(since)},
                null, null, "id DESC", "40")) {
            while (c.moveToNext()) {
                Entry entry = read(c);
                if (entry.fixedCategory() || !sameMerchant(entry.merchant(), bill.merchant())) continue;
                long entryTime = LedgerStatistics.ledgerTime(entry.tradeTime(), entry.created(), zone)
                        .atZone(zone).toInstant().toEpochMilli();
                if (sameTransactionTime(entryTime, !entry.tradeTime().isBlank(), billTime,
                        !bill.tradeTime().isBlank(), state == DRAFT)) matches.add(entry);
            }
        }
    }

    private void removeDraftDuplicates(SQLiteDatabase db, Bill bill, long billTime,
                                       java.time.ZoneId zone, long keep) {
        for (Entry draft : sameTransactions(db, bill, billTime, zone)) {
            if (draft.id() == keep || draft.state() != DRAFT) continue;
            db.execSQL("UPDATE entries SET state=?, fingerprint=NULL WHERE id=?",
                    new Object[]{REMOVED, draft.id()});
        }
    }

    /** 弹窗与账单页的商家写法基本一致，任一为空时也认作同一笔。 */
    static boolean sameMerchant(String left, String right) {
        if (left.isBlank() || right.isBlank()) return true;
        if (left.equals(right)) return true;
        String shorter = left.length() <= right.length() ? left : right;
        String longer = left.length() <= right.length() ? right : left;
        return shorter.length() >= 3 && longer.contains(shorter);
    }

    private long fingerprintOwner(SQLiteDatabase db, String fingerprint, long id) {
        try (Cursor c = db.query("entries", new String[]{"id"},
                "state<>2 AND fingerprint=? AND id<>?", new String[]{fingerprint, String.valueOf(id)},
                null, null, null)) {
            return c.moveToFirst() ? c.getLong(0) : 0;
        }
    }

    private String category(SQLiteDatabase db, String merchant, int direction) {
        try (Cursor rows = db.query("rules", new String[]{"category"}, "merchant=? AND direction=?",
                new String[]{merchant, String.valueOf(direction)}, null, null, null)) {
            return rows.moveToFirst() ? rows.getString(0) : "";
        }
    }

    String nodeDump(long id) {
        try (Cursor c = getReadableDatabase().query("entries", new String[]{"node_dump"}, "id=?",
                new String[]{String.valueOf(id)}, null, null, null)) {
            return c.moveToFirst() && c.getString(0) != null ? c.getString(0) : "";
        }
    }

    long add(Bill bill, boolean post) {
        return add(bill, post, "");
    }

    /** category 非空时优先于按商家学到的分类，通知规则用自己的分类。 */
    long add(Bill bill, boolean post, String category) {
        return add(bill, post, category, 0, accountManagementEnabled());
    }

    private long add(Bill bill, boolean post, String category, long account, boolean matchAccount) {
        return add(bill, post, category, account, matchAccount, bill.fingerprint());
    }

    /** fingerprint 由调用方给出：没有单号与支付时间的弹窗账单要带上采集时段，避免被永久判重。 */
    private long add(Bill bill, boolean post, String category, long account, boolean matchAccount,
                     String fingerprint) {
        return add(bill, post, category, account, matchAccount, fingerprint, 0);
    }

    /** transferTo 是转账的转入账户，非转账为 0。 */
    private long add(Bill bill, boolean post, String category, long account, boolean matchAccount,
                     String fingerprint, long transferTo) {
        ContentValues values = new ContentValues();
        if (!bill.source().isEmpty()) values.put("fingerprint", fingerprint);
        values.put("source", bill.source());
        values.put("merchant", bill.merchant());
        values.put("payment", bill.payment());
        values.put("tail", bill.lastFour());
        values.put("trade_time", bill.tradeTime());
        values.put("cents", bill.cents());
        values.put("direction", bill.direction());
        values.put("created", System.currentTimeMillis());
        values.put("state", post ? POSTED : DRAFT);
        if (transferTo > 0) values.put("transfer_to", transferTo);
        // 转入账户还没建好时先留着页面上的银行名，明细里仍然能看出钱去了哪里。
        if (bill.transfer() && !bill.transferTo().isEmpty()) values.put("bank", bill.transferTo());
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            if (!bill.fixedCategory().isEmpty()) {
                values.put("category", bill.fixedCategory());
            } else if (!category.isEmpty()) {
                values.put("category", category);
            } else if (bill.transfer()) {
                values.put("category", Categories.TRANSFER);
            } else {
                String learned = category(db, bill.merchant(), bill.direction());
                if (!learned.isEmpty()) values.put("category", learned);
            }
            if (account != 0) {
                values.put("account", account);
            } else if (matchAccount) {
                long match = bill.payment().isEmpty() ? merchantAccount(db, bill.merchant(), bill.direction())
                        : matchingAccount(db, bill.payment());
                if (match != 0) values.put("account", match);
            }
            if (account == 0 && values.containsKey("fingerprint")) {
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

    /** 手动转账：转出与转入都由用户选定，直接入账。 */
    long addManualTransfer(Bill bill, long from, long to) {
        if (from == 0 || to == 0 || from == to) return -1;
        return add(bill, true, Categories.TRANSFER, from, false, bill.fingerprint(), to);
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
    Notify addFromNotify(Bill bill, long ruleAccount, String category) {
        SQLiteDatabase db = getWritableDatabase();
        synchronized (this) {
            db.beginTransaction();
            try {
                boolean manageAccounts = accountManagementEnabled();
                long account = !manageAccounts ? 0 : ruleAccount != 0 ? ruleAccount
                        : merchantAccount(db, bill.merchant(), bill.direction());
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
                        if (manageAccounts && existing.account() == 0) {
                            long owner = account != 0 ? account : matchingAccount(db, bill.payment());
                            if (owner != 0) patch.put("account", owner);
                        }
                        String fallback = Categories.fallback(bill.direction());
                        if (existing.category().equals(fallback) && !category.equals(fallback)) {
                            patch.put("category", category);
                            if (!bill.merchant().isBlank() && !bill.merchant().equals(existing.merchant())) {
                                patch.put("merchant", bill.merchant());
                            }
                        }
                        if (existing.state() == DRAFT && !existing.refund()
                                && (!manageAccounts || patch.containsKey("account"))) {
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
                long id = add(bill, !manageAccounts || account != 0, category, 0, manageAccounts);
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
                c.getString(10), c.getString(11), c.getInt(12), c.getLong(13), c.getInt(14),
                c.isNull(15) ? 0 : c.getLong(15));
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
        if (direction == 1) match += " AND direction=1 AND category<>'" + Categories.TRANSFER + "'";
        if (direction < 0) match += " AND direction=-1 AND category<>'" + Categories.TRANSFER + "'";
        // 转账用单独的筛选项：它是自己的两个账户之间移动，既不算收入也不算支出。
        if (direction == TRANSFER_FILTER) match += " AND category='" + Categories.TRANSFER + "'";
        String[] args;
        if (account == 0) {
            match += " AND category<>'" + Categories.BALANCE_ONLY + "'";
            args = new String[]{String.valueOf(state), search};
        } else {
            match += " AND (account=? OR transfer_to=?)";
            args = new String[]{String.valueOf(state), search, String.valueOf(account), String.valueOf(account)};
        }
        String sqlLimit = state == POSTED || limit < 0 ? null : String.valueOf(limit);
        try (Cursor c = getReadableDatabase().query("entries", COLUMNS, match, args, null, null, "id DESC", sqlLimit)) {
            while (c.moveToNext()) result.add(read(c));
        }
        if (state == POSTED) {
            var zone = java.time.ZoneId.systemDefault();
            var times = new java.util.HashMap<Long, java.time.LocalDateTime>();
            for (Entry entry : result) {
                times.put(entry.id(), LedgerStatistics.ledgerTime(entry.tradeTime(), entry.created(), zone));
            }
            // Stable sorting keeps the newest ID first when two transactions share a timestamp.
            result.sort(java.util.Comparator.comparing((Entry entry) -> times.get(entry.id())).reversed());
            if (limit >= 0 && result.size() > limit) result.subList(limit, result.size()).clear();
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
            boolean saved = db.update("entries", values, "id=? AND revision=? AND state<>2",
                    new String[]{String.valueOf(entry.id()), String.valueOf(entry.revision())}) == 1;
            if (saved && remember && !entry.transfer() && !merchant.isBlank()
                    && !category.equals(Categories.UNKNOWN)) {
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

    /**
     * 转账编辑：说明、金额、转出与转入账户一起改。账户管理开启时两个账户都必须明确，
     * 否则余额会只动一边；确认转账时把它同一页面的手续费账单一起入账并归到转出账户。
     */
    boolean saveTransfer(Entry entry, String merchant, long cents, long from, long to) {
        if (!entry.transfer() || cents <= 0) return false;
        boolean manageAccounts = accountManagementEnabled();
        if (manageAccounts && (from == 0 || to == 0 || from == to)) return false;
        ContentValues values = new ContentValues();
        values.put("merchant", merchant);
        values.put("cents", cents);
        if (from == 0) values.putNull("account"); else values.put("account", from);
        if (to == 0) values.putNull("transfer_to"); else values.put("transfer_to", to);
        values.put("state", POSTED);
        values.put("node_dump", "");
        values.put("revision", entry.revision() + 1);
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            boolean saved = db.update("entries", values, "id=? AND revision=? AND state<>2",
                    new String[]{String.valueOf(entry.id()), String.valueOf(entry.revision())}) == 1;
            if (saved && !entry.tradeTime().isBlank()) {
                var fee = new ContentValues();
                fee.put("state", POSTED);
                fee.put("node_dump", "");
                fee.put("revision", entry.revision() + 1);
                if (from == 0) fee.putNull("account"); else fee.put("account", from);
                db.update("entries", fee, "state=? AND source=? AND trade_time=? AND merchant=?",
                        new String[]{String.valueOf(DRAFT), entry.source(), entry.tradeTime(), "提现服务费"});
            }
            db.setTransactionSuccessful();
            return saved;
        } finally {
            db.endTransaction();
        }
    }

    boolean postDrafts(java.util.List<Long> ids, long account) {
        if (ids.isEmpty() || account < 0 || (account == 0 && accountManagementEnabled())) return false;
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            if (account != 0) {
                try (Cursor match = db.query("accounts", new String[]{"id"}, "id=?",
                        new String[]{String.valueOf(account)}, null, null, null)) {
                    if (!match.moveToFirst()) return false;
                }
            }
            var drafts = new ArrayList<Entry>();
            for (long id : ids) {
                Entry draft = entry(id);
                if (draft == null || draft.state() != DRAFT) return false;
                // 转账要在编辑页里同时指定转出与转入账户，统一入账无法替它选两个账户。
                if (draft.transfer() && draft.transferTo() == 0) return false;
                drafts.add(draft);
            }
            for (Entry draft : drafts) {
                if (!save(draft, draft.merchant(), draft.payment(), draft.cents(),
                        draft.category(), account == 0 ? draft.account() : account, false)) return false;
            }
            db.setTransactionSuccessful();
            return true;
        } finally {
            db.endTransaction();
        }
    }

    void remove(long id) {
        getWritableDatabase().execSQL("UPDATE entries SET state=? WHERE id=?", new Object[]{REMOVED, id});
    }

    List<Account> accounts() {
        List<Account> result = new ArrayList<>();
        // 转账在转出账户扣一次、在转入账户加一次，单条记录同时属于两个账户。
        try (Cursor c = getReadableDatabase().rawQuery("""
                SELECT a.id,a.name,a.opening,COALESCE(a.plugin_latest,a.opening+COALESCE(SUM(
                       CASE WHEN e.account=a.id THEN e.cents*e.direction
                            WHEN e.transfer_to=a.id THEN e.cents ELSE 0 END),0)),
                       a.match_payment,a.include_total,a.plugin_latest IS NOT NULL
                FROM accounts a LEFT JOIN entries e ON (e.account=a.id OR e.transfer_to=a.id) AND e.state=1
                GROUP BY a.id ORDER BY a.id
                """, null)) {
            while (c.moveToNext()) result.add(new Account(c.getLong(0), c.getString(1),
                    c.getLong(2), c.getLong(3), c.getString(4), c.getInt(5) != 0, c.getInt(6) != 0));
        }
        return result;
    }

    record CampusRow(Bill bill, String category) {}

    /** 转入这个账户、还在待确认的转账合计。 */
    private long pendingTransfers(SQLiteDatabase db, long account) {
        try (Cursor c = db.rawQuery("SELECT COALESCE(SUM(cents),0) FROM entries WHERE state=? AND transfer_to=?",
                new String[]{String.valueOf(DRAFT), String.valueOf(account)})) {
            return c.moveToFirst() ? c.getLong(0) : 0;
        }
    }

    String campusMonth(String key) {
        try (Cursor row = getReadableDatabase().rawQuery(
                "SELECT campus_sync FROM accounts WHERE campus_key=?", new String[]{key})) {
            return row.moveToFirst() ? row.getString(0) : "";
        }
    }

    synchronized int importCampus(String key, String month, long balance, List<CampusRow> rows) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            long account = 0;
            try (Cursor row = db.rawQuery("SELECT id, campus_sync FROM accounts WHERE campus_key=?",
                    new String[]{key})) {
                if (row.moveToFirst()) {
                    account = row.getLong(0);
                    if (row.getString(1).compareTo(month) > 0) throw new IllegalArgumentException("Old campus snapshot");
                }
            }
            boolean newAccount = account == 0;
            if (newAccount) {
                String name = "一卡通";
                for (int suffix = 2; ; suffix++) {
                    try (Cursor row = db.rawQuery("SELECT 1 FROM accounts WHERE name=?", new String[]{name})) {
                        if (!row.moveToFirst()) break;
                    }
                    name = "一卡通 " + suffix;
                }
                ContentValues wallet = new ContentValues();
                wallet.put("name", name);
                wallet.put("opening", 0);
                wallet.put("campus_key", key);
                account = db.insertOrThrow("accounts", null, wallet);
            }
            int imported = 0;
            long net = 0;
            for (CampusRow row : rows) {
                Bill bill = row.bill();
                if (Categories.transfer(row.category())) {
                    // 圈存：转入就是这张一卡通，转出账户不知道，先进待确认由用户补。
                    var transfer = new Bill(bill.source(), bill.order(), bill.cents(), -1, bill.merchant(),
                            "", "", bill.tradeTime(), false);
                    if (add(transfer, false, Categories.TRANSFER, 0, false, transfer.fingerprint(), account) > 0) {
                        imported++;
                    }
                    continue;
                }
                if (add(bill, true, row.category(), account, false) > 0) {
                    imported++;
                    net = Math.addExact(net, bill.cents() * bill.direction());
                }
            }
            // 还没确认的圈存已经体现在同步余额里，对账前先扣掉，确认转账后余额正好补上。
            long pending = pendingTransfers(db, account);
            ContentValues changes = new ContentValues();
            changes.put("campus_sync", month);
            if (newAccount) {
                long opening = Math.subtractExact(Math.subtractExact(balance, net), pending);
                if (Math.abs(opening) > CampusSyncProvider.MAX_CENTS) {
                    throw new IllegalArgumentException("Campus opening balance out of range");
                }
                changes.put("opening", opening);
            } else if (!adjustBalance(account, Math.subtractExact(balance, pending), false)) {
                throw new IllegalArgumentException("Campus balance out of range");
            }
            db.update("accounts", changes, "id=?", new String[]{String.valueOf(account)});
            db.setTransactionSuccessful();
            return imported;
        } finally {
            db.endTransaction();
        }
    }

    synchronized int ingestPlugin(String key, String name, Long balance, String slot, String observed,
                                  List<CampusRow> rows) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            long account = 0;
            Long previous = null;
            String previousSlot = "";
            try (Cursor c = db.rawQuery("SELECT id, plugin_settled, plugin_slot FROM accounts WHERE plugin_id=?",
                    new String[]{key})) {
                if (c.moveToFirst()) {
                    account = c.getLong(0);
                    if (!c.isNull(1)) previous = c.getLong(1);
                    previousSlot = c.getString(2);
                }
            }
            if (account == 0) {
                String candidate = name;
                for (int n = 2; ; n++) {
                    try (Cursor c = db.rawQuery("SELECT 1 FROM accounts WHERE name=?", new String[]{candidate})) {
                        if (!c.moveToFirst()) break;
                    }
                    candidate = name + " " + n;
                }
                var wallet = new ContentValues();
                wallet.put("name", candidate);
                wallet.put("opening", 0);
                wallet.put("include_total", 0);
                wallet.put("plugin_id", key);
                account = db.insertOrThrow("accounts", null, wallet);
            }
            int imported = 0;
            for (CampusRow row : rows) {
                if (add(row.bill(), true, row.category(), account, false) > 0) imported++;
            }
            var changes = new ContentValues();
            if (balance != null) changes.put("plugin_latest", balance);
            if (balance != null && !slot.isEmpty() && slot.compareTo(previousSlot) > 0) {
                if (previous != null && previous > balance) {
                    long charge = previous - balance;
                    var bill = new Bill("plugin:" + key, "settle:" + slot, charge, -1,
                            name + " 余额减少（估算）", "", "", observed, false);
                    if (add(bill, true, "other_expense", account, false) > 0) imported++;
                }
                changes.put("plugin_settled", balance);
                changes.put("plugin_slot", slot);
            }
            if (changes.size() > 0) db.update("accounts", changes, "id=?", new String[]{String.valueOf(account)});
            db.setTransactionSuccessful();
            return imported;
        } finally {
            db.endTransaction();
        }
    }

    synchronized void resetPluginBaseline(String key) {
        getWritableDatabase().execSQL("""
                UPDATE accounts SET plugin_settled=NULL, plugin_slot=''
                WHERE plugin_id=?
                """, new Object[]{key});
    }

    String pluginSlot(String key) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT plugin_slot FROM accounts WHERE plugin_id=?",
                new String[]{key})) {
            return c.moveToFirst() ? c.getString(0) : "";
        }
    }

    boolean adjustBalance(long account, long target, boolean includeInStatistics) {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            long current;
            try (Cursor c = db.rawQuery("""
                    SELECT a.opening+COALESCE(SUM(CASE WHEN e.account=a.id THEN e.cents*e.direction
                                                      WHEN e.transfer_to=a.id THEN e.cents ELSE 0 END),0)
                    FROM accounts a LEFT JOIN entries e ON (e.account=a.id OR e.transfer_to=a.id) AND e.state=1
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
        return saveAccount(id, name, opening, payment, null);
    }

    boolean saveAccount(long id, String name, long opening, String payment, Boolean includeTotal) {
        ContentValues values = new ContentValues();
        values.put("name", name);
        if (id == 0) values.put("opening", opening);
        if (includeTotal != null) values.put("include_total", includeTotal ? 1 : 0);
        values.put("match_payment", PaymentAliases.save(payment));
        SQLiteDatabase db = getWritableDatabase();
        return id == 0 ? db.insertWithOnConflict("accounts", null, values, SQLiteDatabase.CONFLICT_IGNORE) != -1
                : db.updateWithOnConflict("accounts", values, "id=?", new String[]{String.valueOf(id)},
                SQLiteDatabase.CONFLICT_IGNORE) == 1;
    }
}
