package io.github.sunzhejian.wxseat;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.ToDoubleFunction;

final class SeatPreference {
    static final String ENABLED = "prefer_quiet_seats";

    enum Side {
        NORTH("北门（图上）", "靠左", "靠右", false),
        EAST("东门（图右）", "靠上", "靠下", true),
        SOUTH("南门（图下）", "靠左", "靠右", false),
        WEST("西门（图左）", "靠上", "靠下", true);

        final String title;
        final String[] slots;
        final boolean alongY;

        Side(String title, String first, String last, boolean alongY) {
            this.title = title;
            slots = new String[]{"无门", "有门，位置未知", first, "居中", last};
            this.alongY = alongY;
        }

        String key() {
            return "door_" + name().toLowerCase(Locale.ROOT);
        }

        double distance(double x, double y) {
            return switch (this) {
                case NORTH -> y;
                case EAST -> 1 - x;
                case SOUTH -> 1 - y;
                case WEST -> x;
            };
        }
    }

    record Position(String seat, double x, double y, double width, double height) {}

    static List<String> rank(List<Position> layout, List<String> vacant,
                             Map<Side, Integer> doors, boolean preferred) {
        return rank(layout, vacant, doors, preferred, null);
    }

    static List<String> rank(List<Position> layout, List<String> vacant,
                             Map<Side, Integer> doors, boolean preferred, MapVision.Features features) {
        if (!preferred || vacant.size() < 3 || layout.isEmpty()) return vacant;
        Map<String, Position> bySeat = new HashMap<>();
        double minX = Double.POSITIVE_INFINITY, minY = minX;
        double maxX = Double.NEGATIVE_INFINITY, maxY = maxX;
        for (Position p : layout) {
            bySeat.put(p.seat, p);
            minX = Math.min(minX, p.x);
            maxX = Math.max(maxX, p.x);
            minY = Math.min(minY, p.y);
            maxY = Math.max(maxY, p.y);
        }
        if (!bySeat.keySet().containsAll(vacant)) return vacant;
        Map<String, Double> rowDepth = features == null ? aisleDepth(layout, true) : Map.of();
        Map<String, Double> colDepth = features == null ? aisleDepth(layout, false) : Map.of();
        Set<Side> autoSides = EnumSet.noneOf(Side.class);
        double spanX = Math.max(1, maxX - minX), spanY = Math.max(1, maxY - minY);
        if (features != null) {
            for (MapVision.Lane lane : features.entrances()) {
                autoSides.add(lane.vertical()
                        ? lane.fixed() > (minX + maxX) / 2 ? Side.EAST : Side.WEST
                        : lane.fixed() > (minY + maxY) / 2 ? Side.SOUTH : Side.NORTH);
            }
        }
        Map<String, Double> scores = new HashMap<>();
        for (String seat : vacant) {
            Position p = bySeat.get(seat);
            double x = maxX > minX ? (p.x - minX) / (maxX - minX) : .5;
            double y = maxY > minY ? (p.y - minY) / (maxY - minY) : .5;
            double aisle = 1.3 * rowDepth.getOrDefault(seat, 0.) + .65 * colDepth.getOrDefault(seat, 0.);
            if (features != null && !features.aisles().isEmpty()) {
                double nearest = Double.POSITIVE_INFINITY;
                for (MapVision.Lane lane : features.aisles()) {
                    nearest = Math.min(nearest, Math.hypot(lane.cross(p.x, p.y), lane.along(p.x, p.y)));
                }
                aisle = 1.95 * Math.min(1, nearest / (2 * features.pitch()));
            }
            scores.put(seat, aisle + doorScore(p, x, y, spanX, spanY, doors, features, autoSides));
        }
        List<String> ranked = new ArrayList<>(vacant);
        ranked.sort(Comparator.comparingDouble((String seat) -> scores.get(seat)).reversed());
        return ranked;
    }

