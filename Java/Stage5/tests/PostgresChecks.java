import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** Recreates the physical model in a new disposable schema for each check. */
public final class PostgresChecks {
    private static final String SCHEMA_SQL = read("db/schema.sql");
    private static final String SEED_SQL = read("data/seed.sql");
    private static int passed;

    public static void main(String[] args) throws Exception {
        check("mixed_cart_and_persistent_replay", f -> {
            long first = f.service().purchase(mixed("replay")).id;
            f.purchaseState(490, 1, 2, 2, 1, 1);
            f.sql("UPDATE catalog_offer SET active = false");
            ShopApp.Order repeat = f.service().purchase(new ShopApp.PurchaseRequest(1, "COIN", "replay",
                    List.of(new ShopApp.CartLine(2, 3, 80), new ShopApp.CartLine(1, 1, 270))));
            eq(first, repeat.id);
            eq(510, repeat.total);
            eq(3, repeat.lines.get(1).quantity);
            eq(-510, f.value("SELECT amount FROM ledger"));
            eq(4, f.value("SELECT sum(quantity) FROM inventory_entry"));
            f.purchaseState(490, 1, 2, 2, 1, 1);
        });
        check("key_conflict", f -> {
            f.service().purchase(mixed("a"));
            ShopChecks.rejects("KEY_CONFLICT", () -> f.service().purchase(one("a", 2, 1, 80)));
            f.purchaseState(490, 1, 2, 2, 1, 1);
        });
        check("current_price_recalculated", f -> {
            f.sql("UPDATE catalog_offer SET base_price = 120 WHERE offer_id = 2");
            ShopChecks.rejects("PRICE_CHANGED", () -> f.service().purchase(one("a", 2, 1, 80)));
            f.clean();
        });
        check("age_region_inactive_and_expired", f -> {
            f.sql("UPDATE player SET age = 10 WHERE player_id = 1");
            ShopChecks.rejects("AGE_RESTRICTION", () -> f.service().purchase(one("a", 1, 1, 270)));
            ShopChecks.rejects("UNAVAILABLE_OFFER", () -> f.service().purchase(one("b", 4, 1, 100)));
            ShopChecks.rejects("UNAVAILABLE_OFFER", () -> f.service().purchase(one("c", 5, 1, 100)));
            f.sql("UPDATE catalog_offer SET valid_to = valid_from + interval '1 second' WHERE offer_id = 2");
            ShopChecks.rejects("UNAVAILABLE_OFFER", () -> f.service().purchase(one("d", 2, 1, 80)));
            f.clean();
        });
        check("repeat_consumable_and_reject_repeat_permanent", f -> {
            f.service().purchase(one("a", 1, 1, 270));
            ShopChecks.rejects("ALREADY_OWNED", () -> f.service().purchase(one("b", 1, 1, 270)));
            f.service().purchase(one("c", 2, 1, 80));
            f.service().purchase(one("d", 2, 1, 80));
            f.purchaseState(570, 3, 3, 3, 3, 3);
        });
        check("reject_insufficient_funds", f -> {
            ShopChecks.rejects("INSUFFICIENT_FUNDS", () -> f.service().purchase(one("a", 2, 13, 80)));
            f.clean();
        });
        check("exact_funds", f -> {
            f.sql("UPDATE wallet SET balance = 510 WHERE player_id = 1");
            f.service().purchase(mixed("a"));
            f.purchaseState(0, 1, 2, 2, 1, 1);
        });
        check("concurrent_idempotent_key", f -> {
            List<Long> ids = parallel(() -> f.service().purchase(mixed("same")).id,
                    () -> f.service().purchase(mixed("same")).id);
            eq(ids.get(0), ids.get(1));
            f.purchaseState(490, 1, 2, 2, 1, 1);
        });
        check("concurrent_wallet_spending", f -> {
            List<String> outcomes = parallel(() -> f.outcome(one("a", 2, 8, 80)),
                    () -> f.outcome(one("b", 2, 8, 80)));
            oneSuccess(outcomes, "INSUFFICIENT_FUNDS");
            f.purchaseState(360, 1, 1, 1, 1, 1);
        });
        check("concurrent_permanent_item", f -> {
            List<String> outcomes = parallel(() -> f.outcome(one("a", 1, 1, 270)),
                    () -> f.outcome(one("b", 1, 1, 270)));
            oneSuccess(outcomes, "ALREADY_OWNED");
            f.purchaseState(730, 1, 1, 1, 1, 1);
        });
        check("rollback_after_partial_inventory", f -> {
            f.sql("CREATE FUNCTION fail_second_issue() RETURNS trigger LANGUAGE plpgsql AS $$ "
                    + "BEGIN IF NEW.item_id = 2 THEN RAISE EXCEPTION 'injected'; END IF; RETURN NEW; END $$");
            f.sql("CREATE TRIGGER fail_second BEFORE INSERT ON inventory_entry "
                    + "FOR EACH ROW EXECUTE FUNCTION fail_second_issue()");
            f.storageError("P0001", () -> f.service().purchase(mixed("a")));
            f.clean();
            f.sql("DROP TRIGGER fail_second ON inventory_entry");
            f.service().purchase(mixed("a"));
            f.purchaseState(490, 1, 2, 2, 1, 1);
        });
        check("rollback_on_deferred_commit_failure", f -> {
            f.sql("CREATE FUNCTION omit_audit() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RETURN NULL; END $$");
            f.sql("CREATE TRIGGER omit_audit BEFORE INSERT ON audit_event "
                    + "FOR EACH ROW EXECUTE FUNCTION omit_audit()");
            f.storageError("23514", () -> f.service().purchase(mixed("a")));
            f.clean();
        });
        check("database_rejects_mismatched_offer_item", f -> {
            try (Connection db = f.connect(); Statement sql = db.createStatement()) {
                db.setAutoCommit(false);
                sql.execute(header("bad", 1L));
                f.sqlError("23503", () -> sql.execute(
                        "INSERT INTO order_line (order_id, offer_id, item_id, quantity, base_price, discount_pct, unit_price) "
                                + "SELECT order_id, 1, 2, 1, 300, 10, 270 FROM shop_order"));
                db.rollback();
            }
            f.clean();
        });
        check("database_rejects_mismatched_inventory_quantity", f -> {
            f.sql("CREATE FUNCTION bad_issue() RETURNS trigger LANGUAGE plpgsql AS $$ "
                    + "BEGIN NEW.quantity := NEW.quantity + 1; RETURN NEW; END $$");
            f.sql("CREATE TRIGGER bad_issue BEFORE INSERT ON inventory_entry "
                    + "FOR EACH ROW EXECUTE FUNCTION bad_issue()");
            f.storageError("23503", () -> f.service().purchase(one("a", 2, 1, 80)));
            f.clean();
        });
        check("database_rejects_duplicate_permanent_item", f -> {
            f.service().purchase(one("a", 1, 1, 270));
            try (Connection db = f.connect(); Statement sql = db.createStatement()) {
                db.setAutoCommit(false);
                sql.execute(header("second", 270L));
                sql.execute("INSERT INTO order_line (order_id, offer_id, item_id, quantity, "
                        + "base_price, discount_pct, unit_price) "
                        + "SELECT order_id, 1, 1, 1, 300, 10, 270 FROM shop_order WHERE request_key = 'second'");
                f.sqlError("23505", () -> sql.execute(
                        "INSERT INTO inventory_entry (line_id, order_id, player_id, item_id, item_type, quantity) "
                                + "SELECT line_id, order_id, 1, 1, 'permanent', 1 FROM order_line "
                                + "JOIN shop_order USING (order_id) WHERE request_key = 'second'"));
                db.rollback();
            }
            f.purchaseState(730, 1, 1, 1, 1, 1);
        });
        check("database_rejects_incorrect_total_and_mutation", f -> {
            f.sql("CREATE FUNCTION wrong_total() RETURNS trigger LANGUAGE plpgsql AS $$ "
                    + "BEGIN NEW.total_amount := NEW.total_amount + 1; RETURN NEW; END $$");
            f.sql("CREATE TRIGGER wrong_total BEFORE INSERT ON shop_order "
                    + "FOR EACH ROW EXECUTE FUNCTION wrong_total()");
            f.storageError("23514", () -> f.service().purchase(mixed("a")));
            f.clean();
            f.sql("DROP TRIGGER wrong_total ON shop_order");
            f.service().purchase(mixed("a"));
            f.sqlError("55000", () -> f.sql("UPDATE ledger SET amount = -1"));
            f.sqlError("55000", () -> f.sql("DELETE FROM audit_event"));
            f.sqlError("55000", () -> f.sql("TRUNCATE inventory_entry"));
            f.purchaseState(490, 1, 2, 2, 1, 1);
        });
        check("database_rejects_noncanonical_order_body", f -> {
            f.sql("CREATE FUNCTION wrong_body() RETURNS trigger LANGUAGE plpgsql AS $$ "
                    + "BEGIN NEW.request_body := '{}'::jsonb; RETURN NEW; END $$");
            f.sql("CREATE TRIGGER wrong_body BEFORE INSERT ON shop_order "
                    + "FOR EACH ROW EXECUTE FUNCTION wrong_body()");
            f.storageError("23514", () -> f.service().purchase(mixed("a")));
            f.clean();
        });
        System.out.println("PostgreSQL checks passed: " + passed);
    }

