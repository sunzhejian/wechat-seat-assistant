package io.github.sunzhejian.wxseat;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Interprets the visible list headings and their right-hand availability labels. */
final class RoomRoster {
    record Text(String key, int left, int top, int right, int bottom) {
        int centerX() { return (left + right) / 2; }
        int centerY() { return (top + bottom) / 2; }
        int height() { return bottom - top; }
    }
    record Room(String name, Text title, int vacancies) {}

    private static final Pattern ROOM = Pattern.compile(
            "(.{1,36}?(?:自习室|自习区|阅览室))(?:[一二三四五六七八九十0-9]+楼)?(?:位置紧张)?");
    private static final Pattern COUNT = Pattern.compile("([0-9]{1,4})可选");
    private static final Pattern NUMBER = Pattern.compile("[0-9]{1,4}");

    static String roomName(String key) {
        var match = ROOM.matcher(key);
        return match.matches() ? match.group(1) : "";
    }

    static List<Room> visibleRooms(List<Text> texts, int navTop) {
        List<Text> titles = new ArrayList<>();
        for (Text text : texts) {
            if (text.bottom <= navTop && ROOM.matcher(text.key).matches()) titles.add(text);
        }
        titles.sort(Comparator.comparingInt(Text::centerY));
        Map<String, Room> rooms = new LinkedHashMap<>();
        for (Text title : titles) {
            var room = ROOM.matcher(title.key);
            if (!room.matches()) continue;
            int radius = Math.max(14, title.height() * 2);
            int closest = Integer.MAX_VALUE;
            int vacancies = -2;
            for (Text status : texts) {
                if (status.centerX() <= title.centerX() || status.bottom > navTop) continue;
                int offset = Math.abs(status.centerY() - title.centerY());
                if (offset > radius || offset >= closest || titles.stream().anyMatch(other ->
                        other != title && Math.abs(status.centerY() - other.centerY()) < offset)) continue;
                int count = countAt(status, texts);
                if (count == -2) continue;
                closest = offset;
                vacancies = count;
            }
            if (vacancies != -2) rooms.putIfAbsent(room.group(1), new Room(room.group(1), title, vacancies));
        }
        return new ArrayList<>(rooms.values());
    }

    private static int countAt(Text status, List<Text> texts) {
        if (status.key.equals("关闭")) return -1;
        if (status.key.equals("已满")) return 0;
        var match = COUNT.matcher(status.key);
        if (match.matches()) return Integer.parseInt(match.group(1));
        if (!status.key.equals("可选")) return -2;
        Text closest = null;
        for (Text text : texts) {
            if (!NUMBER.matcher(text.key).matches() || text.right > status.left) continue;
            if (status.left - text.right > Math.max(28, status.height() * 3)
                    || Math.abs(text.centerY() - status.centerY()) > Math.max(10, status.height())) continue;
            if (closest == null || closest.right < text.right) closest = text;
        }
        return closest == null ? -2 : Integer.parseInt(closest.key);
    }

    private RoomRoster() {}
}
