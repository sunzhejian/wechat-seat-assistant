package io.github.sunzhejian.wxseat;

import org.junit.Before;
import org.junit.Test;

import java.util.Arrays;

import static org.junit.Assert.*;

public class VisualPageTest {
    private static final int W = VisualPage.WIDTH, H = 794;
    private static final SeatLogic.Box WINDOW = new SeatLogic.Box(27, 91, 1251, 2791);
    private static final int WHITE = 0xffffffff, BLUE = 0xff548fee, GRAY = 0xffc9c9c9;
    private static final int DARK = 0xff303030, RED = 0xffdf7774;
    private final int[] pixels = new int[W * H];
    private final VisualPage page = new VisualPage(pixels, H, WINDOW);

    @Before public void clean() {
        Arrays.fill(pixels, WHITE);
    }

    private void draw(int x, int y, int w, int h, int color) {
        for (int row = y; row < y + h; row++) {
            Arrays.fill(pixels, row * W + x, row * W + x + w, color);
        }
    }

    private void roster(int selected) {
        draw(16, 96, 58, 14, BLUE);
        draw(27, 125, 36, 2, BLUE);
        for (int i = 0; i < 9; i++) {
            draw(18, 151 + 68 * i, 92, 13, DARK);
            draw(18, 180 + 68 * i, 140, 10, GRAY);
        }
        for (int i = 0; i < 4; i++) {
            int x = i * 90 + 45, color = i == selected ? BLUE : GRAY;
            draw(x - 8, 756, 16, 17, color);
            draw(x - 10, 780, 20, 10, color);
        }
    }

    private void map() {
        draw(25, 93, 34, 11, GRAY);
        draw(149, 92, 68, 13, DARK);
        draw(307, 94, 35, 10, BLUE);
        draw(137, 136, 85, 14, BLUE);
        draw(18, 171, 12, 12, RED);
        draw(74, 171, 12, 12, GRAY);
        draw(131, 171, 12, 12, 0xfff2a45a);
        draw(244, 171, 12, 12, 0xff64ad71);
        for (int i = 0; i < 20; i++) draw(32, 198 + i * 22, 40, 10, RED);
        draw(32, 737, 296, 49, BLUE);
        draw(153, 757, 55, 10, 0xffc0d9f9);
        draw(346, 124, 14, 64, GRAY);
    }

    @Test public void recognizesRowsAndFooterWithoutTextOrVacancyDigits() {
        roster(1);
        var result = page.roster();
        assertNotNull(result);
        assertEquals(RosterRefresh.Tab.ROOMS, result.active());
        assertEquals(4, result.tabs().size());
        var target = result.tapTarget();
        assertEquals(180, (target.left() + target.right()) / 2, 2);
        assertTrue(target.top() > WINDOW.top() + 2500);
        assertNull(page.map());
    }

    @Test public void partialOrWrongFooterIsNotAList() {
        roster(0);
        assertNull(page.roster());
        roster(1);
        draw(299, 750, 42, 44, WHITE);
        assertNull(page.roster());
        roster(1);
        draw(18, 150, 150, 600, WHITE);
        assertNull(page.roster());
    }

    @Test public void onlyMatchedAvailabilityLinesAreTappable() {
        roster(1);
        var screen = page.roster();
        assertTrue(page.vacantRows(screen).isEmpty());
        draw(283, 161, 18, 13, BLUE);
        draw(292, 229, 5, 13, BLUE);
        draw(282, 198, 14, 10, BLUE); // unrelated blue label between the two rooms
        var rows = page.vacantRows(screen);
        assertEquals(2, rows.size());
        assertEquals(91 + 167.5 * 2700 / H, (rows.get(0).top() + rows.get(0).bottom()) / 2., 1);
        assertEquals(91 + 235.5 * 2700 / H, (rows.get(1).top() + rows.get(1).bottom()) / 2., 1);
        assertTrue(rows.get(0).left() > WINDOW.left() && rows.get(0).right() < WINDOW.right());
    }

    @Test public void cachedFooterCannotAuthorizeMissingOrObscuredRoom() {
        roster(1);
        var cached = page.roster();
        draw(283, 161, 18, 13, BLUE);
        assertEquals(1, page.vacantRows(cached).size());
        draw(18, 180, 140, 10, WHITE);
        assertTrue(page.vacantRows(cached).isEmpty());
        roster(1);
        draw(18, 151, 92, 13, WHITE);
        assertTrue(page.vacantRows(cached).isEmpty());
        roster(1);
        draw(0, 0, 7, H, GRAY);
        assertTrue(page.vacantRows(cached).isEmpty());
    }

    @Test public void repeatedDigitFragmentsProduceAtMostOneTapPerRoom() {
        roster(1);
        draw(283, 156, 12, 6, BLUE);
        draw(283, 168, 12, 6, BLUE);
        assertEquals(1, page.vacantRows(page.roster()).size());
    }

    @Test public void mapCoordinatesIncludeTheWindowOffsetAndDoNotInventText() {
        map();
        var controls = page.map();
        assertNotNull(controls);
        assertEquals("", controls.roomName());
        assertEquals("", controls.selectedSeat());
        assertEquals(1071, controls.refresh().left(), 2);
        assertEquals(2597, controls.confirm().top(), 2);
        assertTrue(controls.mapArea().top() > WINDOW.top() + 620);
        assertTrue(controls.mapArea().bottom() < controls.confirm().top());
        assertNull(page.roster());
    }

    @Test public void rejectsMissingLegendOrConfirmationOrPreselectedPrompt() {
        map();
        draw(130, 170, 15, 15, WHITE);
        assertNull(page.map());
        map();
        draw(0, 730, W, 64, WHITE);
        assertNull(page.map());
        map();
        draw(137, 136, 85, 14, WHITE);
        draw(162, 136, 36, 14, BLUE);
        assertNull(page.map());
    }

    @Test public void dimmedWindowsAreNotActionable() {
        assertNull(page.map());
        assertNull(page.roster());
        map();
        draw(0, 0, 7, H, GRAY);
        assertNull(page.map());
        clean();
        roster(1);
        draw(0, 0, 7, H, GRAY);
        assertNull(page.roster());
    }

    @Test public void titleChangeInvalidatesAnUnnamedMap() {
        map();
        var template = new VisualSeatMap.Template(page.map(), (x,y) -> WHITE);
        assertFalse(template.sameTitle(WINDOW, (x,y) -> x > 560 && x < 730 ? DARK : WHITE));
        assertFalse(template.matches(WINDOW, (x,y) -> x > 560 && x < 730 ? DARK : WHITE, true));
    }
}