    private static String header(String key, long total) {
        return "INSERT INTO shop_order (request_key, request_body, player_id, currency, total_amount, status) "
                + "VALUES ('" + key + "', '{}', 1, 'COIN', " + total + ", 'completed')";
    }

    private static ShopApp.PurchaseRequest mixed(String key) {
        return ShopApp.request(key);
    }

    private static ShopApp.PurchaseRequest one(String key, long offer, int count, long price) {
        return ShopChecks.one(key, offer, count, price);
    }

    private static void oneSuccess(List<String> outcomes, String error) {
        if (!outcomes.contains("OK") || !outcomes.contains(error)) {
            throw new AssertionError(outcomes.toString());
        }
    }

    private static <T> List<T> parallel(Callable<T> first, Callable<T> second) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CyclicBarrier start = new CyclicBarrier(2);
        try {
            Future<T> a = pool.submit(() -> { start.await(5, TimeUnit.SECONDS); return first.call(); });
            Future<T> b = pool.submit(() -> { start.await(5, TimeUnit.SECONDS); return second.call(); });
            return List.of(a.get(20, TimeUnit.SECONDS), b.get(20, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    private static String read(String path) {
        try {
            return Files.readString(Path.of(path));
        } catch (java.io.IOException failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    private static void eq(long expected, long actual) {
        if (expected != actual) throw new AssertionError("Expected " + expected + ", got " + actual);
    }

    private static void check(String name, Scenario work) throws Exception {
        try (Fixture fixture = new Fixture()) {
            fixture.create();
            work.run(fixture);
        }
        passed++;
        System.out.println("PASS " + name);
    }

    private interface Scenario {
        void run(Fixture fixture) throws Exception;
    }

    private interface SqlAction {
        void run() throws SQLException;
    }

    private static final class Fixture implements AutoCloseable {
        final String schema = "test_stage5_" + UUID.randomUUID().toString().replace("-", "");
        final JdbcPurchaseStore store = JdbcPurchaseStore.fromEnvironment(schema);
        boolean created;

        void create() throws SQLException {
            try (Connection db = store.open(); Statement stmt = db.createStatement()) {
                stmt.execute("CREATE SCHEMA " + schema);
                created = true;
                db.setSchema(schema);
                stmt.execute(SCHEMA_SQL);
                stmt.execute(SEED_SQL);
                System.out.print(passed == 0 ? "Server: " + db.getMetaData().getDatabaseProductVersion()
                        + ", JDBC " + db.getMetaData().getDriverVersion() + System.lineSeparator() : "");
            }
        }

        ShopApp.PurchaseService service() {
            return new ShopApp.PurchaseService(store, new ShopApp.PercentagePricing(), Clock.systemUTC());
        }

        Connection connect() throws SQLException {
            Connection db = store.open();
            try {
                db.setSchema(schema);
                return db;
            } catch (SQLException failure) {
                try { db.close(); } catch (SQLException closeFailure) { failure.addSuppressed(closeFailure); }
                throw failure;
            }
        }

        void sql(String command) throws SQLException {
            try (Connection db = connect(); Statement stmt = db.createStatement()) {
                stmt.execute(command);
            }
        }

        long value(String query) throws SQLException {
            try (Connection db = connect(); Statement stmt = db.createStatement();
                 var cursor = stmt.executeQuery(query)) {
                if (!cursor.next()) throw new AssertionError(query);
                return cursor.getLong(1);
            }
        }

        void purchaseState(long balance, int orders, int lines, int inventory, int ledger, int audit)
                throws SQLException {
            eq(balance, value("SELECT balance FROM wallet WHERE player_id = 1"));
            eq(orders, value("SELECT count(*) FROM shop_order"));
            eq(lines, value("SELECT count(*) FROM order_line"));
            eq(inventory, value("SELECT count(*) FROM inventory_entry"));
            eq(ledger, value("SELECT count(*) FROM ledger"));
            eq(audit, value("SELECT count(*) FROM audit_event"));
            eq(0, value("SELECT count(*) FROM inconsistent_order"));
        }

        void clean() throws SQLException { purchaseState(1000, 0, 0, 0, 0, 0); }

        String outcome(ShopApp.PurchaseRequest request) {
            try {
                service().purchase(request);
                return "OK";
            } catch (ShopApp.PurchaseException failure) {
                return failure.getMessage();
            }
        }

        void storageError(String state, Runnable action) {
            try {
                action.run();
                throw new AssertionError("Expected " + state);
            } catch (JdbcPurchaseStore.StorageException failure) {
                if (!state.equals(failure.sqlState)) throw failure;
            }
        }

        void sqlError(String state, SqlAction action) throws SQLException {
            try {
                action.run();
                throw new AssertionError("Expected " + state);
            } catch (SQLException failure) {
                if (!state.equals(failure.getSQLState())) throw failure;
            }
        }

        @Override public void close() throws SQLException {
            if (!created) return;
            try (Connection db = store.open(); Statement stmt = db.createStatement()) {
                stmt.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }
}
