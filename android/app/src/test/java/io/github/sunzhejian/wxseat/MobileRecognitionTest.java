package io.github.sunzhejian.wxseat;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

public class MobileRecognitionTest {
    private static final SeatLogic.Box WINDOW = new SeatLogic.Box(40, 80, 760, 1000);

    private static RosterRefresh.Label label(String text, int l, int t, int r, int b) {
        return new RosterRefresh.Label(text, new SeatLogic.Box(l, t, r, b));
    }

    private static VisualSeatMap.Controls map(String room, String refresh, String selection) {
        return VisualSeatMap.identifyControls(RosterRefresh.joinControls(List.of(
                label("く返回", 88, 300, 174, 322),
                label(room, 310, 299, 487, 323),
                label(refresh, 650, 300, 725, 322),
                label(selection, 328, 355, 468, 385),
                label("有人 暂离 可选", 125, 403, 691, 425),
                label("确认", 330, 819, 395, 850),
                label("选座", 402, 821, 469, 848))), WINDOW);
    }

    @Test public void shortWindowWithOffsetAndArrowsUsesLocalControls() {
        var map = map("423自习室", "刷新い", "请选择座位");
        assertNotNull(map);
        assertEquals("423自习室", map.roomName());
        assertEquals("", map.selectedSeat());
        assertEquals(88, map.back().left());
        assertEquals(40, map.mapArea().left());
        assertTrue(map.mapArea().top() > 425);
        assertTrue(map.mapArea().bottom() < 819);
        assertEquals(new SeatLogic.Box(330, 819, 469, 850), map.confirm());
    }

    @Test public void selectionRequiresSameRoomAndRejectsDescriptiveText() {
        var initial = map("423自习室", "刷新", "请选择座位");
        var next = map("423自习室", "刷新", "已选 162 号");
        assertTrue(initial.sameMap(next));
        assertEquals("162", next.selectedSeat());
        assertFalse(initial.sameMap(map("524自习室", "刷新", "162号")));
        assertFalse(initial.sameMap(map("", "刷新", "162号")));
        assertNull(map("423自习室", "刷新失败", "请选择座位"));
    }

    @Test public void unrelatedFragmentsDoNotProduceControl() {
        var parts = List.of(label("确认", 2, 10, 40, 29), label("选座", 110, 10, 150, 29),
                label("选座", 41, 50, 90, 69));
        assertEquals(parts, RosterRefresh.joinControls(parts));
    }

    @Test public void templateRequiresSameWindowHeadingAndClearMap() {
        var initial = map("423自习室", "刷新", "请选择座位");
        var template = new VisualSeatMap.Template(initial, (x,y) -> 0xffffffff);
        assertTrue(template.matches(WINDOW, (x,y) -> 0xffffffff, false));
        assertFalse(template.matches(new SeatLogic.Box(0, 0, 720, 920), (x,y) -> 0xffffffff, false));
        assertFalse(template.matches(WINDOW, (x,y) -> y >= 299 && y < 323 ? 0xff000000 : 0xffffffff, true));
        assertFalse(template.matches(WINDOW, (x,y) -> y >= 355 && y < 385 ? 0xff000000 : 0xffffffff, false));
        assertTrue(template.matches(WINDOW, (x,y) -> y >= 355 && y < 385 ? 0xff000000 : 0xffffffff, true));
        assertFalse(template.matches(WINDOW, (x,y) -> y > 540 && y < 595 ? 0xff121212 : 0xffffffff, true));
    }

    @Test public void blueLinesBannersAndClippedRowsDoNotCountAsVacancies() {
        var rows = RosterRefresh.findVacantRows(WINDOW, 200, 860, (x,y) -> {
            assertTrue(x >= 40 && x < 760 && y >= 200 && y < 860);
            boolean clipped = y < 215 || y > 845;
            boolean banner = y >= 460 && y < 503;
            boolean line = x == 620 && y > 335 && y <= 360;
            boolean smallDigit = x >= 635 && x < 640 && y >= 750 && y < 774;
            return clipped || banner || line || smallDigit ? 0xff2887ee : 0xffffffff;
        });
        assertEquals(1, rows.size());
        assertEquals(762, (rows.get(0).top() + rows.get(0).bottom()) / 2);
    }

    @Test public void compressedFooterWithMisreadRulesStillNeedsAllTabsAndHeading() {
        var tabs = List.of(label("首页", 112, 823, 150, 848), label("选座", 292, 823, 330, 848),
                label("现则", 471, 823, 510, 848), label("我的", 651, 823, 690, 848),
                label("默认分组", 64, 261, 162, 295));
        var active = RosterRefresh.identify(tabs, WINDOW, (x,y) -> x >= 292 && x <= 330 ? 0xff2f93fa : 0xffffffff);
        assertNotNull(active);
        assertEquals(RosterRefresh.Tab.ROOMS, active.active());
        assertTrue(active.tapTarget().bottom() < 823);
        assertNull(RosterRefresh.identify(tabs.subList(0, 4), WINDOW,
                (x,y) -> x >= 292 && x <= 330 ? 0xff2f93fa : 0xffffffff));
    }

