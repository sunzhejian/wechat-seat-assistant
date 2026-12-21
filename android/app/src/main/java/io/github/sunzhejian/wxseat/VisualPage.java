package io.github.sunzhejian.wxseat;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntPredicate;

/**
 * Recognizes the Traceint layout from a reduced copy of the current WeChat window.
 * Search regions are relative to the window. Every target comes from visible ink.
 * This detector never supplies a room name, seat number or booking result.
 */
final class VisualPage {
    static final int WIDTH = 360;
    private final int[] pixels;
    private final int height;
    private final SeatLogic.Box window;

    private static final IntPredicate BLUE = c -> b(c) >= 145 && b(c) - r(c) >= 48 && b(c) - g(c) >= 20;
    private static final IntPredicate GRAY = c -> r(c) >= 110 && r(c) <= 229 && Math.abs(r(c) - b(c)) < 22
            && Math.abs(g(c) - r(c)) < 22;
    private static final IntPredicate DARK = c -> Math.max(r(c), Math.max(g(c), b(c))) < 142;
    private static final IntPredicate RED = c -> r(c) >= 180 && r(c) - g(c) > 55 && Math.abs(g(c) - b(c)) < 32;
    private static final IntPredicate ORANGE = c -> r(c) >= 200 && r(c) - g(c) > 35 && g(c) - b(c) > 42;
    private static final IntPredicate GREEN = c -> g(c) >= 125 && g(c) - r(c) >= 35 && g(c) - b(c) >= 15;
    // Downsampling blends thin white text into the blue button.
    private static final IntPredicate BUTTON_TEXT = c -> r(c) >= 185 && g(c) >= 196 && b(c) >= 215;

    private static int r(int c) { return c >> 16 & 255; }
    private static int g(int c) { return c >> 8 & 255; }
    private static int b(int c) { return c & 255; }

    VisualPage(int[] pixels, int height, SeatLogic.Box window) {
        this.pixels = pixels;
        this.height = height;
        this.window = window;
    }

    // A row band records the actual extents of connected lines of the same color.
    private record Band(int l, int t, int r, int b) {
        int width() { return r - l; }
        int height() { return b - t; }
        int cx() { return (l + r) / 2; }
        int cy() { return (t + b) / 2; }
    }

    private SeatLogic.Box box(Band band) {
        float sx = (window.right() - window.left()) / (float) WIDTH;
        float sy = (window.bottom() - window.top()) / (float) height;
        return new SeatLogic.Box(window.left() + Math.round(band.l * sx), window.top() + Math.round(band.t * sy),
                window.left() + Math.round(band.r * sx), window.top() + Math.round(band.b * sy));
    }

    private List<Band> bands(IntPredicate match, int left, int right, int top, int bottom, int minimum) {
        List<Band> result = new ArrayList<>();
        int l = right, r = left, first = -1, last = -1;
        int end = Math.min(height, bottom);
        for (int y = Math.max(0, top); y <= end; y++) {
            int count = 0, start = right, stop = left;
            if (y < end) {
                for (int x = left; x < right; x++) {
                    if (match.test(pixels[y * WIDTH + x])) {
                        count++;
                        start = Math.min(x, start);
                        stop = x + 1;
                    }
                }
            }
            if (count >= minimum) {
                if (first < 0) first = y;
                last = y;
                l = Math.min(l, start);
                r = Math.max(r, stop);
            } else if (first >= 0 && (y == end || y > last + 1)) {
                result.add(new Band(l, first, r, last + 1));
                l = right;
                r = left;
                first = -1;
            }
        }
        return result;
    }

    private int count(IntPredicate match, int left, int right, int top, int bottom) {
        int found = 0;
        for (int y = Math.max(0, top); y < Math.min(bottom, height); y++) {
            for (int x = left; x < right; x++) {
                if (match.test(pixels[y * WIDTH + x])) found++;
            }
        }
        return found;
    }

    RosterRefresh.Screen roster() {
        if (!lightBackground()) return null;
        // The second footer icon is filled blue. Require the other three gray icons
        // and all four captions on a common baseline, even if OCR missed every word.
        for (Band icon : bands(BLUE, 110, 160, height * 4 / 5, height, 5)) {
            if (Math.abs(icon.cx() - 135) > 4 || icon.width() < 10 || icon.width() > 24
                    || icon.height() < 10 || icon.height() > 25 || icon.b + 7 >= height) continue;
            List<SeatLogic.Box> tabs = new ArrayList<>();
            int baseline = -1;
            for (int i = 0; i < 4; i++) {
                int x = 45 + 90 * i;
                IntPredicate color = i == 1 ? BLUE : GRAY;
                if (count(color, x - 12, x + 12, icon.t, icon.b) < 18
                        || (i != 1 && count(BLUE, x - 12, x + 12, icon.t, icon.b) > 4)) break;
                Band label = null;
                for (Band part : bands(color, x - 21, x + 21, icon.b + 1, icon.b + 24, 2)) {
                    if (Math.abs(part.cx() - x) <= 4 && part.width() >= 13 && part.width() <= 36
                            && part.height() >= 6 && part.height() <= 17) {
                        label = part;
                        break;
                    }
                }
                if (label == null || (baseline >= 0 && Math.abs(label.cy() - baseline) > 3)) break;
                baseline = label.cy();
                tabs.add(box(label));
            }
            if (tabs.size() != 4) continue;
            for (Band title : bands(BLUE, 5, 85, height / 22, height * 2 / 5, 5)) {
                if (title.width() < 40 || title.width() > 76 || title.height() < 9 || title.height() > 22
                        || count(BLUE, title.l, title.r, title.b + 2, title.b + 25) < 20) continue;
                if (roomTitles(title.b + 12, icon.t - 10).size() >= 3) return new RosterRefresh.Screen(RosterRefresh.Tab.ROOMS,
                        List.copyOf(tabs), box(title), window);
            }
        }
        return null;
    }

