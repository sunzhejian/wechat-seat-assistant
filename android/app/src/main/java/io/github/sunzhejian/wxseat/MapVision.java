package io.github.sunzhejian.wxseat;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

final class MapVision {
    record Lane(boolean vertical, double fixed, double start, double end, double half) {
        double cross(double x, double y) {
            return Math.max(0, Math.abs((vertical ? x : y) - fixed) - half);
        }
        double along(double x, double y) {
            double axis = vertical ? y : x;
            return Math.max(0, Math.max(start - axis, axis - end));
        }
    }
    record Features(double pitch, List<Lane> entrances, List<Lane> aisles) {}
    private record Point(double x, double y) {}
    private record Mark(double fixed, double along) {}
    private record Group(Lane lane, int count) {}

    private static List<List<SeatPreference.Position>> bands(List<SeatPreference.Position> layout) {
        double tolerance = Math.max(1, .65 * median(layout.stream().map(SeatPreference.Position::height)
                .collect(Collectors.toList())));
        List<SeatPreference.Position> ordered = new ArrayList<>(layout);
        ordered.sort(Comparator.comparingDouble(SeatPreference.Position::y));
        List<List<SeatPreference.Position>> rows = new ArrayList<>();
        List<SeatPreference.Position> row = null;
        for (SeatPreference.Position p : ordered) {
            if (row == null || p.y() - row.get(0).y() > tolerance) {
                row = new ArrayList<>();
                rows.add(row);
            }
            row.add(p);
        }
        for (List<SeatPreference.Position> line : rows) line.sort(Comparator.comparingDouble(SeatPreference.Position::x));
        return rows;
    }

    private static double median(List<Double> numbers) {
        List<Double> values = new ArrayList<>(numbers);
        values.sort(null);
        return (values.get((values.size() - 1) / 2) + values.get(values.size() / 2)) / 2;
    }

    static Features analyze(int[] pixels, int width, int height, int originX, int originY,
                            List<SeatPreference.Position> layout) {
        if (layout.size() < 6) return null;
        List<List<SeatPreference.Position>> rows = bands(layout);
        List<Double> gaps = new ArrayList<>();
        for (List<SeatPreference.Position> row : rows) {
            for (int i = 1; i < row.size(); i++) {
                double gap = row.get(i).x() - row.get(i - 1).x();
                if (gap > 4) gaps.add(gap);
            }
        }
        if (gaps.size() < 5) return null;
        gaps.sort(null);
        double pitch = gaps.get((gaps.size() - 1) * 2 / 5);
        if (pitch < 9) return null;
        double minX = Double.POSITIVE_INFINITY, minY = minX;
        double maxX = Double.NEGATIVE_INFINITY, maxY = maxX;
        for (SeatPreference.Position p : layout) {
            minX = Math.min(minX, p.x()); maxX = Math.max(maxX, p.x());
            minY = Math.min(minY, p.y()); maxY = Math.max(maxY, p.y());
        }
        int left = Math.max(0, (int)(minX - 12 * pitch - originX));
        int top = Math.max(0, (int)(minY - 6 * pitch - originY));
        int right = Math.min(width, (int)(maxX + 12 * pitch - originX) + 1);
        int bottom = Math.min(height, (int)(maxY + 6 * pitch - originY) + 1);
        if (right <= left || bottom <= top) return null;
        Blue blue = new Blue(pixels, width, left, top, right, bottom, originX, originY);
        if (blue.total() == 0) return null;
        List<Lane> entrances = doorways(blue.doorCenters(pitch), pitch, minX, maxX, minY, maxY);
        List<Lane> aisles = passages(rows, blue, pitch);
        return new Features(pitch, entrances, aisles);
    }

