package io.github.sunzhejian.wxseat;

import android.graphics.Bitmap;
import android.graphics.Canvas;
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

/** Reads WeChat list tabs and seat-map buttons locally when XWeb hides accessibility DOM controls. */
final class VisualRosterReader implements AutoCloseable {
    enum Mode { BROWSE, MAP, MANUAL_PREVIEW, RESULT }
    record Result(
            RosterRefresh.Screen screen,
            VisualSeatMap.Controls mapControls,
            List<SeatLogic.Box> vacantRows,
            SeatLogic.Feedback feedback,
            boolean paused) {}

    private static final long FRESH_OCR_LIMIT_MS = 1200;

    private final TextRecognizer recognizer = TextRecognition.getClient(
            new ChineseTextRecognizerOptions.Builder().build());
    private final Map<RosterRefresh.Tab, RosterRefresh.Pattern> patterns = new EnumMap<>(RosterRefresh.Tab.class);
    private boolean missedFrame;
    private VisualSeatMap.Template mapTemplate;

    void read(Bitmap image, Rect window, boolean allowOcrResult, boolean detectVacancies,
              Mode mode, Executor main, Consumer<Result> complete) {
        // 回调可以在同一张截图上检查座位和控件，回调结束后统一释放。
        readFrame(image, window, allowOcrResult, detectVacancies, mode, main, result -> {
            try {
                complete.accept(result);
            } finally {
                image.recycle();
            }
        });
    }

