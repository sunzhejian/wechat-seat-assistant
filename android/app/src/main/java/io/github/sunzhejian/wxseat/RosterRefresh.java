package io.github.sunzhejian.wxseat;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntBinaryOperator;

final class RosterRefresh {
    enum Tab { HOME, ROOMS }
    record Label(String text, SeatLogic.Box box) {}
    record Screen(Tab active, List<SeatLogic.Box> tabs, SeatLogic.Box heading, SeatLogic.Box window) {
        Screen(Tab active, List<SeatLogic.Box> tabs, SeatLogic.Box heading) {
            this(active, tabs, heading, null);
        }

        /** 返回目标底部标签文字框。 */
        SeatLogic.Box destination() {
            return tabs.get(active == Tab.ROOMS ? 0 : 1);
        }

        /**
         * 返回目标标签图标中心的可点击区域，避开手机最底端（~98.5% 屏高）的全面屏手势区。
         */
        SeatLogic.Box tapTarget() {
            return iconTarget(destination(), window);
        }
    }

    private static final List<String> TABS = List.of("首页", "选座", "规则", "我的");
    private static final List<String> CONTROLS = List.of("首页", "选座", "规则", "我的", "默认分组",
            "返回", "刷新", "确认选座", "请选择座位");

    // OCR 可能把按钮读成两个短词。只拼接同一行、间距接近一个字以内的已知控件。
    static List<Label> joinControls(List<Label> labels) {
        List<Label> joined = new ArrayList<>(labels);
        for (Label left : labels) {
            String prefix = SeatLogic.controlLabel(left.text());
            if (prefix.isEmpty() || CONTROLS.stream().noneMatch(word -> word.startsWith(prefix)
                    && word.length() > prefix.length())) continue;
            SeatLogic.Box a = left.box();
            int h = a.bottom() - a.top();
            for (Label right : labels) {
                SeatLogic.Box b = right.box();
                int gap = b.left() - a.right();
                if (left == right || gap < -h / 5 || gap > h
                        || Math.abs(a.top() + a.bottom() - b.top() - b.bottom()) > h) continue;
                String word = prefix + SeatLogic.controlLabel(right.text());
                if (CONTROLS.contains(word)) {
                    joined.add(new Label(word, new SeatLogic.Box(a.left(), Math.min(a.top(), b.top()),
                            b.right(), Math.max(a.bottom(), b.bottom()))));
                }
            }
        }
        return joined;
    }

    static SeatLogic.Box iconTarget(SeatLogic.Box label, SeatLogic.Box window) {
        int textHeight = Math.max(1, label.bottom() - label.top());
        int top = label.top() - Math.round(textHeight * 1.6f);
        int bottom = label.top() - Math.round(textHeight * 0.1f);
        if (window != null) {
            top = Math.max(window.top(), top);
            bottom = Math.min(window.bottom(), bottom);
        }
        if (bottom <= top) {
            return label;
        }
        return new SeatLogic.Box(label.left(), top, label.right(), bottom);
    }

