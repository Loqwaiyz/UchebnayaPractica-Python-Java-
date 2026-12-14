import java.time.Clock;
import java.util.ArrayList;
import java.util.List;

public final class ShopCli {
    public static void main(String[] args) {
        if (args.length < 4 || !"buy".equals(args[0])) {
            System.err.println("Usage: buy <player-id> <request-key> <offer-id>:<quantity>:<unit-price> ...");
            System.exit(2);
        }
        try {
            List<ShopApp.CartLine> lines = new ArrayList<>();
            for (int i = 3; i < args.length; i++) {
                String[] fields = args[i].split(":", -1);
                ShopApp.require(fields.length == 3, "INVALID_LINE");
                lines.add(new ShopApp.CartLine(Long.parseLong(fields[0]),
                        Integer.parseInt(fields[1]), Long.parseLong(fields[2])));
            }
            ShopApp.PurchaseRequest request = new ShopApp.PurchaseRequest(
                    Long.parseLong(args[1]), "COIN", args[2], lines);
            String schema = System.getenv().getOrDefault("SHOP_SCHEMA", JdbcPurchaseStore.DEFAULT_SCHEMA);
            JdbcPurchaseStore store = JdbcPurchaseStore.fromEnvironment(schema);
            ShopApp.PurchaseService service = new ShopApp.PurchaseService(
                    store, new ShopApp.PercentagePricing(), Clock.systemUTC());
            ShopApp.Order order = service.purchase(request);
            System.out.printf("order_id=%d total=%d COIN%n", order.id, order.total);
            for (ShopApp.OrderLine line : order.lines) {
                System.out.printf("offer_id=%d quantity=%d unit_price=%d line_total=%d%n",
                        line.offerId, line.quantity, line.unitPrice, line.total);
            }
        } catch (NumberFormatException failure) {
            System.err.println("INVALID_NUMBER");
            System.exit(2);
        } catch (ShopApp.PurchaseException failure) {
            System.err.println(failure.getMessage());
            System.exit(2);
        } catch (JdbcPurchaseStore.StorageException failure) {
            System.err.println("DATABASE_ERROR SQLSTATE=" + failure.sqlState);
            System.exit(1);
        }
    }
}
