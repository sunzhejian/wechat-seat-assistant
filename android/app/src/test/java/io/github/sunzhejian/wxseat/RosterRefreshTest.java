package io.github.sunzhejian.wxseat;

import org.junit.Test;

import java.util.List;
import java.util.function.IntBinaryOperator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

public class RosterRefreshTest {
    private static final SeatLogic.Box WINDOW = new SeatLogic.Box(0, 0, 580, 1280);
    private static final RosterRefresh.Label HOME = label("首 页", 55, 1255, 91, 1278);
    private static final RosterRefresh.Label ROOMS = label("选座", 200, 1255, 237, 1278);
    private static final RosterRefresh.Label RULES = label("规则", 344, 1255, 381, 1278);
    private static final RosterRefresh.Label PROFILE = label("我的", 490, 1255, 528, 1278);
    private static final RosterRefresh.Label GROUP = label("默认分组", 27, 153, 117, 178);
    private static final RosterRefresh.Label HOME_CONTENT = label("明日预约", 30, 432, 136, 466);

    @Test public void identifiesRoomsAndReturnsHomeButtonFromTheVisibleFooter() {
        var active = RosterRefresh.identify(List.of(HOME, ROOMS, RULES, PROFILE, GROUP), WINDOW, blue(200, 237));
        assertEquals(RosterRefresh.Tab.ROOMS, active.active());
        assertEquals(HOME.box(), active.destination());
        // 点击目标应上移到图标中心区域，避开最底端手势条。
        var tap = active.tapTarget();
        assertEquals(HOME.box().left(), tap.left());
        assertEquals(HOME.box().right(), tap.right());
        org.junit.Assert.assertTrue(tap.bottom() <= HOME.box().top());
        org.junit.Assert.assertTrue(tap.top() >= WINDOW.top());
    }

    @Test public void identifiesHomeAndReturnsRoomsButtonFromTheVisibleFooter() {
        var active = RosterRefresh.identify(List.of(HOME, ROOMS, RULES, PROFILE, HOME_CONTENT), WINDOW, blue(55, 91));
        assertEquals(RosterRefresh.Tab.HOME, active.active());
        assertEquals(ROOMS.box(), active.destination());
    }

    @Test public void followsTabColorChangeAndSmallShiftOnlyAfterGroupHeadingDisappears() {
        var labels = List.of(HOME, ROOMS, RULES, PROFILE, GROUP);
        var rooms = frame(1, true);
        var reference = RosterRefresh.identify(labels, WINDOW, rooms);
        var pattern = new RosterRefresh.Pattern(reference, WINDOW, rooms);
        assertEquals(reference, pattern.match(WINDOW, rooms));
        // 模拟 WebView 1px 纵移后仍能稳定匹配，不会反复退回 OCR 或超时。
        IntBinaryOperator shiftedRooms = (x, y) -> rooms.applyAsInt(x, Math.max(0, y - 1));
        assertEquals(reference, pattern.match(WINDOW, shiftedRooms));
        assertEquals(ROOMS.box(), pattern.match(WINDOW, frame(0, false)).destination());
        assertNull(pattern.match(WINDOW, frame(0, true)));
        assertNull(pattern.match(WINDOW, frame(1, false)));
        assertNull(pattern.match(WINDOW, frame(2, false)));
        assertNull(pattern.match(new SeatLogic.Box(0, 0, 720, 1280), rooms));
        assertNull(pattern.match(WINDOW, (x, y) -> x > 480 ? 0xffffffff : rooms.applyAsInt(x, y)));
        assertNull(pattern.match(WINDOW, (x, y) -> 0xffffffff));
    }

    @Test public void homePatternCanAlsoTransitionBackToRooms() {
        var labels = List.of(HOME, ROOMS, RULES, PROFILE, HOME_CONTENT);
        var home = homeFrame(0, true);
        var reference = RosterRefresh.identify(labels, WINDOW, home);
        var pattern = new RosterRefresh.Pattern(reference, WINDOW, home);
        assertEquals(RosterRefresh.Tab.ROOMS, pattern.match(WINDOW, homeFrame(1, false)).active());
        assertNull(pattern.match(WINDOW, homeFrame(1, true)));
    }

    private static IntBinaryOperator homeFrame(int highlighted, boolean hasHomeContent) {
        return (x, y) -> {
            if ((x / 5 + y / 4) % 2 == 0) return 0xffffffff;
            if (y >= 1220) return x / 145 == highlighted ? 0xff2f93fa : 0xffbbbbbb;
            return hasHomeContent && y >= 430 && y <= 470 ? 0xff333333 : 0xffffffff;
        };
    }

    @Test public void rejectsLabelsOutsideTheVisibleWindow() {
        var clipped = label("我的", 490, 1255, 528, 1282);
        assertNull(RosterRefresh.identify(List.of(HOME, ROOMS, RULES, clipped, GROUP), WINDOW, blue(200, 237)));
    }

    private static IntBinaryOperator frame(int highlighted, boolean group) {
        return (x, y) -> {
            if ((x / 5 + y / 4) % 2 == 0) return 0xffffffff;
            if (y >= 1220) return x / 145 == highlighted ? 0xff2f93fa : 0xffbbbbbb;
            return group && y < 180 ? 0xff2f93fa : 0xffffffff;
        };
    }

    @Test public void requiresMatchingContentAndExactlyOneActiveTab() {
        var list = List.of(HOME, ROOMS, RULES, PROFILE, GROUP);
        assertNull(RosterRefresh.identify(list, WINDOW, blue(55, 91)));
        assertNull(RosterRefresh.identify(list, WINDOW, blue(55, 237)));
        assertNull(RosterRefresh.identify(List.of(HOME, ROOMS, RULES, PROFILE), WINDOW, blue(200, 237)));
    }

    private static IntBinaryOperator blue(int left, int right) {
        return (x, y) -> x >= left && x < right && y >= 1220 ? 0xff2f93fa : 0xffc2c2c2;
    }

    private static RosterRefresh.Label label(String text, int left, int top, int right, int bottom) {
        return new RosterRefresh.Label(text, new SeatLogic.Box(left, top, right, bottom));
    }
}