    private static double doorScore(Position p, double x, double y, double spanX, double spanY,
                                    Map<Side, Integer> doors, MapVision.Features features, Set<Side> autoSides) {
        double closest = 1, distanceSum = 0, straightPassage = 0;
        int count = 0;
        if (features != null) {
            for (MapVision.Lane lane : features.entrances()) {
                double cross = lane.cross(p.x, p.y), along = lane.along(p.x, p.y);
                double width = lane.vertical() ? spanX : spanY;
                double length = lane.vertical() ? spanY : spanX;
                double distance = Math.min(1, Math.hypot(cross / width, along / length));
                closest = Math.min(closest, distance);
                distanceSum += distance;
                count++;
                straightPassage = Math.max(straightPassage, 1 - along / (2.5 * features.pitch()));
            }
        }
        for (Map.Entry<Side, Integer> entry : doors.entrySet()) {
            int slot = entry.getValue();
            if (slot < 1 || slot > 4 || autoSides.contains(entry.getKey())) continue;
            Side side = entry.getKey();
            double distance = side.distance(x, y);
            closest = Math.min(closest, distance);
            distanceSum += distance;
            count++;
            if (slot > 1) {
                double offset = side.alongY ? y : x;
                double position = switch (slot) {
                    case 2 -> .15;
                    case 3 -> .50;
                    default -> .85;
                };
                straightPassage = Math.max(straightPassage, 1 - Math.abs(offset - position) / .18);
            }
        }
        if (count == 0) return .8 * Math.min(Math.min(x, 1 - x), Math.min(y, 1 - y));
        return 4 * closest + 2 * distanceSum / count - 3 * straightPassage;
    }

    private static Map<String, Double> aisleDepth(List<Position> layout, boolean horizontal) {
        ToDoubleFunction<Position> along = horizontal ? Position::x : Position::y;
        ToDoubleFunction<Position> across = horizontal ? Position::y : Position::x;
        List<Double> dimensions = new ArrayList<>();
        for (Position seat : layout) dimensions.add(horizontal ? seat.height : seat.width);
        dimensions.sort(null);
        int size = dimensions.size();
        double tolerance = Math.max(1, .65 * (dimensions.get((size - 1) / 2) + dimensions.get(size / 2)) / 2);
        List<Position> sorted = new ArrayList<>(layout);
        sorted.sort(Comparator.comparingDouble(across));
        List<List<Position>> lines = new ArrayList<>();
        List<Position> current = null;
        for (Position seat : sorted) {
            if (current == null || across.applyAsDouble(seat) - across.applyAsDouble(current.get(0)) > tolerance) {
                current = new ArrayList<>();
                lines.add(current);
            }
            current.add(seat);
        }
        List<Double> gaps = new ArrayList<>();
        for (List<Position> line : lines) {
            line.sort(Comparator.comparingDouble(along));
            for (int i = 1; i < line.size(); i++) {
                double jump = along.applyAsDouble(line.get(i)) - along.applyAsDouble(line.get(i - 1));
                if (jump > tolerance) gaps.add(jump);
            }
        }
        if (gaps.size() < 3) return Map.of();
        gaps.sort(null);
        double threshold = 1.7 * gaps.get((gaps.size() - 1) * 2 / 5);
        Map<String, Double> depths = new HashMap<>();
        for (List<Position> line : lines) {
            List<Integer> edges = new ArrayList<>();
            for (int i = 1; i < line.size(); i++) {
                if (along.applyAsDouble(line.get(i)) - along.applyAsDouble(line.get(i - 1)) > threshold) {
                    edges.add(i);
                }
            }
            if (edges.isEmpty()) continue;
            for (int i = 0; i < line.size(); i++) {
                int depth = 2;
                for (int edge : edges) depth = Math.min(depth, Math.min(Math.abs(i - edge), Math.abs(i - edge + 1)));
                depths.put(line.get(i).seat, depth / 2.);
            }
        }
        return depths;
    }

    private SeatPreference() {}
}
