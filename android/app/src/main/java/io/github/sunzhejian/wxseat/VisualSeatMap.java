package io.github.sunzhejian.wxseat;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntBinaryOperator;

/**
 * 纯视觉座位图识别引擎：当微信 XWeb 隐藏网页无障碍控件时，
 * 结合 OCR 定位顶部/底部按钮，并通过已占红/橙/绿座位的规律网格推断出所有白底可选座位。
 */
final class VisualSeatMap {
    record Controls(
            SeatLogic.Box back,
            SeatLogic.Box refresh,
            SeatLogic.Box confirm,
            SeatLogic.Box mapArea,
            SeatLogic.Box window,
            String roomName,
            String selectedSeat) {
        boolean sameMap(Controls other) {
            if (other == null || !window.equals(other.window)
                    || (!roomName.isEmpty() && !roomName.equals(other.roomName))) return false;
            int tolerance = Math.max(6, (window.right() - window.left()) / 24);
            return near(refresh, other.refresh, tolerance) && near(confirm, other.confirm, tolerance);
        }

        private static boolean near(SeatLogic.Box a, SeatLogic.Box b, int tolerance) {
            return Math.abs(a.left() + a.right() - b.left() - b.right()) <= tolerance * 2
                    && Math.abs(a.top() + a.bottom() - b.top() - b.bottom()) <= tolerance * 2;
        }
    }

    record GridResult(
            List<SeatPreference.Position> allPositions,
            Map<String, SeatLogic.Box> vacantBoxes,
            Map<String, SeatLogic.Box> occupiedSample) {}

    private record Tile(float cx, float cy, int w, int h) {}

    /** 只留房名、选座提示和按钮的小样本。页面切换、遮罩或提示变化均须重读文字。 */
    static final class Template {
        final Controls controls;
        private final List<SeatLogic.Box> boxes = new ArrayList<>();
        private final List<int[]> samples = new ArrayList<>();
        private final SeatLogic.Box title;
        private final int[] titleSample;

        Template(Controls controls, IntBinaryOperator pixel) {
            this.controls = controls;
            SeatLogic.Box window = controls.window(), refresh = controls.refresh();
            int cx = (window.left() + window.right()) / 2;
            int radius = (window.right() - window.left()) / 5;
            boxes.add(refresh);
            boxes.add(controls.confirm());
            if (controls.back() != null) boxes.add(controls.back());
            title = new SeatLogic.Box(cx - radius, refresh.top(), cx + radius, refresh.bottom());
            titleSample = sample(title, pixel);
            boxes.add(new SeatLogic.Box(cx - radius, refresh.bottom(), cx + radius, controls.mapArea().top()));
            for (var box : boxes) samples.add(sample(box, pixel));
        }

        boolean matches(SeatLogic.Box window, IntBinaryOperator pixel, boolean allowPromptChange) {
            if (!sameTitle(window, pixel)) return false;
            int count = boxes.size() - (allowPromptChange ? 1 : 0);
            for (int i = 0; i < count; i++) {
                if (!matchesSample(boxes.get(i), samples.get(i), pixel)) return false;
            }
            return !obstructed(pixel);
        }

        boolean sameTitle(SeatLogic.Box window, IntBinaryOperator pixel) {
            return controls.window().equals(window) && matchesSample(title, titleSample, pixel);
        }

        boolean obstructed(IntBinaryOperator pixel) {
            // 页面上的深色文字或遮罩可能是限频、验证等弹窗，不能按原图继续操作。
            SeatLogic.Box area = controls.mapArea();
            int dx = Math.max(1, (area.right() - area.left()) / 80);
            int dy = Math.max(1, (area.bottom() - area.top()) / 110);
            int dense = 0;
            for (int y = area.top(); y < area.bottom(); y += dy) {
                int dark = 0;
                for (int x = area.left(); x < area.right(); x += dx) {
                    int c = pixel.applyAsInt(x, y);
                    if ((c >> 16 & 255) < 155 && (c >> 8 & 255) < 155 && (c & 255) < 155) dark++;
                }
                if (dark >= 4 && ++dense >= 2) return true;
            }
            return false;
        }