    @Test public void faintMissingFooterTabsInferSymmetricallyOnlyWithStrongAnchor() {
        // 模拟底栏极浅灰文字漏识别「规则」和「我的」，但有「默认分组」且「选座」图标为蓝色。
        var partial = List.of(
                label("首页", 112, 980, 148, 994),
                label("选座", 292, 980, 328, 994),
                label("默认分组", 64, 210, 162, 240));
        var inferred = RosterRefresh.identify(partial, WINDOW,
                (x, y) -> x >= 292 && x <= 328 ? 0xff2f93fa : 0xffffffff);
        assertNotNull(inferred);
        assertEquals(RosterRefresh.Tab.ROOMS, inferred.active());
        assertEquals(4, inferred.tabs().size());
        assertTrue(inferred.tapTarget().left() >= 110 && inferred.tapTarget().right() <= 150);
        // 缺少明确页面锚点时不得补齐底栏，避免误判其他页面。
        assertNull(RosterRefresh.identify(partial.subList(0, 2), WINDOW,
                (x, y) -> x >= 292 && x <= 328 ? 0xff2f93fa : 0xffffffff));
        // 只有一个底栏标签时也不得补齐。
        assertNull(RosterRefresh.identify(List.of(partial.get(1), partial.get(2)), WINDOW,
                (x, y) -> x >= 292 && x <= 328 ? 0xff2f93fa : 0xffffffff));
    }

    @Test public void croppedGridKeepsScreenCoordinatesAndRejectsEmptyBorders() {
        int w = 240, h = 180;
        int[] pixels = new int[w * h];
        Arrays.fill(pixels, 0xffffffff);
        for (int y = 30; y <= 120; y += 30) {
            for (int x = 30; x <= 180; x += 30) {
                if (x == 90 && y == 60) {
                    fill(pixels, w, x - 5, y - 3, 10, 6, 0xff555555);
                } else if (x == 120 && y == 90) {
                    fill(pixels, w, x - 8, y - 8, 16, 1, 0xff444444);
                } else {
                    fill(pixels, w, x - 9, y - 9, 18, 18, 0xfff26363);
                }
            }
        }
        var result = VisualSeatMap.detectCrop(pixels, new SeatLogic.Box(175, 320, 415, 500));
        assertEquals(1, result.vacantBoxes().size());
        var box = result.vacantBoxes().values().iterator().next();
        assertEquals(265, (box.left() + box.right()) / 2, 1);
        assertEquals(380, (box.top() + box.bottom()) / 2, 1);
        assertTrue(result.occupiedSample().values().stream().allMatch(b -> b.top() >= 320 && b.left() >= 175));
    }

    @Test public void partiallyCoveredEdgeRowDoesNotIntroduceFalseVacancies() {
        int[] pixels = new int[150 * 130];
        Arrays.fill(pixels, 0xffffffff);
        for (int y : new int[]{15, 45, 75}) {
            for (int x : new int[]{15, 45, 75, 105}) fill(pixels, 150, x, y, 20, 20, 0xfff26363);
        }
        for (int x : new int[]{15, 45, 105}) fill(pixels, 150, x, 105, 20, 14, 0xfff26363);
        fill(pixels, 150, 82, 109, 6, 6, 0xff555555);
        var grid = VisualSeatMap.detectCrop(pixels, new SeatLogic.Box(0, 0, 150, 130));
        assertEquals(12, grid.allPositions().size());
        assertTrue(grid.vacantBoxes().isEmpty());
    }

    @Test public void staleBuffersAndSmallRegionsReturnNoCandidates() {
        assertTrue(VisualSeatMap.detectCrop(new int[30], WINDOW).vacantBoxes().isEmpty());
        assertTrue(VisualSeatMap.detectGrid(new int[2], 720, 920, WINDOW).vacantBoxes().isEmpty());
        assertTrue(VisualSeatMap.detectGrid(new int[400], 20, 20, WINDOW).vacantBoxes().isEmpty());
    }

    @Test public void activeReservationOrVerificationOverridesSuccessText() {
        assertEquals(SeatLogic.Feedback.PAUSE, SeatLogic.visualFeedback("请 输 入 验 证 码\n预约成功"));
        assertEquals(SeatLogic.Feedback.PAUSE, SeatLogic.visualFeedback("首页\n待签到"));
        assertEquals(SeatLogic.Feedback.WAIT, SeatLogic.visualFeedback("预约成功后请按时签到"));
        assertEquals(SeatLogic.Feedback.SUCCESS, SeatLogic.visualFeedback("预约成功！"));
        assertEquals(SeatLogic.Feedback.SUCCESS, SeatLogic.visualFeedback("待签到\n签到帮助\n去扫码"));
    }

    private static void fill(int[] image, int w, int x, int y, int width, int height, int color) {
        for (int j = y; j < y + height; j++) Arrays.fill(image, j * w + x, j * w + x + width, color);
    }
}