    private void readFrame(Bitmap image, Rect window, boolean allowOcrResult, boolean detectVacancies,
                           Mode mode, Executor main, Consumer<Result> complete) {
        long capturedAt = SystemClock.uptimeMillis();
        Rect region = new Rect(window);
        if (window.isEmpty() || !new Rect(0, 0, image.getWidth(), image.getHeight()).contains(window)) {
            complete.accept(null);
            return;
        }
        SeatLogic.Box bounds = new SeatLogic.Box(region.left, region.top, region.right, region.bottom);
        if (mode != Mode.RESULT && mapTemplate != null
                && mapTemplate.matches(bounds, image::getPixel, mode == Mode.MANUAL_PREVIEW)) {
            complete.accept(new Result(null, mapTemplate.controls, List.of(), SeatLogic.Feedback.WAIT, false));
            return;
        }
        if (mode == Mode.BROWSE) {
            for (RosterRefresh.Pattern pattern : patterns.values()) {
                RosterRefresh.Screen match = pattern.match(bounds, image::getPixel);
                if (match != null && !(detectVacancies && match.active() == RosterRefresh.Tab.ROOMS
                        && match.heading() == null)) {
                    missedFrame = false;
                    List<SeatLogic.Box> vacancies = detectVacancies && match.active() == RosterRefresh.Tab.ROOMS
                            ? scanVacantRows(match, bounds, image) : List.of();
                    complete.accept(new Result(match, null, vacancies, SeatLogic.Feedback.WAIT, false));
                    return;
                }
            }
            // A transition animation can hide both tabs for a frame. Check again before running OCR.
            if (!patterns.isEmpty() && !missedFrame && !allowOcrResult) {
                missedFrame = true;
                complete.accept(null);
                return;
            }
        }
        // 初次切换 WebView 时可能只有一整片白色背景，跳过这帧，避免冷启动 OCR 阻塞下一帧。
        if (mode == Mode.BROWSE && !hasBodyContent(region, image)) {
            complete.accept(null);
            return;
        }
        // 进页优先识别上下控件。地图变化及结果核对时保留中间的提示文字。
        boolean whole = mode == Mode.RESULT || (mode != Mode.BROWSE && mapTemplate != null
                && mapTemplate.controls.window().equals(bounds) && mapTemplate.obstructed(image::getPixel));
        float scale = Math.min(1f, Math.min(960f / region.width(), 1920f / region.height()));
        int head = Math.round(Math.min(region.height() * .46f, Math.max(region.height() * .27f, region.width() * .49f)));
        int foot = Math.round(Math.min(region.height() * .25f, Math.max(region.height() * .14f, region.width() * .25f)));
        int gap = whole ? 0 : region.height() - head - foot;
        int contentH = Math.max(1, Math.round((region.height() - gap) * scale));
        int footPad = Math.max(8, Math.round(contentH * .02f));
        Bitmap input;
        try {
            input = Bitmap.createBitmap(Math.max(1, Math.round(region.width() * scale)),
                    contentH + footPad, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(input);
            canvas.drawColor(android.graphics.Color.WHITE);
            Paint contrast = new Paint(Paint.FILTER_BITMAP_FLAG);
            int split = contentH - Math.round(foot * scale);
            canvas.drawBitmap(image, new Rect(region.left, region.top, region.right, region.bottom - foot - gap),
                    new Rect(0, 0, input.getWidth(), split), contrast);
            // 微信底栏未选中文字是极浅灰（RGB≈207），强对比度拉伸可让 1.7x 仍发虚的「首页/规则/我的」变清晰，同时保持白底干净。
            contrast.setColorFilter(new ColorMatrixColorFilter(new ColorMatrix(new float[]{
                    2.8f, 0, 0, 0, -459f, 0, 2.8f, 0, 0, -459f,
                    0, 0, 2.8f, 0, -459f, 0, 0, 0, 1, 0
            })));
            canvas.drawBitmap(image, new Rect(region.left, region.bottom - foot, region.right, region.bottom),
                    new Rect(0, split, input.getWidth(), contentH), contrast);
        } catch (RuntimeException error) {
            complete.accept(null);
            return;
        }
        try {
            recognizer.process(InputImage.fromBitmap(input, 0)).addOnCompleteListener(main, task -> {
                Result result;
                try {
                    result = task.isSuccessful()
                            ? identify(task.getResult(), region, image, input.getWidth(), contentH, head, gap, detectVacancies) : null;
                    mapTemplate = result != null && result.mapControls() != null
                            && result.feedback() == SeatLogic.Feedback.WAIT
                            ? new VisualSeatMap.Template(result.mapControls(), image::getPixel) : null;
                    if (mapTemplate != null && !whole && mapTemplate.obstructed(image::getPixel)) {
                        result = null;
                    }
                    if (result != null && result.screen() != null) {
                        RosterRefresh.Screen screen = result.screen();
                        patterns.put(screen.active(), new RosterRefresh.Pattern(screen, bounds, image::getPixel));
                        missedFrame = false;
                    }
                    if (!allowOcrResult && result != null && !result.paused()
                            && SystemClock.uptimeMillis() - capturedAt >= FRESH_OCR_LIMIT_MS) {
                        result = null;
                    }
                } catch (RuntimeException invalidFrame) {
                    result = null;
                } finally {
                    input.recycle();
                }
                complete.accept(result);
            });
        } catch (RuntimeException error) {
            input.recycle();
            complete.accept(null);
        }
    }

    private static boolean hasBodyContent(Rect region, Bitmap image) {
        int min = 255, max = 0;
        for (int row = 4; row <= 17; row++) {
            int y = region.top + region.height() * row / 20;
            for (int col = 1; col < 24; col++) {
                int color = image.getPixel(region.left + region.width() * col / 24, y);
                int value = Math.min(color >> 16 & 255, Math.min(color >> 8 & 255, color & 255));
                min = Math.min(value, min);
                max = Math.max(value, max);
                if (max - min >= 32) return true;
            }
        }
        return false;
    }

    private static Result identify(Text text, Rect window, Bitmap image, int inputWidth, int contentHeight,
                                   int head, int gap, boolean detectVacancies) {
        SeatLogic.Feedback feedback = SeatLogic.visualFeedback(text.getText());
        if (feedback == SeatLogic.Feedback.PAUSE) {
            return new Result(null, null, List.of(), feedback, true);
        }
        List<RosterRefresh.Label> labels = new ArrayList<>();
        float sx = (float) window.width() / inputWidth;
        float sy = (float) (window.height() - gap) / contentHeight;
        for (Text.TextBlock block : text.getTextBlocks()) {
            for (Text.Line line : block.getLines()) {
                addLabel(labels, line.getText(), line.getBoundingBox(), sx, sy, head, gap, window.height());
                if (line.getElements().size() > 1) {
                    for (Text.Element element : line.getElements()) {
                        addLabel(labels, element.getText(), element.getBoundingBox(), sx, sy, head, gap, window.height());
                    }
                }
            }
        }
        labels = RosterRefresh.joinControls(labels);
        SeatLogic.Box localWindow = new SeatLogic.Box(0, 0, window.width(), window.height());
        SeatLogic.Box fullWindow = new SeatLogic.Box(window.left, window.top, window.right, window.bottom);

        RosterRefresh.Screen screen = RosterRefresh.identify(labels, localWindow,
                (x, y) -> image.getPixel(window.left + x, window.top + y));
        if (screen != null) {
            List<SeatLogic.Box> tabs = new ArrayList<>();
            for (SeatLogic.Box tab : screen.tabs()) tabs.add(offset(tab, window));
            SeatLogic.Box heading = screen.heading() == null ? null : offset(screen.heading(), window);
            RosterRefresh.Screen fullScreen = new RosterRefresh.Screen(screen.active(), List.copyOf(tabs), heading, fullWindow);
            List<SeatLogic.Box> vacancies = detectVacancies && fullScreen.active() == RosterRefresh.Tab.ROOMS
                    ? scanVacantRows(fullScreen, fullWindow, image) : List.of();
            return new Result(fullScreen, null, vacancies, feedback, false);
        }

        VisualSeatMap.Controls controls = VisualSeatMap.identifyControls(labels, localWindow);
        if (controls != null) {
            VisualSeatMap.Controls fullControls = new VisualSeatMap.Controls(
                    controls.back() == null ? null : offset(controls.back(), window),
                    offset(controls.refresh(), window),
                    offset(controls.confirm(), window),
                    offset(controls.mapArea(), window),
                    fullWindow,
                    controls.roomName(), controls.selectedSeat());
            return new Result(null, fullControls, List.of(), feedback, false);
        }

        if (feedback != SeatLogic.Feedback.WAIT) {
            return new Result(null, null, List.of(), feedback, false);
        }
        return null;
    }

    private static List<SeatLogic.Box> scanVacantRows(RosterRefresh.Screen screen, SeatLogic.Box window, Bitmap image) {
        int listTop = screen.heading() != null
                ? screen.heading().bottom() + Math.round((window.bottom() - window.top()) * .015f)
                : window.top() + Math.round((window.bottom() - window.top()) * .17f);
        int footerTop = screen.tapTarget().top() - Math.round((window.bottom() - window.top()) * .015f);
        return RosterRefresh.findVacantRows(window, listTop, footerTop, image::getPixel);
    }

    private static void addLabel(List<RosterRefresh.Label> labels, String text, Rect box,
                                 float sx, float sy, int head, int gap, int windowHeight) {
        if (box != null) {
            int shift = box.centerY() * sy >= head ? gap : 0;
            int top = Math.max(0, Math.min(windowHeight - 1, Math.round(box.top * sy) + shift));
            int bottom = Math.max(top + 1, Math.min(windowHeight, Math.round(box.bottom * sy) + shift));
            labels.add(new RosterRefresh.Label(text,
                    new SeatLogic.Box(Math.round(box.left * sx), top,
                            Math.round(box.right * sx), bottom)));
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