        private static int sampleAt(SeatLogic.Box box, IntBinaryOperator pixel, int i) {
            int x = box.left() + (i % 48) * (box.right() - box.left()) / 48;
            int y = box.top() + (i / 48) * (box.bottom() - box.top()) / 16;
            return pixel.applyAsInt(x, y);
        }

        private static boolean matchesSample(SeatLogic.Box box, int[] expected, IntBinaryOperator pixel) {
            for (int i = 0; i < expected.length; i++) {
                if (expected[i] != sampleAt(box, pixel, i)) return false;
            }
            return true;
        }

        private static int[] sample(SeatLogic.Box box, IntBinaryOperator pixel) {
            int[] values = new int[48 * 16];
            for (int i = 0; i < values.length; i++) {
                values[i] = sampleAt(box, pixel, i);
            }
            return values;
        }
    }

    static Controls identifyControls(List<RosterRefresh.Label> labels, SeatLogic.Box window) {
        int width = window.right() - window.left();
        int height = window.bottom() - window.top();
        if (width <= 0 || height <= 0) return null;
        SeatLogic.Box back = null, refresh = null, confirm = null, legend = null;
        String roomName = "", selectedSeat = "";
        for (RosterRefresh.Label label : labels) {
            SeatLogic.Box box = label.box();
            if (box.left() < window.left() || box.top() < window.top()
                    || box.right() > window.right() || box.bottom() > window.bottom()
                    || box.right() <= box.left() || box.bottom() <= box.top()) continue;
            int cx = (box.left() + box.right()) / 2;
            int cy = (box.top() + box.bottom()) / 2;
            float xr = (float) (cx - window.left()) / width;
            float yr = (float) (cy - window.top()) / height;
            String text = SeatLogic.controlLabel(label.text());
            if (text.isEmpty()) continue;
            if (yr > .025f && yr < .34f) {
                // 箭头图标在低清截图上常被 OCR 当成假名或拉丁字母。
                if (xr < .30f && text.matches("[くvV]?返回")) {
                    back = box;
                } else if (xr > .70f && text.matches("刷新[^\\u4e00-\\u9fff]{0,3}")) {
                    refresh = box;
                } else if (roomName.isEmpty() && xr >= .23f && xr <= .77f) {
                    String candidate = RoomRoster.roomName(text);
                    if (!candidate.isEmpty()) roomName = candidate;
                }
            }
            if (yr > .07f && yr < .48f && (text.contains("请选择座位")
                    || text.contains("有人") || text.contains("可选") || text.contains("已选"))) {
                if (legend == null || box.bottom() > legend.bottom()) legend = box;
            }
            if (yr > .07f && yr < .46f && xr > .22f && xr < .78f && text.matches("(?:已选)?[0-9]{1,5}号(?:座位)?")) {
                selectedSeat = text.replaceAll("[^0-9]", "");
            }
            if (yr > .72f && yr < 1.0f && xr > .25f && xr < .75f && text.equals("确认选座")) {
                confirm = box;
            }
        }
        if (refresh == null || confirm == null || (legend == null && roomName.isEmpty())) return null;
        if (legend != null && legend.bottom() <= refresh.top()) return null;
        int top = legend != null
                ? Math.max(refresh.bottom() + Math.round(height * .02f), legend.bottom() + Math.round(height * .01f))
                : refresh.bottom() + Math.round(height * .10f);
        int bottom = confirm.top() - Math.round(height * .01f);
        if (bottom - top < height * .25f) return null;
        SeatLogic.Box mapArea = new SeatLogic.Box(window.left(), top, window.right(), bottom);
        return new Controls(back, refresh, confirm, mapArea, window, roomName, selectedSeat);
    }

