package dev.craftscan;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/** Everything the scanner has seen in the /orders and /ah screens, persisted between sessions. */
public class MarketData {
    public enum Speed { FAST, LIKELY, UNKNOWN, SLOW }

    /** One buy order as seen in the /orders list. */
    public static class Order {
        public String item;
        public double price;      // per item
        public double requested;
        public long firstSeen;
        public double firstDelivered;
        public long lastSeen;
        public double lastDelivered;

        double remaining() { return Math.max(0, requested - lastDelivered); }
        double fillRatio() { return requested <= 0 ? 0 : lastDelivered / requested; }
    }

    /** One auction listing. */
    public static class Listing {
        public String item;
        public double unitPrice;
        public int count;
        public long lastSeen;
    }

    public static class Store {
        public Map<String, Order> orders = new HashMap<>();
        public Map<String, Listing> listings = new HashMap<>();
        public Map<String, String> names = new HashMap<>();
    }

    public Store s = new Store();
    private final Config cfg;
    private boolean dirty;

    public MarketData(Config cfg) { this.cfg = cfg; }

    private static final Gson GSON = new GsonBuilder().create();

    private static Path file() { return CraftScanClient.dataDir().resolve("market.json"); }

    public void load() {
        try {
            if (Files.exists(file())) {
                Store st = GSON.fromJson(Files.readString(file(), StandardCharsets.UTF_8), new TypeToken<Store>() {}.getType());
                if (st != null) s = st;
                if (s.orders == null) s.orders = new HashMap<>();
                if (s.listings == null) s.listings = new HashMap<>();
                if (s.names == null) s.names = new HashMap<>();
            }
        } catch (Exception e) {
            CraftScanClient.LOG.warn("Could not read craftscan market data", e);
        }
    }

    public void saveIfDirty() {
        if (!dirty) return;
        dirty = false;
        prune();
        try {
            Files.createDirectories(file().getParent());
            Files.writeString(file(), GSON.toJson(s), StandardCharsets.UTF_8);
        } catch (Exception e) {
            CraftScanClient.LOG.warn("Could not save craftscan market data", e);
        }
    }

    /** Drop anything older than 7 days so the file stays small. */
    private void prune() {
        long cutoff = System.currentTimeMillis() - 7L * 24 * 3600 * 1000;
        s.orders.values().removeIf(o -> o.lastSeen < cutoff);
        s.listings.values().removeIf(l -> l.lastSeen < cutoff);
    }

    public void clear() {
        s = new Store();
        dirty = true;
    }

    public void name(String item, String display) {
        if (display != null && !display.isBlank() && !display.equals(s.names.get(item))) {
            s.names.put(item, display);
            dirty = true;
        }
    }

    public String displayName(String item) {
        String n = s.names.get(item);
        return n != null ? n : TextParse.prettyId(item);
    }

    public void recordOrder(String item, double price, double delivered, double requested, long now) {
        // An order is identified by item, price and size. Delivered count grows over time.
        String key = item + "|" + price + "|" + requested;
        Order o = s.orders.get(key);
        if (o == null) {
            o = new Order();
            o.item = item;
            o.price = price;
            o.requested = requested;
            o.firstSeen = now;
            o.firstDelivered = delivered;
            s.orders.put(key, o);
        } else if (delivered < o.lastDelivered) {
            // Different order with the same signature, or display rounding went down. Restart tracking.
            o.firstSeen = now;
            o.firstDelivered = delivered;
        }
        o.lastSeen = now;
        o.lastDelivered = delivered;
        dirty = true;
    }

    public void recordListing(String item, double unitPrice, int count, long now) {
        String key = item + "|" + unitPrice + "|" + count;
        Listing l = s.listings.computeIfAbsent(key, k -> new Listing());
        l.item = item;
        l.unitPrice = unitPrice;
        l.count = count;
        l.lastSeen = now;
        dirty = true;
    }

    private long freshCutoff() {
        return System.currentTimeMillis() - (long) (cfg.maxDataAgeHours * 3600_000L);
    }

    /** Aggregated view of one item's market. */
    public static class ItemStats {
        public double topOrderPrice = -1;
        public double roomAtTop;          // items still wanted by orders at the top price
        public double totalRoom;          // items still wanted across all orders
        public int orderCount;
        public double itemsPerHour = -1;  // -1 = not measured yet
        public double avgFill;
        public double bestFill;           // highest delivered/requested among orders that got deliveries
        public boolean anyDelivered;
        public double ahUnitPrice = -1;
        public Speed speed = Speed.UNKNOWN;
    }

    public Map<String, ItemStats> buildStats() {
        Map<String, ItemStats> out = new HashMap<>();
        long cutoff = freshCutoff();
        Map<String, Double> rateSum = new HashMap<>();
        Map<String, double[]> fillAcc = new HashMap<>();

        for (Order o : s.orders.values()) {
            if (o.lastSeen < cutoff) continue;
            ItemStats st = out.computeIfAbsent(o.item, k -> new ItemStats());
            st.orderCount++;
            st.totalRoom += o.remaining();
            if (o.lastDelivered > 0) {
                st.anyDelivered = true;
                st.bestFill = Math.max(st.bestFill, o.fillRatio());
            }
            double[] f = fillAcc.computeIfAbsent(o.item, k -> new double[2]);
            f[0] += o.fillRatio();
            f[1] += 1;
            if (o.remaining() > 0) {
                if (o.price > st.topOrderPrice + 1e-9) {
                    st.topOrderPrice = o.price;
                    st.roomAtTop = o.remaining();
                } else if (Math.abs(o.price - st.topOrderPrice) < 1e-9) {
                    st.roomAtTop += o.remaining();
                }
            }
            double minutes = (o.lastSeen - o.firstSeen) / 60000.0;
            if (minutes >= cfg.minRateMinutes) {
                double rate = (o.lastDelivered - o.firstDelivered) / (minutes / 60.0);
                rateSum.merge(o.item, Math.max(0, rate), Double::sum);
            }
        }
        for (Map.Entry<String, Double> e : rateSum.entrySet()) {
            out.get(e.getKey()).itemsPerHour = e.getValue();
        }
        for (Map.Entry<String, double[]> e : fillAcc.entrySet()) {
            out.get(e.getKey()).avgFill = e.getValue()[0] / e.getValue()[1];
        }
        for (Listing l : s.listings.values()) {
            if (l.lastSeen < cutoff) continue;
            ItemStats st = out.computeIfAbsent(l.item, k -> new ItemStats());
            if (st.ahUnitPrice < 0 || l.unitPrice < st.ahUnitPrice) st.ahUnitPrice = l.unitPrice;
        }
        for (ItemStats st : out.values()) {
            if (st.itemsPerHour >= 0) {
                st.speed = st.itemsPerHour >= cfg.minItemsPerHour ? Speed.FAST : Speed.SLOW;
                // A measured slow rate on a nearly full order book still means people deliver it.
                if (st.speed == Speed.SLOW && st.itemsPerHour > 0 && st.bestFill >= cfg.likelyFillRatio) st.speed = Speed.LIKELY;
            } else if (st.anyDelivered && st.bestFill >= cfg.likelyFillRatio) {
                st.speed = Speed.LIKELY;
            } else {
                st.speed = Speed.UNKNOWN;
            }
        }
        return out;
    }

    public int orderCount() { return s.orders.size(); }
    public int listingCount() { return s.listings.size(); }
}
