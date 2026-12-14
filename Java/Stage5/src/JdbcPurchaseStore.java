import java.sql.Array;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/** One connection and one transaction per purchase. */
public final class JdbcPurchaseStore implements ShopApp.PurchaseStore {
    static final String DEFAULT_SCHEMA = "practice_stage5";
    private final String url;
    private final String user;
    private final String password;
    private final String schema;

    JdbcPurchaseStore(String url, String user, String password, String schema) {
        this.url = url;
        this.user = user;
        this.password = password;
        this.schema = schema;
    }

    static JdbcPurchaseStore fromEnvironment(String schema) {
        return new JdbcPurchaseStore(
                setting("SHOP_JDBC_URL", "jdbc:postgresql://localhost:5432/PracticaShop"),
                setting("PGUSER", "mirea"), setting("PGPASSWORD", ""), schema);
    }

    private static String setting(String name, String fallback) {
        return System.getenv().getOrDefault(name, fallback);
    }

    Connection open() throws SQLException {
        return DriverManager.getConnection(url, user, password);
    }

    @Override public <T> T inTransaction(Function<ShopApp.PurchaseTransaction, T> work) {
        try (Connection db = open()) {
            db.setSchema(schema);
            db.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            db.setAutoCommit(false);
            try {
                try (Statement setup = db.createStatement()) {
                    setup.execute("SET LOCAL lock_timeout = '5s'");
                }
                T result = work.apply(new Transaction(db));
                db.commit();
                return result;
            } catch (SQLException | RuntimeException | Error failure) {
                try {
                    db.rollback();
                } catch (SQLException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
                throw failure;
            }
        } catch (SQLException failure) {
            throw new StorageException(failure);
        }
    }

    static final class StorageException extends RuntimeException {
        private static final long serialVersionUID = 1L;
        final String sqlState;

        StorageException(SQLException cause) {
            super(cause);
            sqlState = cause.getSQLState();
        }
    }

    private static final class Transaction implements ShopApp.PurchaseTransaction {
        private final Connection db;

        Transaction(Connection db) {
            this.db = db;
        }

        @Override public ShopApp.Order findOrder(ShopApp.PurchaseRequest request) {
            // A new SELECT after the lock gets a fresh READ COMMITTED snapshot.
            rows("SELECT pg_advisory_xact_lock(hashtextextended(current_schema() || ':' || ?, 0))",
                    row -> Boolean.TRUE, request.key);
            List<long[]> orders = rows(
                    "SELECT order_id, total_amount, request_body = CAST(? AS jsonb) AS matches "
                            + "FROM shop_order WHERE request_key = ?",
                    row -> {
                        ShopApp.require(row.getBoolean("matches"), "KEY_CONFLICT");
                        return new long[]{row.getLong("order_id"), row.getLong("total_amount")};
                    }, body(request), request.key);
            if (orders.isEmpty()) return null;
            long[] order = orders.get(0);
            List<ShopApp.OrderLine> lines = rows(
                    "SELECT offer_id, item_id, quantity, base_price, discount_pct, unit_price "
                            + "FROM order_line WHERE order_id = ? ORDER BY offer_id",
                    row -> new ShopApp.OrderLine(row.getLong("offer_id"), row.getLong("item_id"),
                            row.getInt("quantity"), row.getLong("base_price"),
                            row.getInt("discount_pct"), row.getLong("unit_price")), order[0]);
            return new ShopApp.Order(order[0], request, lines, order[1]);
        }

        @Override public ShopApp.Player player(long playerId) {
            List<ShopApp.Player> players = rows(
                    "SELECT age, region, active FROM player WHERE player_id = ? FOR SHARE",
                    row -> new ShopApp.Player(playerId, row.getInt("age"),
                            row.getString("region"), row.getBoolean("active")), playerId);
            return players.isEmpty() ? null : players.get(0);
        }

        @Override public List<ShopApp.CatalogOffer> offers(List<ShopApp.CartLine> lines) {
            Long[] ids = lines.stream().map(line -> line.offerId).toArray(Long[]::new);
            return withIds(ids, values -> rows(
                    "SELECT o.*, i.title, i.item_type, i.min_age FROM catalog_offer o JOIN item i USING (item_id) "
                            + "WHERE o.offer_id = ANY (?) ORDER BY o.offer_id FOR SHARE OF o, i",
                    Transaction::mapOffer, values));
        }

        private static ShopApp.CatalogOffer mapOffer(ResultSet row) throws SQLException {
            long itemId = row.getLong("item_id");
            String title = row.getString("title");
            int age = row.getInt("min_age");
            ShopApp.Item item = "permanent".equals(row.getString("item_type"))
                    ? new ShopApp.PermanentItem(itemId, title, age)
                    : new ShopApp.ConsumableItem(itemId, title, age);
            return new ShopApp.CatalogOffer(row.getLong("offer_id"), item,
                    row.getLong("base_price"), row.getInt("discount_pct"), row.getString("region"),
                    row.getString("currency"), row.getBoolean("active"),
                    row.getObject("valid_from", OffsetDateTime.class).toInstant(),
                    row.getObject("valid_to", OffsetDateTime.class).toInstant());
        }

        @Override public ShopApp.Wallet wallet(long playerId) {
            List<ShopApp.Wallet> wallets = rows(
                    "SELECT balance, currency FROM wallet WHERE player_id = ? FOR UPDATE",
                    row -> new ShopApp.Wallet(row.getLong("balance"), row.getString("currency")), playerId);
            return wallets.isEmpty() ? null : wallets.get(0);
        }

        @Override public Set<Long> owned(long playerId, Set<Long> itemIds) {
            return withIds(itemIds.toArray(new Long[0]), values -> new HashSet<>(rows(
                    "SELECT DISTINCT item_id FROM inventory_entry WHERE player_id = ? AND item_id = ANY (?)",
                    row -> row.getLong("item_id"), playerId, values)));
        }

        @Override public ShopApp.Order record(ShopApp.PurchaseRequest request, List<ShopApp.OrderLine> lines,
                                             long total, ShopApp.Wallet wallet, Instant now) {
            OffsetDateTime at = now.atOffset(ZoneOffset.UTC);
            update("UPDATE wallet SET balance = ? WHERE player_id = ?", wallet.balance(), request.playerId);
            long orderId = rows("INSERT INTO shop_order "
                            + "(request_key, request_body, player_id, currency, total_amount, status, created_at) "
                            + "VALUES (?, CAST(? AS jsonb), ?, ?, ?, 'completed', ?) RETURNING order_id",
                    row -> row.getLong("order_id"), request.key, body(request), request.playerId,
                    request.currency, total, at).get(0);
            insertLines(orderId, lines);
            update("INSERT INTO inventory_entry (line_id, order_id, player_id, item_id, item_type, quantity, acquired_at) "
                            + "SELECT l.line_id, l.order_id, ?, l.item_id, i.item_type, l.quantity, ? "
                            + "FROM order_line l JOIN item i USING (item_id) WHERE l.order_id = ? ORDER BY l.line_id",
                    request.playerId, at, orderId);
            update("INSERT INTO ledger (order_id, amount, created_at) VALUES (?, ?, ?)", orderId, -total, at);
            update("INSERT INTO audit_event (order_id, event_type, created_at) VALUES (?, 'purchase_completed', ?)",
                    orderId, at);
            return new ShopApp.Order(orderId, request, lines, total);
        }

        private void insertLines(long orderId, List<ShopApp.OrderLine> lines) {
            String sql = "INSERT INTO order_line (order_id, offer_id, item_id, quantity, base_price, "
                    + "discount_pct, unit_price) VALUES (?, ?, ?, ?, ?, ?, ?)";
            try (PreparedStatement statement = db.prepareStatement(sql)) {
                for (ShopApp.OrderLine line : lines) {
                    bind(statement, orderId, line.offerId, line.itemId, line.quantity,
                            line.basePrice, line.discount, line.unitPrice);
                    statement.addBatch();
                }
                statement.executeBatch();
            } catch (SQLException failure) {
                throw new StorageException(failure);
            }
        }

        private static String body(ShopApp.PurchaseRequest request) {
            // Currency is validated as COIN. Every variable value here is numeric.
            return request.lines.stream()
                    .map(line -> "{\"offer_id\":" + line.offerId + ",\"quantity\":" + line.quantity
                            + ",\"expected_unit_price\":" + line.expectedPrice + "}")
                    .collect(Collectors.joining(",", "{\"player_id\":" + request.playerId
                            + ",\"currency\":\"COIN\",\"lines\":[", "]}"));
        }

        private <T> List<T> rows(String sql, RowReader<T> reader, Object... parameters) {
            try (PreparedStatement statement = db.prepareStatement(sql)) {
                bind(statement, parameters);
                try (ResultSet cursor = statement.executeQuery()) {
                    List<T> result = new ArrayList<>();
                    while (cursor.next()) result.add(reader.read(cursor));
                    return result;
                }
            } catch (SQLException failure) {
                throw new StorageException(failure);
            }
        }

        private void update(String sql, Object... parameters) {
            try (PreparedStatement statement = db.prepareStatement(sql)) {
                bind(statement, parameters);
                statement.executeUpdate();
            } catch (SQLException failure) {
                throw new StorageException(failure);
            }
        }

        private static void bind(PreparedStatement statement, Object... parameters) throws SQLException {
            for (int i = 0; i < parameters.length; i++) {
                statement.setObject(i + 1, parameters[i]);
            }
        }

        private <T> T withIds(Long[] ids, Function<Array, T> work) {
            try {
                Array values = db.createArrayOf("int8", ids);
                try {
                    return work.apply(values);
                } finally {
                    values.free();
                }
            } catch (SQLException failure) {
                throw new StorageException(failure);
            }
        }
    }

    @FunctionalInterface
    private interface RowReader<T> {
        T read(ResultSet row) throws SQLException;
    }
}