    /**
     * 在给定像素缓冲中检测红/橙/绿座位构建网格，并检出相邻桌组内的纯白底深字可选空座。
     * pixels 长度须为 width * height，坐标系左上角为 (0, 0)。
     */
    static GridResult detectGrid(int[] pixels, int width, int height, SeatLogic.Box area) {
        int left = Math.max(0, area.left());
        int top = Math.max(0, area.top());
        int right = Math.min(width, area.right());
        int bottom = Math.min(height, area.bottom());
        if (width <= 0 || height <= 0 || (long) width * height > pixels.length
                || right - left < 40 || bottom - top < 60) {
            return new GridResult(List.of(), Map.of(), Map.of());
        }
        return detect(pixels, width, left, top, right - left, bottom - top, 0, 0);
    }

    /** 直接读取裁剪后的地图缓冲，结果保持屏幕坐标。 */
    static GridResult detectCrop(int[] pixels, SeatLogic.Box area) {
        int w = area.right() - area.left(), h = area.bottom() - area.top();
        if (w < 40 || h < 60 || (long) w * h > pixels.length) {
            return new GridResult(List.of(), Map.of(), Map.of());
        }
        return detect(pixels, w, 0, 0, w, h, area.left(), area.top());
    }

    private static GridResult detect(int[] pixels, int width, int left, int top, int regionW, int regionH,
                                     int offsetX, int offsetY) {
        int right = left + regionW, bottom = top + regionH;
        int stride = Math.max(1, Math.max(regionW / 540, regionH / 1200));
        int sw = regionW / stride;
        int sh = regionH / stride;
        boolean[] colored = new boolean[sw * sh];
        for (int sy = 0; sy < sh; sy++) {
            int py = top + sy * stride;
            int rowOff = py * width;
            int sOff = sy * sw;
            for (int sx = 0; sx < sw; sx++) {
                int px = left + sx * stride;
                if (isColoredSeat(pixels[rowOff + px])) {
                    colored[sOff + sx] = true;
                }
            }
        }

        int[] stack = new int[sw * sh];
        List<Tile> tiles = new ArrayList<>();
        int minArea = stride == 1 ? 20 : 14;
        for (int i = 0; i < colored.length; i++) {
            if (!colored[i]) continue;
            int sp = 0;
            stack[sp++] = i;
            colored[i] = false;
            int minX = sw, maxX = -1, minY = sh, maxY = -1, count = 0;
            while (sp > 0) {
                int cur = stack[--sp];
                int cx = cur % sw, cy = cur / sw;
                count++;
                if (cx < minX) minX = cx;
                if (cx > maxX) maxX = cx;
                if (cy < minY) minY = cy;
                if (cy > maxY) maxY = cy;
                if (cx > 0 && colored[cur - 1]) { colored[cur - 1] = false; stack[sp++] = cur - 1; }
                if (cx + 1 < sw && colored[cur + 1]) { colored[cur + 1] = false; stack[sp++] = cur + 1; }
                if (cy > 0 && colored[cur - sw]) { colored[cur - sw] = false; stack[sp++] = cur - sw; }
                if (cy + 1 < sh && colored[cur + sw]) { colored[cur + sw] = false; stack[sp++] = cur + sw; }
            }
            int bw = maxX - minX + 1;
            int bh = maxY - minY + 1;
            if (count >= minArea && count >= bw * bh * .42f && bw >= 5 && bh >= 5 && bw <= sw / 3 && bh <= sh / 3
                    && bw <= bh * 2.2f && bh <= bw * 2.2f) {
                float fullCx = left + ((minX + maxX) * 0.5f) * stride;
                float fullCy = top + ((minY + maxY) * 0.5f) * stride;
                tiles.add(new Tile(fullCx, fullCy, bw * stride, bh * stride));
            }
        }
        if (tiles.size() < 4) {
            return new GridResult(List.of(), Map.of(), Map.of());
        }

        int[] ws = new int[tiles.size()];
        int[] hs = new int[tiles.size()];
        for (int i = 0; i < tiles.size(); i++) {
            ws[i] = tiles.get(i).w();
            hs[i] = tiles.get(i).h();
        }
        Arrays.sort(ws);
        Arrays.sort(hs);
        float seatW = ws[ws.length / 2];
        float seatH = hs[hs.length / 2];
        // 确认栏上沿可能遮住最后一排。边缘残块不能为同一行的空座提供定位依据。
        tiles.removeIf(t -> t.w < .65f * seatW || t.w > 1.45f * seatW
                || t.h < .65f * seatH || t.h > 1.45f * seatH
                || (t.h < .82f * seatH && Math.min(t.cy - top, bottom - t.cy) < 2.5f * seatH));
        if (tiles.size() < 4) return new GridResult(List.of(), Map.of(), Map.of());

        float[] cols = clusterCenters(tiles, true, seatW * 0.45f);
        float[] rows = clusterCenters(tiles, false, seatH * 0.45f);
        if (cols.length < 2 || rows.length < 1) {
            return new GridResult(List.of(), Map.of(), Map.of());
        }

        boolean[][] occupied = new boolean[rows.length][cols.length];
        Map<String, SeatLogic.Box> occupiedSample = new LinkedHashMap<>();
        List<SeatPreference.Position> allPositions = new ArrayList<>();
        for (Tile t : tiles) {
            int ci = nearest(cols, t.cx());
            int ri = nearest(rows, t.cy());
            if (Math.abs(cols[ci] - t.cx()) <= seatW * 0.55f && Math.abs(rows[ri] - t.cy()) <= seatH * 0.55f) {
                if (!occupied[ri][ci]) {
                    occupied[ri][ci] = true;
                    String key = ri + "_" + ci;
                    SeatLogic.Box box = centeredBox(cols[ci], rows[ri], seatW, seatH, left, top, right, bottom);
                    allPositions.add(new SeatPreference.Position(key, cols[ci] + offsetX, rows[ri] + offsetY, seatW, seatH));
                    occupiedSample.put(key, offset(box, offsetX, offsetY));
                }
            }
        }

        Map<String, SeatLogic.Box> vacant = new LinkedHashMap<>();
        for (int ri = 0; ri < rows.length; ri++) {
            for (int ci = 0; ci < cols.length; ci++) {
                if (occupied[ri][ci]) continue;
                boolean hasRowNeighbor = (ci > 0 && occupied[ri][ci - 1])
                        || (ci + 1 < cols.length && occupied[ri][ci + 1]);
                boolean hasColNeighbor = (ri > 0 && occupied[ri - 1][ci])
                        || (ri + 1 < rows.length && occupied[ri + 1][ci]);
                if (!hasRowNeighbor && !hasColNeighbor) continue;
                SeatLogic.Box box = centeredBox(cols[ci], rows[ri], seatW, seatH, left, top, right, bottom);
                if (looksWhiteVacantSeat(pixels, width, box)) {
                    String key = ri + "_" + ci;
                    vacant.put(key, offset(box, offsetX, offsetY));
                    allPositions.add(new SeatPreference.Position(key, cols[ci] + offsetX, rows[ri] + offsetY, seatW, seatH));
                }
            }
        }
        return new GridResult(allPositions, vacant, occupiedSample);
    }