    static Screen identify(List<Label> labels, SeatLogic.Box window, IntBinaryOperator pixel) {
        int height = window.bottom() - window.top();
        int width = window.right() - window.left();
        if (height <= 0 || width <= 0) return null;
        SeatLogic.Box[] tabs = new SeatLogic.Box[TABS.size()];
        SeatLogic.Box roomGroup = null;
        SeatLogic.Box homeContent = null;
        SeatLogic.Box homeFallback = null;
        for (Label label : labels) {
            SeatLogic.Box box = label.box();
            int centerX = (box.left() + box.right()) / 2;
            int centerY = (box.top() + box.bottom()) / 2;
            float xRatio = (float) (centerX - window.left()) / width;
            float yRatio = (float) (centerY - window.top()) / height;
            String text = SeatLogic.controlLabel(label.text());
            int tabIndex = matchTabIndex(text);
            if (yRatio > .76f && yRatio < 1 && tabIndex >= 0
                    && Math.abs(xRatio - (tabIndex + .5f) / tabs.length) < .10f) {
                if (tabs[tabIndex] == null || tabs[tabIndex].top() < box.top()) tabs[tabIndex] = box;
            } else if (yRatio < .42f && text.contains("默认分组")) {
                roomGroup = box;
            } else if (yRatio > .10f && yRatio < .83f
                    && (text.endsWith("大学") || text.contains("常用座位") || text.contains("还没有选座")
                    || text.contains("去选座") || text.contains("明日预约") || text.contains("积分商城")
                    || text.contains("监督占座") || text.contains("排行榜")
                    || text.contains("待签到") || text.contains("正在使用"))) {
                if (homeContent == null) homeContent = box;
            } else if (yRatio > .035f && yRatio < .16f && text.equalsIgnoreCase("webtraceintcom")) {
                if (homeFallback == null) homeFallback = box;
            }
        }
        boolean hasStrongHome = homeContent != null;
        if (homeContent == null) homeContent = homeFallback;
        // 微信底栏未选中项为极浅灰且贴近屏幕底边，OCR 偶尔漏读其中 1~2 项。
        // 仅在有明确页面锚点（默认分组或明确首页文本）且至少读到 2 项对齐底栏标签时按四等分对称补齐。
        if (roomGroup != null || hasStrongHome) {
            fillMissingTabs(tabs, window, width, height);
        }
        for (int i = 0; i < tabs.length; i++) {
            SeatLogic.Box tab = tabs[i];
            if (tab == null || tab.left() < window.left() || tab.right() > window.right()
                    || tab.bottom() > window.bottom() || tab.top() < window.top()
                    || tab.right() <= tab.left() || tab.bottom() <= tab.top()
                    || Math.abs(tab.bottom() - tabs[0].bottom()) > height * .025f) return null;
        }
        List<SeatLogic.Box> footer = List.of(tabs);
        Tab active = activeTab(footer, window, pixel);
        if (active == Tab.HOME && homeContent != null && roomGroup == null) {
            return new Screen(active, footer, homeContent, window);
        }
        if (active == Tab.ROOMS && roomGroup != null) return new Screen(active, footer, roomGroup, window);
        return null;
    }

    private static int matchTabIndex(String text) {
        return switch (text) {
            case "首页", "首灭" -> 0;
            case "选座", "选坐" -> 1;
            case "规则", "现则", "规刚", "规侧", "规贝" -> 2;
            case "我的", "我白" -> 3;
            default -> -1;
        };
    }

    private static void fillMissingTabs(SeatLogic.Box[] tabs, SeatLogic.Box window, int width, int height) {
        int found = 0;
        for (SeatLogic.Box tab : tabs) {
            if (tab != null) found++;
        }
        if (found < 2 || found == tabs.length) return;
        int[] tops = new int[found], bottoms = new int[found], widths = new int[found];
        int k = 0;
        for (SeatLogic.Box tab : tabs) {
            if (tab == null) continue;
            tops[k] = tab.top();
            bottoms[k] = tab.bottom();
            widths[k] = tab.right() - tab.left();
            k++;
        }
        java.util.Arrays.sort(tops);
        java.util.Arrays.sort(bottoms);
        java.util.Arrays.sort(widths);
        int medTop = tops[found / 2], medBottom = bottoms[found / 2], medWidth = widths[found / 2];
        if (medBottom - medTop <= 0 || medWidth <= 0) return;
        for (int i = 0; i < found; i++) {
            if (Math.abs(bottoms[i] - medBottom) > height * .025f) return;
        }
        for (int i = 0; i < tabs.length; i++) {
            if (tabs[i] != null) continue;
            int centerX = window.left() + Math.round(width * (i + .5f) / tabs.length);
            int halfW = medWidth / 2;
            int left = Math.max(window.left(), centerX - halfW);
            int right = Math.min(window.right(), centerX + halfW);
            tabs[i] = new SeatLogic.Box(left, Math.max(window.top(), medTop), right, Math.min(window.bottom(), medBottom));
        }
    }

