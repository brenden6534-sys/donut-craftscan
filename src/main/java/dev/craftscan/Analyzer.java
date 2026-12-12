package dev.craftscan;

import dev.craftscan.MarketData.ItemStats;
import dev.craftscan.MarketData.Speed;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Finds craft chains whose inputs cost less than the best buy order for the output. */
public final class Analyzer {

    /** A raw material you must source, with how much is needed per output item. */
    public static final class Leaf {
        public final String item;
        public double qty;
        public final String route;  // "order" or "ah"
        public final double unitCost;
        public final Speed speed;
        Leaf(String item, double qty, String route, double unitCost, Speed speed) {
            this.item = item; this.qty = qty; this.route = route; this.unitCost = unitCost; this.speed = speed;
        }
    }

    /** Cheapest way to obtain one unit of an item. */
    static final class Source {
        final double cost;
        final boolean crafted;
        final String path;          // e.g. "9x Gold Nugget -> Gold Ingot"
        final List<Leaf> leaves;    // per one unit of the item
        final int steps;
        Source(double cost, boolean crafted, String path, List<Leaf> leaves, int steps) {
            this.cost = cost; this.crafted = crafted; this.path = path; this.leaves = leaves; this.steps = steps;
        }
    }

    public static final class Opportunity {
        public String item;
        public String name;
        public double sellPrice;
        public double cost;
        public double margin;
        public double roomAtTop;
        public double totalRoom;
        public String path;
        public List<Leaf> leaves;
        public int steps;
        public boolean usesStonecutter;
        public Speed worstInputSpeed;
    }

    private final Config cfg;
    private final MarketData market;
    private final Recipes recipes;
    private Map<String, ItemStats> stats;
    private final Map<String, Source> memo = new HashMap<>();

    public Analyzer(Config cfg, MarketData market, Recipes recipes) {
        this.cfg = cfg; this.market = market; this.recipes = recipes;
    }

    private static int rank(Speed s) {
        return switch (s) { case FAST -> 0; case LIKELY -> 1; case UNKNOWN -> 2; case SLOW -> 3; };
    }

    private boolean speedOk(Speed s) {
        String min = cfg.minInputSpeed == null ? "LIKELY" : cfg.minInputSpeed.toUpperCase();
        if (min.equals("ANY")) return true;
        Speed limit;
        try { limit = Speed.valueOf(min); } catch (IllegalArgumentException e) { limit = Speed.LIKELY; }
        return rank(s) <= rank(limit);
    }

    public List<Opportunity> run() {
        stats = market.buildStats();
        memo.clear();
        List<Opportunity> out = new ArrayList<>();
        for (Map.Entry<String, ItemStats> e : stats.entrySet()) {
            String item = e.getKey();
            ItemStats st = e.getValue();
            if (st.topOrderPrice <= 0 || st.roomAtTop <= 0) continue;
            List<Recipes.Recipe> rs = recipes.byOutput.get(item);
            if (rs == null) continue;
            Source best = null;
            for (Recipes.Recipe r : rs) {
                Source s = viaRecipe(r, Math.max(0, cfg.maxDepth - 1));
                if (s != null && (best == null || s.cost < best.cost)) best = s;
            }
            if (best == null || best.cost <= 0) continue;
            double margin = (st.topOrderPrice - best.cost) / best.cost;
            if (margin < cfg.minMargin) continue;
            Opportunity o = new Opportunity();
            o.item = item;
            o.name = market.displayName(item);
            o.sellPrice = st.topOrderPrice;
            o.cost = best.cost;
            o.margin = margin;
            o.roomAtTop = st.roomAtTop;
            o.totalRoom = st.totalRoom;
            o.path = best.path;
            o.leaves = best.leaves;
            o.steps = best.steps;
            o.usesStonecutter = best.path.contains("[stonecutter]");
            Speed worst = Speed.FAST;
            for (Leaf l : best.leaves) if (rank(l.speed) > rank(worst)) worst = l.speed;
            o.worstInputSpeed = worst;
            out.add(o);
        }
        out.sort(Comparator.comparingDouble((Opportunity o) -> -o.margin));
        return out;
    }

    public Map<String, ItemStats> stats() { return stats; }

    /** Cheapest source for one unit of item, using up to depth more crafting steps. */
    private Source source(String item, int depth) {
        String key = item + "@" + depth;
        if (memo.containsKey(key)) return memo.get(key);
        memo.put(key, null); // cycle guard while computing
        Source best = null;
        ItemStats st = stats.get(item);
        if (st != null) {
            if (st.topOrderPrice > 0 && speedOk(st.speed)) {
                best = new Source(st.topOrderPrice, false, market.displayName(item),
                        List.of(new Leaf(item, 1, "order", st.topOrderPrice, st.speed)), 0);
            }
            if (cfg.useAuctionHouse && st.ahUnitPrice > 0 && (best == null || st.ahUnitPrice < best.cost)) {
                best = new Source(st.ahUnitPrice, false, market.displayName(item),
                        List.of(new Leaf(item, 1, "ah", st.ahUnitPrice, Speed.FAST)), 0);
            }
        }
        if (depth > 0) {
            List<Recipes.Recipe> rs = recipes.byOutput.get(item);
            if (rs != null) {
                for (Recipes.Recipe r : rs) {
                    Source s = viaRecipe(r, depth - 1);
                    if (s != null && (best == null || s.cost < best.cost)) best = s;
                }
            }
        }
        memo.put(key, best);
        return best;
    }

    private Source viaRecipe(Recipes.Recipe r, int depthLeft) {
        double total = 0;
        StringBuilder parts = new StringBuilder();
        Map<String, Leaf> leaves = new LinkedHashMap<>();
        int steps = 1;
        for (Recipes.Ing ing : r.ings) {
            Source bestOpt = null;
            String bestItem = null;
            for (String opt : ing.options) {
                if (opt.equals(r.out)) continue;
                Source s = source(opt, depthLeft);
                if (s != null && (bestOpt == null || s.cost < bestOpt.cost)) { bestOpt = s; bestItem = opt; }
            }
            if (bestOpt == null) return null;
            total += bestOpt.cost * ing.count;
            steps = Math.max(steps, bestOpt.steps + 1);
            if (parts.length() > 0) parts.append(" + ");
            parts.append(ing.count).append("x ");
            if (bestOpt.crafted) parts.append('(').append(bestOpt.path).append(')');
            else parts.append(market.displayName(bestItem));
            double scale = (double) ing.count / r.outCount;
            for (Leaf l : bestOpt.leaves) {
                Leaf ex = leaves.get(l.item + l.route);
                if (ex == null) leaves.put(l.item + l.route, new Leaf(l.item, l.qty * scale, l.route, l.unitCost, l.speed));
                else ex.qty += l.qty * scale;
            }
        }
        String tool = r.type.equals("stonecut") ? " [stonecutter]" : "";
        String outPart = (r.outCount > 1 ? r.outCount + "x " : "") + market.displayName(r.out);
        return new Source(total / r.outCount, true, parts + " -> " + outPart + tool, new ArrayList<>(leaves.values()), steps);
    }
}
