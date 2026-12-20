package io.github.sunzhejian.wxseat;

import java.util.Arrays;
import java.util.Collection;
import java.util.Map;
import java.util.function.IntBinaryOperator;
import java.util.regex.Pattern;

final class SeatLogic {
    static final Pattern NUMBER = Pattern.compile("[0-9]{1,5}");
    private static final Pattern DECORATION = Pattern.compile("[\\p{Z}\\s\\p{P}\\p{S}\\p{Co}]");
    private static final Pattern SPACING = Pattern.compile("[\\p{Z}\\t\\r ]+");
    private static final Pattern PAUSE = Pattern.compile(
            "操作(?:过于|太)?频繁|访问(?:过于|太)?频繁|请求(?:过于|太)?频繁"
            + "|请稍后再试|安全验证|验证码|请重新登录|已有(?:有效)?预约|已有座位"
            + "|(?:退座|取消(?:预定|预约))[^\\n。]{0,24}(?:分钟|秒)[^\\n。]{0,12}(?:后|再次|重新)");
    private static final Pattern TAKEN = Pattern.compile(
            "座位[^\\n：:，。！？]{0,12}(?:已经?被|已由)"
            + "(?:人|他人|其他人|其他用户|别人|其他读者)?(?:预约|预订|预定|占用|抢占|选走)"
            + "|(?:已被他人|已被别人|被人)(?:预约|预订|预定|占用|抢占|选走)");

    enum Feedback { WAIT, SUCCESS, TAKEN, PAUSE }

    record Box(int left, int top, int right, int bottom) {}

    record PanProfile(String label, float upperRatio, float lowerRatio, long dragMs, long holdMs, long settleMs) {}

    private static final PanProfile[] PAN_PROFILES = {
            // 步幅 38%（>55% 重叠）+ 末段停顿 110ms 消除 WebView 惯性猛滑，避免跳过中间座位。
            new PanProfile("稳健防漏", 0.31f, 0.69f, 320L, 110L, 280L),
            new PanProfile("标准", 0.28f, 0.72f, 270L, 90L, 240L),
            new PanProfile("快速", 0.25f, 0.75f, 220L, 70L, 200L),
    };

    static PanProfile panProfile(int index) {
        return index >= 0 && index < PAN_PROFILES.length ? PAN_PROFILES[index] : PAN_PROFILES[0];
    }

    static String[] panLabels() {
        String[] labels = new String[PAN_PROFILES.length];
        for (int i = 0; i < PAN_PROFILES.length; i++) {
            labels[i] = PAN_PROFILES[i].label();
        }
        return labels;
    }

    static int[] panTrajectory(int startY, int endY, int segments) {
        int count = Math.max(1, segments);
        int[] ys = new int[count];
        for (int i = 1; i <= count; i++) {
            double t = (double) i / count;
            double eased = 1.0 - (1.0 - t) * (1.0 - t);
            ys[i - 1] = (int) Math.round(startY + (endY - startY) * eased);
        }
        ys[count - 1] = endY;
        return ys;
    }

    static int chooseDragX(int screenLeft, int screenRight, int startY, Collection<Box> seats, int margin) {
        int width = screenRight - screenLeft;
        float[] ratios = {0.68f, 0.50f, 0.32f, 0.82f, 0.18f};
        for (float ratio : ratios) {
            int x = screenLeft + Math.round(width * ratio);
            boolean hit = false;
            for (Box seat : seats) {
                if (x >= seat.left - margin && x <= seat.right + margin
                        && startY >= seat.top - margin && startY <= seat.bottom + margin) {
                    hit = true;
                    break;
                }
            }
            if (!hit) return x;
        }
        return screenLeft + Math.round(width * ratios[0]);
    }

    static boolean viewSettled(Map<String, Box> prev, Map<String, Box> curr, int maxDrift) {
        if (prev == null || curr == null || prev.size() != curr.size() || !prev.keySet().equals(curr.keySet())) {
            return false;
        }
        for (Map.Entry<String, Box> entry : prev.entrySet()) {
            Box a = entry.getValue();
            Box b = curr.get(entry.getKey());
            if (b == null || Math.abs(a.left - b.left) > maxDrift || Math.abs(a.top - b.top) > maxDrift) {
                return false;
            }
        }
        return true;
    }

    static boolean viewMoved(Map<String, Box> before, Map<String, Box> after, int minShift) {
        if (before == null || after == null) return true;
        if (!before.keySet().equals(after.keySet())) return true;
        if (before.isEmpty()) return false;
        int[] shifts = new int[before.size()];
        int i = 0;
        for (Map.Entry<String, Box> entry : before.entrySet()) {
            Box b = after.get(entry.getKey());
            shifts[i++] = b == null ? minShift : Math.abs(b.top - entry.getValue().top);
        }
        Arrays.sort(shifts);
        return shifts[shifts.length / 2] >= minShift;
    }

    static String controlLabel(String value) {
        return DECORATION.matcher(value).replaceAll("");
    }

    static Feedback feedback(String text, boolean success) {
        String compact = SPACING.matcher(text).replaceAll("");
        if (PAUSE.matcher(compact).find()) return Feedback.PAUSE;
        if (TAKEN.matcher(compact).find()) return Feedback.TAKEN;
        if (success) return Feedback.SUCCESS;
        return Feedback.WAIT;
    }

    static Feedback visualFeedback(String text) {
        String words = controlLabel(text);
        boolean booked = Arrays.stream(text.split("\\n")).map(SeatLogic::controlLabel)
                .anyMatch(line -> line.equals("预约成功") || line.equals("选座成功"));
        boolean checkIn = words.contains("签到帮助")
                && (words.contains("去扫码") || words.contains("二维码签到"));
        Feedback result = feedback(text, booked || checkIn);
        if (result == Feedback.WAIT && (words.contains("待签到") || words.contains("正在使用")
                || words.contains("取消预定") || words.contains("去签到"))) return Feedback.PAUSE;
        return result;
    }

    static boolean isVacant(IntBinaryOperator pixel, int left, int top, int right, int bottom) {
        int width = right - left;
        int height = bottom - top;
        if (width < 5 || height < 5) return false;
        int light = 0, ink = 0, saturated = 0, total = 0;
        for (int y = top; y < bottom; y += Math.max(1, height / 16)) {
            for (int x = left; x < right; x += Math.max(1, width / 24)) {
                int color = pixel.applyAsInt(x, y);
                int red = color >> 16 & 255, green = color >> 8 & 255, blue = color & 255;
                int min = Math.min(red, Math.min(green, blue));
                int max = Math.max(red, Math.max(green, blue));
                if (min >= 248) light++;
                if (max < 165) ink++;
                if (max - min > 75) saturated++;
                total++;
            }
        }
        return light > total * .48 && ink > total * .008 && saturated < total * .20;
    }

    private SeatLogic() {}
}