    private static Tab activeTab(List<SeatLogic.Box> tabs, SeatLogic.Box window, IntBinaryOperator pixel) {
        int active = -1;
        for (int i = 0; i < tabs.size(); i++) {
            if (!isBlueTab(tabs.get(i), window, pixel)) continue;
            if (active != -1) return null;
            active = i;
        }
        return switch (active) {
            case 0 -> Tab.HOME;
            case 1 -> Tab.ROOMS;
            default -> null;
        };
    }

    // Label shapes stay in place when the active tab changes from gray to blue.
    // Store a small contrast sample per label, never the full screenshot.
    static final class Pattern {
        private final Screen reference;
        private final SeatLogic.Box window;
        private final List<int[]> tabs;
        private final int[] heading;

        Pattern(Screen reference, SeatLogic.Box window, IntBinaryOperator pixel) {
            this.reference = reference;
            this.window = window;
            tabs = new ArrayList<>();
            for (SeatLogic.Box box : reference.tabs()) tabs.add(sample(box, window, pixel, 0, 0));
            heading = reference.heading() == null ? null : sample(reference.heading(), window, pixel, 0, 0);
        }

        Screen match(SeatLogic.Box current, IntBinaryOperator pixel) {
            if (!window.equals(current)) return null;
            Tab active = activeTab(reference.tabs(), window, pixel);
            if (active == null) return null;
            for (int i = 0; i < tabs.size(); i++) {
                // 容忍 WebView 渲染 ±1px 横移与 ±2px 纵移，以及灰↔蓝切换带来的轻微抗锯齿变化。
                if (!matchesShifted(tabs.get(i), reference.tabs().get(i), window, pixel, .78)) return null;
            }
            if (heading == null) {
                return active == reference.active() ? reference : null;
            }
            boolean sameHeading = matchesShifted(heading, reference.heading(), window, pixel, .80);
            if (active == reference.active()) return sameHeading ? reference : null;
            if (reference.active() == Tab.ROOMS && active == Tab.HOME && !sameHeading) {
                return new Screen(Tab.HOME, reference.tabs(), null, window);
            }
            if (reference.active() == Tab.HOME && active == Tab.ROOMS && !sameHeading) {
                return new Screen(Tab.ROOMS, reference.tabs(), null, window);
            }
            return null;
        }
    }

    private static boolean matchesShifted(int[] template, SeatLogic.Box box, SeatLogic.Box window,
                                          IntBinaryOperator pixel, double threshold) {
        if (similar(template, sample(box, window, pixel, 0, 0), threshold)) return true;
        for (int dy = -2; dy <= 2; dy++) {
            for (int dx = -1; dx <= 1; dx++) {
                if (dx == 0 && dy == 0) continue;
                if (similar(template, sample(box, window, pixel, dx, dy), threshold)) return true;
            }
        }
        return false;
    }

