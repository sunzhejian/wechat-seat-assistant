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
            String roomName) {}

    record GridResult(
            List<SeatPreference.Position> allPositions,
            Map<String, SeatLogic.Box> vacantBoxes,
            Map<String, SeatLogic.Box> occupiedSample) {}

    private record Tile(float cx, float cy, int w, int h) {}

    static Controls identifyControls(List<RosterRefresh.Label> labels, SeatLogic.Box window) {
        int width = window.right() - window.left();
        int height = window.bottom() - window.top();
        if (width <= 0 || height <= 0) return null;
        SeatLogic.Box back = null, refresh = null, confirm = null, legend = null;
        String roomName = "";
        for (RosterRefresh.Label label : labels) {
            SeatLogic.Box box = label.box();
            int cx = (box.left() + box.right()) / 2;
            int cy = (box.top() + box.bottom()) / 2;
            float xr = (float) (cx - window.left()) / width;
            float yr = (float) (cy - window.top()) / height;
            String text = SeatLogic.controlLabel(label.text());
            if (text.isEmpty()) continue;
            if (yr > .07f && yr < .22f) {
                if (xr < .28f && text.contains("返回")) {
                    back = box;
                } else if (xr > .72f && text.contains("刷新")) {
                    refresh = box;
                } else if (roomName.isEmpty()) {
                    String candidate = RoomRoster.roomName(text);
                    if (!candidate.isEmpty()) roomName = candidate;
                }
            }
            if (yr > .14f && yr < .32f && (text.contains("请选择座位")
                    || text.contains("有人") || text.contains("可选") || text.contains("已选"))) {
                if (legend == null || box.bottom() > legend.bottom()) legend = box;
            }
            if (yr > .84f && yr < 1.0f && text.contains("确认选座")) {
                confirm = box;
            }
        }
        if (refresh == null || confirm == null) return null;
        int top = legend != null
                ? Math.max(refresh.bottom() + Math.round(height * .02f), legend.bottom() + Math.round(height * .01f))
                : refresh.bottom() + Math.round(height * .10f);
        int bottom = confirm.top() - Math.round(height * .01f);
        if (bottom - top < height * .25f) return null;
        SeatLogic.Box mapArea = new SeatLogic.Box(window.left(), top, window.right(), bottom);
        return new Controls(back, refresh, confirm, mapArea, window, roomName);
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
        int regionW = right - left;
        int regionH = bottom - top;
        if (regionW < 40 || regionH < 60) {
            return new GridResult(List.of(), Map.of(), Map.of());
        }

        // 下采样到 ~480px 宽，兼顾 2K 屏毫秒级性能与单座清晰度。
        int stride = Math.max(1, regionW / 480);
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

        boolean[] visited = new boolean[sw * sh];
        int[] stack = new int[sw * sh];
        List<Tile> tiles = new ArrayList<>();
        int minArea = stride == 1 ? 20 : 14;
        for (int i = 0; i < colored.length; i++) {
            if (!colored[i] || visited[i]) continue;
            int sp = 0;
            stack[sp++] = i;
            visited[i] = true;
            int minX = sw, maxX = -1, minY = sh, maxY = -1, count = 0;
            while (sp > 0) {
                int cur = stack[--sp];
                int cx = cur % sw, cy = cur / sw;
                count++;
                if (cx < minX) minX = cx;
                if (cx > maxX) maxX = cx;
                if (cy < minY) minY = cy;
                if (cy > maxY) maxY = cy;
                if (cx > 0 && colored[cur - 1] && !visited[cur - 1]) { visited[cur - 1] = true; stack[sp++] = cur - 1; }
                if (cx + 1 < sw && colored[cur + 1] && !visited[cur + 1]) { visited[cur + 1] = true; stack[sp++] = cur + 1; }
                if (cy > 0 && colored[cur - sw] && !visited[cur - sw]) { visited[cur - sw] = true; stack[sp++] = cur - sw; }
                if (cy + 1 < sh && colored[cur + sw] && !visited[cur + sw]) { visited[cur + sw] = true; stack[sp++] = cur + sw; }
            }
            int bw = maxX - minX + 1;
            int bh = maxY - minY + 1;
            if (count >= minArea && bw >= 5 && bh >= 5 && bw <= sw / 3 && bh <= sh / 3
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
                    allPositions.add(new SeatPreference.Position(key, cols[ci], rows[ri], seatW, seatH));
                    if (occupiedSample.size() < 24) occupiedSample.put(key, box);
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
                    vacant.put(key, box);
                    allPositions.add(new SeatPreference.Position(key, cols[ci], rows[ri], seatW, seatH));
                }
            }
        }
        return new GridResult(allPositions, vacant, occupiedSample);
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
        int light = 0, ink = 0, sat = 0, total = 0;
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
                if (max < 215) ink++;
                if (max - min > 38) sat++;
                total++;
            }
        }
        return total > 0 && light > total * 0.52 && ink > total * 0.014 && sat < total * 0.14;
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