    private static List<Group> join(List<Point> points, double pitch, double gap, boolean horizontal) {
        List<Mark> marks = new ArrayList<>();
        for (Point point : points) marks.add(horizontal ? new Mark(point.y, point.x) : new Mark(point.x, point.y));
        marks.sort(Comparator.comparingDouble(Mark::fixed));
        List<Group> groups = new ArrayList<>();
        for (int offset = 0; offset < marks.size();) {
            int edge = offset + 1;
            while (edge < marks.size() && marks.get(edge).fixed - marks.get(offset).fixed <= .48 * pitch) edge++;
            List<Mark> line = new ArrayList<>(marks.subList(offset, edge));
            line.sort(Comparator.comparingDouble(Mark::along));
            for (int start = 0, end = 1; end <= line.size(); end++) {
                if (end < line.size() && line.get(end).along - line.get(end - 1).along <= gap * pitch) continue;
                double fixed = median(line.subList(start, end).stream().map(Mark::fixed).collect(Collectors.toList()));
                groups.add(new Group(new Lane(!horizontal, fixed, line.get(start).along, line.get(end - 1).along, 0), end - start));
                start = end;
            }
            offset = edge;
        }
        return groups;
    }

    private static List<Lane> doorways(List<Point> points, double pitch, double minX, double maxX,
                                       double minY, double maxY) {
        Set<Point> used = new HashSet<>();
        List<Lane> lanes = new ArrayList<>();
        for (boolean horizontal : new boolean[]{false, true}) {
            List<Point> remaining = points.stream().filter(p -> !used.contains(p)).collect(Collectors.toList());
            for (Group group : join(remaining, pitch, 1.65, horizontal)) {
                if (group.count < 2) continue;
                Lane lane = group.lane;
                lanes.add(lane);
                for (Point p : remaining) {
                    if (lane.cross(p.x, p.y) <= .5 * pitch && lane.along(p.x, p.y) == 0) used.add(p);
                }
            }
        }
        for (Point p : points) {
            if (used.contains(p)) continue;
            boolean vertical = Math.min(Math.abs(p.x - minX), Math.abs(p.x - maxX))
                    <= Math.min(Math.abs(p.y - minY), Math.abs(p.y - maxY));
            lanes.add(vertical ? new Lane(true, p.x, p.y, p.y, 0) : new Lane(false, p.y, p.x, p.x, 0));
        }
        return lanes;
    }

    private static List<Lane> passages(List<List<SeatPreference.Position>> rows, Blue blue, double pitch) {
        List<Lane> aisles = new ArrayList<>();
        List<Point> vertical = new ArrayList<>();
        double maxInk = .018 * pitch * pitch;
        for (List<SeatPreference.Position> row : rows) {
            for (int i = 1; i < row.size(); i++) {
                var a = row.get(i - 1);
                var b = row.get(i);
                if (b.x() - a.x() <= 1.7 * pitch) continue;
                double x = (a.x() + b.x()) / 2;
                double y = (a.y() + b.y()) / 2;
                if (blue.count(x, y, .34 * pitch, .36 * pitch) <= maxInk) vertical.add(new Point(x, y));
            }
        }
        for (Group group : join(vertical, pitch, 3.25, false)) {
            Lane lane = group.lane;
            if (group.count >= 2) aisles.add(new Lane(true, lane.fixed, lane.start - .45 * pitch,
                    lane.end + .45 * pitch, .45 * pitch));
        }
        for (int i = 1; i < rows.size(); i++) {
            List<SeatPreference.Position> upper = rows.get(i - 1), lower = rows.get(i);
            double y0 = median(upper.stream().map(SeatPreference.Position::y).collect(Collectors.toList()));
            double y1 = median(lower.stream().map(SeatPreference.Position::y).collect(Collectors.toList()));
            if (y1 - y0 < 1.45 * pitch || y1 - y0 > 4 * pitch) continue;
            double y = (y0 + y1) / 2;
            List<Point> clear = new ArrayList<>();
            int col = 0;
            for (SeatPreference.Position p : upper) {
                while (col + 1 < lower.size() && Math.abs(lower.get(col + 1).x() - p.x())
                        < Math.abs(lower.get(col).x() - p.x())) col++;
                if (Math.abs(lower.get(col).x() - p.x()) < .38 * pitch
                        && blue.count(p.x(), y, .4 * pitch, .30 * pitch) <= maxInk) {
                    clear.add(new Point(p.x(), y));
                }
            }
            for (Group group : join(clear, pitch, 1.65, true)) {
                Lane lane = group.lane;
                if (group.count >= 2) aisles.add(new Lane(false, lane.fixed, lane.start - .45 * pitch,
                        lane.end + .45 * pitch, Math.min(.75 * pitch, (y1 - y0 - pitch) / 2)));
            }
        }
        return aisles;
    }