    private static int[] sample(SeatLogic.Box box, SeatLogic.Box window, IntBinaryOperator pixel, int dx, int dy) {
        int columns = 24, rows = 16;
        int minX = window.left(), maxX = window.right() - 1;
        int minY = window.top(), maxY = window.bottom() - 1;
        int[] ink = new int[columns * rows];
        for (int row = 0; row < rows; row++) {
            int y = clamp(box.top() + dy + row * (box.bottom() - box.top()) / rows, minY, maxY);
            for (int col = 0; col < columns; col++) {
                int x = clamp(box.left() + dx + col * (box.right() - box.left()) / columns, minX, maxX);
                int rgb = pixel.applyAsInt(x, y);
                ink[row * columns + col] = 255 - Math.min(rgb >> 16 & 255, Math.min(rgb >> 8 & 255, rgb & 255));
            }
        }
        return ink;
    }

    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value));
    }

    private static boolean similar(int[] a, int[] b, double threshold) {
        // Normalized correlation rejects blank, covered or shifted labels while tolerating a change of ink color.
        double sumA = 0, sumB = 0, aa = 0, bb = 0, ab = 0;
        for (int i = 0; i < a.length; i++) {
            sumA += a[i];
            sumB += b[i];
            aa += a[i] * a[i];
            bb += b[i] * b[i];
            ab += a[i] * b[i];
        }
        double varianceA = aa - sumA * sumA / a.length;
        double varianceB = bb - sumB * sumB / a.length;
        return varianceA > 20 * a.length && varianceB > 20 * b.length
                && ab - sumA * sumB / a.length > threshold * Math.sqrt(varianceA * varianceB);
    }

    private static boolean isBlueTab(SeatLogic.Box tab, SeatLogic.Box window, IntBinaryOperator pixel) {
        // The icon above the label and the selected label both use the active tab's blue.
        int textHeight = tab.bottom() - tab.top();
        int top = Math.max(window.top(), tab.top() - textHeight * 2);
        int bottom = Math.min(window.bottom(), tab.bottom());
        int left = Math.max(window.left(), tab.left());
        int right = Math.min(window.right(), tab.right());
        int blue = 0, samples = 0;
        for (int y = top; y < bottom; y += 2) {
            for (int x = left; x < right; x += 2) {
                int color = pixel.applyAsInt(x, y);
                int r = color >> 16 & 255, g = color >> 8 & 255, b = color & 255;
                if (b >= 145 && b - r >= 50 && b - g >= 15) blue++;
                samples++;
            }
        }
        return samples != 0 && blue >= Math.max(3, samples * .07);
    }

    /**
     * 在列表右侧查找蓝色余位数字，点击范围避开右侧菜单。
     */
    static List<SeatLogic.Box> findVacantRows(SeatLogic.Box window, int listTop, int listBottom,
                                              IntBinaryOperator pixel) {
        int width = window.right() - window.left();
        int height = window.bottom() - window.top();
        if (width <= 0 || height <= 0 || listBottom <= listTop) return List.of();
        listTop = Math.max(window.top(), listTop);
        listBottom = Math.min(window.bottom(), listBottom);
        int scanLeft = window.left() + Math.round(width * .72f);
        int scanRight = window.left() + Math.round(width * .92f);
        int tapLeft = window.left() + Math.round(width * .14f);
        int tapRight = window.left() + Math.round(width * .72f);
        int stepX = Math.max(1, (scanRight - scanLeft) / 48);
        int scale = Math.min(width, height);
        int minBandHeight = Math.max(4, Math.round(scale * .012f));
        int mergeGap = Math.max(2, Math.round(scale * .012f));
        List<int[]> rawBands = new ArrayList<>();
        int start = -1, lastHit = -1, left = scanRight, right = scanLeft;
        for (int y = listTop; y <= listBottom; y++) {
            int blue = 0;
            int first = scanRight, last = scanLeft;
            for (int x = scanLeft; y < listBottom && x < scanRight; x += stepX) {
                int c = pixel.applyAsInt(x, y);
                int r = (c >> 16) & 255, g = (c >> 8) & 255, b = c & 255;
                if (b >= 150 && b - r >= 60 && b - g >= 15) {
                    blue++;
                    first = Math.min(first, x);
                    last = x;
                }
            }
            if (blue >= 1) {
                if (start == -1) start = y;
                left = Math.min(first, left);
                right = Math.max(last, right);
                lastHit = y;
            } else if (start != -1 && (y == listBottom || y - lastHit > mergeGap)) {
                int h = lastHit - start + 1, w = right - left + stepX;
                // 排除整条横线、大块蓝色按钮、孤立竖线和被截断的数字。
                if (start > listTop && lastHit < listBottom - 1 && h >= minBandHeight && h <= scale * .085f
                        && w >= Math.max(2, h * .14f) && w <= Math.min(h * 3, width * .14f)) {
                    rawBands.add(new int[]{start, lastHit + 1});
                }
                start = -1;
                left = scanRight;
                right = scanLeft;
            }
        }
        List<SeatLogic.Box> rows = new ArrayList<>(rawBands.size());
        for (int[] band : rawBands) {
            int pad = Math.max(6, (band[1] - band[0]) / 2);
            int top = Math.max(listTop, band[0] - pad);
            int bottom = Math.min(listBottom, band[1] + pad);
            rows.add(new SeatLogic.Box(tapLeft, top, tapRight, bottom));
        }
        return rows;
    }

    private RosterRefresh() {}
}