    private static SeatLogic.Box offset(SeatLogic.Box box, int x, int y) {
        if (x == 0 && y == 0) return box;
        return new SeatLogic.Box(box.left() + x, box.top() + y, box.right() + x, box.bottom() + y);
    }

    static boolean isSeatSelectedGreen(IntBinaryOperator pixel, SeatLogic.Box box) {
        int w = box.right() - box.left();
        int h = box.bottom() - box.top();
        if (w < 4 || h < 4) return false;
        int green = 0, total = 0;
        int stepX = Math.max(1, w / 10);
        int stepY = Math.max(1, h / 10);
        for (int y = box.top(); y < box.bottom(); y += stepY) {
            for (int x = box.left(); x < box.right(); x += stepX) {
                int c = pixel.applyAsInt(x, y);
                int r = (c >> 16) & 255, g = (c >> 8) & 255, b = c & 255;
                if (g >= 140 && g - r >= 35 && g - b >= 15) green++;
                total++;
            }
        }
        return total > 0 && green >= total * 0.22;
    }

    static boolean isConfirmBlue(IntBinaryOperator pixel, SeatLogic.Box box) {
        int w = box.right() - box.left();
        int h = box.bottom() - box.top();
        if (w < 8 || h < 8) return false;
        int blue = 0, total = 0;
        int stepX = Math.max(1, w / 16);
        int stepY = Math.max(1, h / 8);
        for (int y = box.top(); y < box.bottom(); y += stepY) {
            for (int x = box.left(); x < box.right(); x += stepX) {
                int c = pixel.applyAsInt(x, y);
                int r = (c >> 16) & 255, g = (c >> 8) & 255, b = c & 255;
                if (b >= 190 && g >= 100 && b - r >= 70) blue++;
                total++;
            }
        }
        return total > 0 && blue >= total * 0.35;
    }

