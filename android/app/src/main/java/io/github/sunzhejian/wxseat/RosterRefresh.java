package io.github.sunzhejian.wxseat;

import java.util.List;
import java.util.function.IntBinaryOperator;

final class RosterRefresh {
    enum Tab { HOME, ROOMS }
    record Label(String text, SeatLogic.Box box) {}
    record Screen(Tab active, SeatLogic.Box home, SeatLogic.Box rooms, SeatLogic.Box heading) {}

    private static final List<String> TABS = List.of("首页", "选座", "规则", "我的");

    static Screen identify(List<Label> labels, SeatLogic.Box window, IntBinaryOperator pixel) {
        int height = window.bottom() - window.top();
        int width = window.right() - window.left();
        if (height <= 0 || width <= 0) return null;
        SeatLogic.Box[] tabs = new SeatLogic.Box[TABS.size()];
        SeatLogic.Box roomGroup = null;
        SeatLogic.Box homeContent = null;
        for (Label label : labels) {
            SeatLogic.Box box = label.box();
            int centerX = (box.left() + box.right()) / 2;
            int centerY = (box.top() + box.bottom()) / 2;
            float xRatio = (float) (centerX - window.left()) / width;
            float yRatio = (float) (centerY - window.top()) / height;
            String text = SeatLogic.controlLabel(label.text());
            int tabIndex = TABS.indexOf(text);
            if (yRatio > .84f && yRatio < 1 && tabIndex >= 0
                    && Math.abs(xRatio - (tabIndex + .5f) / tabs.length) < .10f) {
                if (tabs[tabIndex] == null || tabs[tabIndex].top() < box.top()) tabs[tabIndex] = box;
            } else if (yRatio < .32f && text.contains("默认分组")) {
                roomGroup = box;
            } else if (yRatio > .035f && yRatio < .83f
                    && (text.equalsIgnoreCase("webtraceintcom") || text.endsWith("大学")
                    || text.contains("常用座位") || text.contains("还没有选座") || text.contains("去选座")
                    || text.contains("明日预约") || text.contains("积分商城")
                    || text.contains("监督占座") || text.contains("排行榜")
                    || text.contains("待签到") || text.contains("正在使用"))) {
                if (homeContent == null) homeContent = box;
            }
        }
        int active = -1;
        for (int i = 0; i < tabs.length; i++) {
            SeatLogic.Box tab = tabs[i];
            if (tab == null || Math.abs(tab.bottom() - tabs[0].bottom()) > height * .025f) return null;
            if (!isBlueTab(tab, window, pixel)) continue;
            if (active != -1) return null;
            active = i;
        }
        if (active == 0 && homeContent != null && roomGroup == null) {
            return new Screen(Tab.HOME, tabs[0], tabs[1], homeContent);
        }
        if (active == 1 && roomGroup != null) return new Screen(Tab.ROOMS, tabs[0], tabs[1], roomGroup);
        return null;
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

    private RosterRefresh() {}
}
