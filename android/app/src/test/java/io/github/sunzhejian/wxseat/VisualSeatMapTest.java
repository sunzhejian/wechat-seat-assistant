package io.github.sunzhejian.wxseat;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

public class VisualSeatMapTest {
    @Test public void identifiesSeatMapButtonsAndAreaFromOcrLabels() {
        SeatLogic.Box win = new SeatLogic.Box(0, 0, 1080, 2400);
        List<RosterRefresh.Label> labels = List.of(
                new RosterRefresh.Label("< 返回", new SeatLogic.Box(40, 270, 180, 330)),
                new RosterRefresh.Label("423自习室", new SeatLogic.Box(420, 270, 660, 330)),
                new RosterRefresh.Label("刷新", new SeatLogic.Box(900, 270, 1020, 330)),
                new RosterRefresh.Label("请选择座位", new SeatLogic.Box(380, 400, 700, 460)),
                new RosterRefresh.Label("有人 暂离 监督 可选 已选 入口", new SeatLogic.Box(60, 500, 1020, 560)),
                new RosterRefresh.Label("确认选座", new SeatLogic.Box(120, 2220, 960, 2340))
        );
        VisualSeatMap.Controls controls = VisualSeatMap.identifyControls(labels, win);
        assertNotNull(controls);
        assertEquals("423自习室", controls.roomName());
        assertEquals(900, controls.refresh().left());
        assertEquals(2220, controls.confirm().top());
        assertTrue(controls.mapArea().top() >= 560);
        assertTrue(controls.mapArea().bottom() <= 2220);
    }

    @Test public void detectsSingleWhiteVacantSeatAndIgnoresGrayTempLeave() {
        int w = 360, h = 400;
        int[] pixels = new int[w * h];
        Arrays.fill(pixels, 0xffffffff);
        int red = 0xfff26363;
        int gray = 0xffdcdcdc;
        int ink = 0xff555555;
        int[] xs = {60, 90, 120, 150};
        int[] ys = {100, 140, 180, 220};
        // 全部画红色占用，除 (row=2, col=1) 为白色可选空座（内含深色座号），(row=1, col=2) 为灰色暂离。
        for (int ri = 0; ri < ys.length; ri++) {
            for (int ci = 0; ci < xs.length; ci++) {
                int x0 = xs[ci] - 9, y0 = ys[ri] - 9, x1 = xs[ci] + 9, y1 = ys[ri] + 9;
                if (ri == 2 && ci == 1) {
                    // 纯白底 + 中央模拟数字笔画
                    fillRect(pixels, w, x0 + 6, y0 + 5, x0 + 12, y0 + 13, ink);
                } else if (ri == 1 && ci == 2) {
                    fillRect(pixels, w, x0, y0, x1, y1, gray);
                    fillRect(pixels, w, x0 + 6, y0 + 5, x0 + 12, y0 + 13, ink);
                } else {
                    fillRect(pixels, w, x0, y0, x1, y1, red);
                }
            }
        }
        VisualSeatMap.GridResult grid = VisualSeatMap.detectGrid(pixels, w, h, new SeatLogic.Box(0, 60, w, 340));
        assertEquals(1, grid.vacantBoxes().size());
        SeatLogic.Box found = grid.vacantBoxes().values().iterator().next();
        int cx = (found.left() + found.right()) / 2;
        int cy = (found.top() + found.bottom()) / 2;
        assertTrue(Math.abs(cx - 90) <= 3);
        assertTrue(Math.abs(cy - 180) <= 3);
        assertFalse(VisualSeatMap.isSeatSelectedGreen((x, y) -> pixels[y * w + x], found));
        fillRect(pixels, w, found.left(), found.top(), found.right(), found.bottom(), 0xff43b872);
        assertTrue(VisualSeatMap.isSeatSelectedGreen((x, y) -> pixels[y * w + x], found));
    }

    @Test public void findsBlueVacantRoomRowsInRightColumn() {
        SeatLogic.Box win = new SeatLogic.Box(0, 0, 500, 1000);
        int blue = 0xff2f93fa;
        int gray = 0xffbbbbbb;
        List<SeatLogic.Box> rows = RosterRefresh.findVacantRows(win, 180, 900, (x, y) -> {
            // 2 行蓝色余位 + 1 行灰色已满
            if (x >= 400 && x <= 425 && ((y >= 240 && y <= 262) || (y >= 420 && y <= 442))) return blue;
            if (x >= 400 && x <= 440 && (y >= 330 && y <= 352)) return gray;
            return 0xffffffff;
        });
        assertEquals(2, rows.size());
        assertTrue(rows.get(0).top() <= 240 && rows.get(0).bottom() >= 262);
        assertTrue(rows.get(1).top() <= 420 && rows.get(1).bottom() >= 442);
    }

    private static void fillRect(int[] pixels, int width, int l, int t, int r, int b, int color) {
        for (int y = t; y < b; y++) {
            for (int x = l; x < r; x++) {
                pixels[y * width + x] = color;
            }
        }
    }
}
