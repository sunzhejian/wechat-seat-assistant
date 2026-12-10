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
        assertEquals(new RosterRefresh.Screen(RosterRefresh.Tab.ROOMS, HOME.box(), ROOMS.box(), GROUP.box()), active);
    }

    @Test public void identifiesHomeAndReturnsRoomsButtonFromTheVisibleFooter() {
        var active = RosterRefresh.identify(List.of(HOME, ROOMS, RULES, PROFILE, HOME_CONTENT), WINDOW, blue(55, 91));
        assertEquals(new RosterRefresh.Screen(RosterRefresh.Tab.HOME, HOME.box(), ROOMS.box(), HOME_CONTENT.box()), active);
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