    private static final class Blue {
        private final int width, height, left, top;
        private final byte[] mask;
        private final int[] integral;

        Blue(int[] pixels, int stride, int x0, int y0, int x1, int y1, int originX, int originY) {
            width = x1 - x0;
            height = y1 - y0;
            left = originX + x0; top = originY + y0;
            mask = new byte[width * height];
            integral = new int[(width + 1) * (height + 1)];
            int step = width + 1;
            for (int y = 0; y < height; y++) {
                int sum = 0;
                for (int x = 0; x < width; x++) {
                    int pixel = pixels[(y0 + y) * stride + x0 + x];
                    int r = pixel >> 16 & 255, g = pixel >> 8 & 255, b = pixel & 255;
                    if (g - r > 26 && b - r > 53 && b - g > 10 && g > 132 && r > 62) {
                        mask[y * width + x] = 1;
                        sum++;
                    }
                    integral[(y + 1) * step + x + 1] = integral[y * step + x + 1] + sum;
                }
            }
        }

        int total() { return integral[integral.length - 1]; }

        private int area(int x0, int y0, int x1, int y1) {
            if (x0 >= x1 || y0 >= y1) return 0;
            int step = width + 1;
            return integral[y1 * step + x1] - integral[y0 * step + x1]
                    - integral[y1 * step + x0] + integral[y0 * step + x0];
        }
        int count(double x, double y, double halfX, double halfY) {
            return area(Math.max(0, (int)Math.rint(x - left - halfX)), Math.max(0, (int)Math.rint(y - top - halfY)),
                    Math.min(width, (int)Math.rint(x - left + halfX)), Math.min(height, (int)Math.rint(y - top + halfY)));
        }

        List<Point> doorCenters(double pitch) {
            List<Point> points = new ArrayList<>();
            for (int y = 0; y < height; y++) {
                for (int x = 0; x < width;) {
                    if (mask[y * width + x] == 0) { x++; continue; }
                    int from = x;
                    do { x++; } while (x < width && mask[y * width + x] != 0);
                    int initialWidth = x - from, center = (x + from) / 2;
                    if (initialWidth < .12 * pitch || initialWidth > .58 * pitch
                            || (y > 0 && mask[(y - 1) * width + center] != 0)) continue;
                    int end = y + 1;
                    int cap = Math.min(height, y + (int)Math.rint(.85 * pitch) + 1);
                    while (end < cap && mask[end * width + center] != 0) end++;
                    int h = end - y;
                    if (h < .48 * pitch || h > .78 * pitch) continue;
                    int middle = (y + h / 2) * width;
                    int leftEdge = center, rightEdge = center + 1;
                    while (leftEdge > 0 && mask[middle + leftEdge - 1] != 0) leftEdge--;
                    while (rightEdge < width && mask[middle + rightEdge] != 0) rightEdge++;
                    int w = rightEdge - leftEdge;
                    if (w < .26 * pitch || w > .52 * pitch || (double)w / h < .47 || (double)w / h > .77) continue;
                    int fill = area(leftEdge, y, rightEdge, end);
                    if (fill < .88 * w * h) continue;
                    double cx = left + (leftEdge + rightEdge) / 2., cy = top + y + h / 2.;
                    if (count(cx, cy, .43 * pitch, .44 * pitch) - fill <= Math.max(3, .17 * fill)) points.add(new Point(cx, cy));
                }
            }
            return points;
        }
    }

    private MapVision() {}
}