    private static boolean isColoredSeat(int color) {
        int r = (color >> 16) & 255, g = (color >> 8) & 255, b = color & 255;
        boolean red = r > 195 && g < 135 && b < 135;
        boolean orange = r > 215 && g >= 120 && g <= 195 && b < 110;
        boolean green = g > 140 && g - r > 35 && g - b > 15;
        return red || orange || green;
    }

    private static boolean looksWhiteVacantSeat(int[] pixels, int width, SeatLogic.Box box) {
        int w = box.right() - box.left();
        int h = box.bottom() - box.top();
        if (w < 6 || h < 6) return false;
        int light = 0, ink = 0, centerInk = 0, sat = 0, total = 0;
        int stepY = Math.max(1, h / 14);
        int stepX = Math.max(1, w / 14);
        for (int y = box.top(); y < box.bottom(); y += stepY) {
            int rowOff = y * width;
            for (int x = box.left(); x < box.right(); x += stepX) {
                int c = pixels[rowOff + x];
                int r = (c >> 16) & 255, g = (c >> 8) & 255, b = c & 255;
                int min = Math.min(r, Math.min(g, b));
                int max = Math.max(r, Math.max(g, b));
                if (min >= 242) light++;
                if (max < 215 && max - min < 40) {
                    ink++;
                    if (Math.abs(x * 2 - box.left() - box.right()) <= w * .65f
                            && Math.abs(y * 2 - box.top() - box.bottom()) <= h * .60f) centerInk++;
                }
                if (max - min > 38) sat++;
                total++;
            }
        }
        return total > 0 && light > total * .56 && ink > total * .012 && centerInk >= Math.max(1, ink * .35)
                && sat < total * .10;
    }

    private static float[] clusterCenters(List<Tile> tiles, boolean xAxis, float tolerance) {
        float[] vals = new float[tiles.size()];
        for (int i = 0; i < tiles.size(); i++) vals[i] = xAxis ? tiles.get(i).cx() : tiles.get(i).cy();
        Arrays.sort(vals);
        List<Float> centers = new ArrayList<>();
        int start = 0;
        for (int i = 1; i <= vals.length; i++) {
            if (i == vals.length || vals[i] - vals[i - 1] > tolerance) {
                int count = i - start;
                if (count >= 2 || vals.length < 8) {
                    centers.add(vals[start + count / 2]);
                }
                start = i;
            }
        }
        float[] out = new float[centers.size()];
        for (int i = 0; i < centers.size(); i++) out[i] = centers.get(i);
        return out;
    }

    private static int nearest(float[] centers, float value) {
        int best = 0;
        float bestDist = Math.abs(centers[0] - value);
        for (int i = 1; i < centers.length; i++) {
            float d = Math.abs(centers[i] - value);
            if (d < bestDist) {
                bestDist = d;
                best = i;
            }
        }
        return best;
    }

    private static SeatLogic.Box centeredBox(float cx, float cy, float w, float h,
                                             int minX, int minY, int maxX, int maxY) {
        int l = Math.max(minX, Math.round(cx - w * 0.46f));
        int t = Math.max(minY, Math.round(cy - h * 0.46f));
        int r = Math.min(maxX, Math.round(cx + w * 0.46f));
        int b = Math.min(maxY, Math.round(cy + h * 0.46f));
        return new SeatLogic.Box(l, t, Math.max(l + 1, r), Math.max(t + 1, b));
    }

    private VisualSeatMap() {}
}
