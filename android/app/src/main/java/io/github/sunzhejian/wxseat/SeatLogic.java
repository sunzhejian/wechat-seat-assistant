package io.github.sunzhejian.wxseat;

import java.util.regex.Pattern;
import java.util.function.IntBinaryOperator;

final class SeatLogic {
    static final Pattern NUMBER = Pattern.compile("[0-9]{1,5}");
    private static final Pattern DECORATION = Pattern.compile("[\\p{Z}\\s\\p{P}\\p{S}\\p{Co}]");
    private static final Pattern PAUSE = Pattern.compile(
            "操作(?:过于|太)?频繁|访问(?:过于|太)?频繁|请求(?:过于|太)?频繁"
            + "|请稍后再试|安全验证|验证码|请重新登录|已有(?:有效)?预约|已有座位"
            + "|(?:退座|取消(?:预定|预约))[^\\n。]{0,24}(?:分钟|秒)[^\\n。]{0,12}(?:后|再次|重新)");
    private static final Pattern TAKEN = Pattern.compile(
            "座位[^\\n：:，。！？]{0,12}(?:已经?被|已由)"
            + "(?:人|他人|其他人|其他用户|别人|其他读者)?(?:预约|预订|预定|占用|抢占|选走)"
            + "|(?:已被他人|已被别人|被人)(?:预约|预订|预定|占用|抢占|选走)");

    enum Feedback { WAIT, SUCCESS, TAKEN, PAUSE }

    static String controlLabel(String value) {
        return DECORATION.matcher(value).replaceAll("");
    }

    static Feedback feedback(String text, boolean success) {
        if (success) return Feedback.SUCCESS;
        if (PAUSE.matcher(text).find()) return Feedback.PAUSE;
        if (TAKEN.matcher(text).find()) return Feedback.TAKEN;
        return Feedback.WAIT;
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
