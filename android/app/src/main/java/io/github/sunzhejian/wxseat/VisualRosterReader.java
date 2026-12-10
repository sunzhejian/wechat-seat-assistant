package io.github.sunzhejian.wxseat;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.SystemClock;

import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.text.Text;
import com.google.mlkit.vision.text.TextRecognition;
import com.google.mlkit.vision.text.TextRecognizer;
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

/** Reads the bottom navigation on the device when WeChat omits its accessibility controls. */
final class VisualRosterReader implements AutoCloseable {
    record Result(RosterRefresh.Screen screen, boolean paused) {}

    private static final long FRESH_OCR_LIMIT_MS = 1200;

    private final TextRecognizer recognizer = TextRecognition.getClient(
            new ChineseTextRecognizerOptions.Builder().build());
    private final Map<RosterRefresh.Tab, RosterRefresh.Pattern> patterns = new EnumMap<>(RosterRefresh.Tab.class);
    private boolean missedFrame;

    void read(Bitmap image, Rect window, boolean allowOcrResult, Executor main, Consumer<Result> complete) {
        long capturedAt = SystemClock.uptimeMillis();
        Rect region = new Rect(window);
        if (!region.intersect(0, 0, image.getWidth(), image.getHeight())) {
            image.recycle();
            complete.accept(null);
            return;
        }
        SeatLogic.Box bounds = new SeatLogic.Box(region.left, region.top, region.right, region.bottom);
        for (RosterRefresh.Pattern pattern : patterns.values()) {
            RosterRefresh.Screen match = pattern.match(bounds, image::getPixel);
            if (match != null) {
                missedFrame = false;
                image.recycle();
                complete.accept(new Result(match, false));
                return;
            }
        }
        // A transition animation can hide both tabs for a frame. Check again before running OCR.
        if (!patterns.isEmpty() && !missedFrame) {
            missedFrame = true;
            image.recycle();
            complete.accept(null);
            return;
        }
        // 保留上半屏（0..58% 全宽）以同时覆盖列表页「默认分组」及首页「常用座位 / 去选座 / 明日预约 / 待签到」。
        int header = Math.round(region.height() * .58f);
        int footer = Math.round(region.height() * .86f);
        int gap = 16;
        Bitmap input;
        try {
            input = Bitmap.createBitmap(region.width(), header + gap + region.height() - footer, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(input);
            canvas.drawColor(Color.WHITE);
            canvas.drawBitmap(image, new Rect(region.left, region.top, region.right, region.top + header),
                    new Rect(0, 0, region.width(), header), null);
            Paint contrast = new Paint();
            contrast.setColorFilter(new ColorMatrixColorFilter(new ColorMatrix(new float[]{
                    1.7f, 0, 0, 0, -178.5f, 0, 1.7f, 0, 0, -178.5f,
                    0, 0, 1.7f, 0, -178.5f, 0, 0, 0, 1, 0
            })));
            canvas.drawBitmap(image, new Rect(region.left, region.top + footer, region.right, region.bottom),
                    new Rect(0, header + gap, region.width(), input.getHeight()), contrast);
        } catch (RuntimeException error) {
            image.recycle();
            complete.accept(null);
            return;
        }
        int footerOffset = footer - header - gap;
        try {
            recognizer.process(InputImage.fromBitmap(input, 0)).addOnCompleteListener(main, task -> {
                Result result;
                try {
                    result = task.isSuccessful()
                            ? identify(task.getResult(), region, image, header + gap, footerOffset) : null;
                    if (result != null && result.screen() != null) {
                        RosterRefresh.Screen screen = result.screen();
                        patterns.put(screen.active(), new RosterRefresh.Pattern(screen, bounds, image::getPixel));
                        missedFrame = false;
                        // 仅当 OCR 耗时过久且需要驱动点击时丢弃旧帧，下一帧由 1ms 模板匹配立刻接管。
                        if (!allowOcrResult && SystemClock.uptimeMillis() - capturedAt >= FRESH_OCR_LIMIT_MS) {
                            result = null;
                        }
                    }
                } catch (RuntimeException invalidFrame) {
                    result = null;
                } finally {
                    input.recycle();
                    image.recycle();
                }
                complete.accept(result);
            });
        } catch (RuntimeException error) {
            input.recycle();
            image.recycle();
            complete.accept(null);
        }
    }

    private static Result identify(Text text, Rect window, Bitmap image, int footerTop, int footerOffset) {
        String words = SeatLogic.controlLabel(text.getText());
        if (SeatLogic.feedback(words, false) == SeatLogic.Feedback.PAUSE) {
            return new Result(null, true);
        }
        List<RosterRefresh.Label> labels = new ArrayList<>();
        for (Text.TextBlock block : text.getTextBlocks()) {
            for (Text.Line line : block.getLines()) {
                addLabel(labels, line.getText(), line.getBoundingBox(), footerTop, footerOffset);
                if (line.getElements().size() > 1) {
                    for (Text.Element element : line.getElements()) {
                        addLabel(labels, element.getText(), element.getBoundingBox(), footerTop, footerOffset);
                    }
                }
            }
        }
        RosterRefresh.Screen screen = RosterRefresh.identify(labels, new SeatLogic.Box(0, 0, window.width(), window.height()),
                (x, y) -> image.getPixel(window.left + x, window.top + y));
        if (screen == null) return null;
        List<SeatLogic.Box> tabs = new ArrayList<>();
        for (SeatLogic.Box tab : screen.tabs()) tabs.add(offset(tab, window));
        SeatLogic.Box heading = screen.heading() == null ? null : offset(screen.heading(), window);
        SeatLogic.Box fullWindow = new SeatLogic.Box(window.left, window.top, window.right, window.bottom);
        return new Result(new RosterRefresh.Screen(screen.active(), List.copyOf(tabs), heading, fullWindow), false);
    }

    private static void addLabel(List<RosterRefresh.Label> labels, String text, Rect box,
                                 int footerTop, int footerOffset) {
        if (box != null) {
            int shift = box.centerY() >= footerTop ? footerOffset : 0;
            labels.add(new RosterRefresh.Label(text,
                    new SeatLogic.Box(box.left, box.top + shift, box.right, box.bottom + shift)));
        }
    }

    private static SeatLogic.Box offset(SeatLogic.Box box, Rect window) {
        return new SeatLogic.Box(box.left() + window.left, box.top() + window.top,
                box.right() + window.left, box.bottom() + window.top);
    }

    @Override public void close() {
        recognizer.close();
    }
}