    private List<Band> roomTitles(int start, int end) {
        List<Band> titles = new ArrayList<>();
        int prior = -100;
        for (Band room : bands(DARK, 12, 125, start, end, 10)) {
            if (room.width() >= 64 && room.height() >= 8 && room.height() <= 24
                    && room.t - prior >= 34 && count(GRAY, 14, 207, room.b + 4, Math.min(end, room.b + 32)) >= 35) {
                prior = room.t;
                titles.add(room);
            }
        }
        return titles;
    }

    /** Match each blue count to a room title and its opening hours on this frame. */
    List<SeatLogic.Box> vacantRows(RosterRefresh.Screen screen) {
        if (!lightBackground() || screen.active() != RosterRefresh.Tab.ROOMS || screen.heading() == null
                || !window.equals(screen.window())) return List.of();
        float sy = height / (float) (window.bottom() - window.top());
        int start = Math.round((screen.heading().bottom() - window.top()) * sy) + 4;
        int end = Math.round((screen.tapTarget().top() - window.top()) * sy) - 3;
        List<SeatLogic.Box> digits = RosterRefresh.findVacantRows(new SeatLogic.Box(0, 0, WIDTH, height),
                start, end, (x, y) -> pixels[y * WIDTH + x]);
        if (digits.isEmpty()) return List.of();
        List<SeatLogic.Box> rows = new ArrayList<>();
        for (Band room : roomTitles(start, end)) {
            for (SeatLogic.Box digit : digits) {
                int y = (digit.top() + digit.bottom()) / 2;
                if (y < room.cy() - 3 || y > room.b + 12) continue;
                rows.add(box(new Band(digit.left(), digit.top(), digit.right(), digit.bottom())));
                break;
            }
        }
        return rows;
    }

    VisualSeatMap.Controls map() {
        if (!lightBackground()) return null;
        // A filled footer alone is ambiguous. Match the legend swatches, centered
        // instruction, room header, back and refresh controls and repeated seat rows.
        for (Band button : bands(BLUE, 12, 348, height * 7 / 10, height, 165)) {
            if (button.width() < 230 || Math.abs(button.cx() - 180) > 10
                    || button.height() < 24 || button.height() > 76
                    || count(BUTTON_TEXT, 140, 220, button.cy() - 9, button.cy() + 9) < 42) continue;
            for (Band legend : bands(RED, 8, 42, height / 12, height * 9 / 20, 6)) {
                if (legend.width() < 7 || legend.width() > 20 || legend.height() < 7 || legend.height() > 20
                        || count(GRAY, 68, 94, legend.t, legend.b) < 28
                        || count(ORANGE, 124, 146, legend.t, legend.b) < 28
                        || count(GREEN, 235, 265, legend.t, legend.b) < 28) continue;
                int top = legend.b + 2, bottom = button.t - 4;
                if (bottom - top < height / 4 || bands(RED, 18, 342, top, bottom, 17).size() < 3) continue;
                for (Band refresh : bands(BLUE, 275, 353, Math.max(0, legend.t - 130), legend.t - 19, 3)) {
                    if (refresh.l < 284 || refresh.width() < 15 || refresh.width() > 58
                            || refresh.height() < 6 || refresh.height() > 22
                            || count(DARK, 98, 262, refresh.t - 3, refresh.b + 3) < 48) continue;
                    boolean prompt = bands(BLUE, 90, 270, refresh.b + 2, legend.t - 2, 6).stream()
                            .anyMatch(p -> Math.abs(p.cx() - 180) < 12 && p.width() >= 60 && p.height() >= 8);
                    if (!prompt) continue;
                    for (Band back : bands(GRAY, 8, 81, refresh.t - 5, refresh.b + 5, 2)) {
                        if (back.width() >= 16 && back.width() <= 58 && Math.abs(back.cy() - refresh.cy()) < 6) {
                            return new VisualSeatMap.Controls(box(back), box(refresh), box(button),
                                    box(new Band(0, top, WIDTH, bottom)), window, "", "");
                        }
                    }
                }
            }
        }
        return null;
    }

    private boolean lightBackground() {
        // Both layouts have a white left margin even with the side handle open.
        // A dimmed modal, dark page or blank transition cannot authorize a tap.
        int top = height / 4, end = height * 9 / 10;
        return count(c -> Math.min(r(c), Math.min(g(c), b(c))) > 235, 1, 6, top, end)
                > (end - top) * 4;
    }
}
