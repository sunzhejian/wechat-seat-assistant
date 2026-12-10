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

/** Reads WeChat list tabs and seat-map buttons locally when XWeb hides accessibility DOM controls. */
final class VisualRosterReader implements AutoCloseable {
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

    void read(Bitmap image, Rect window, boolean allowOcrResult, boolean detectVacancies,
              boolean forceOcr, Executor main, Consumer<Result> complete) {
        long capturedAt = SystemClock.uptimeMillis();
        Rect region = new Rect(window);
        if (!region.intersect(0, 0, image.getWidth(), image.getHeight())) {
            image.recycle();
            complete.accept(null);
            return;
        }
        SeatLogic.Box bounds = new SeatLogic.Box(region.left, region.top, region.right, region.bottom);
        if (!forceOcr) {
            for (RosterRefresh.Pattern pattern : patterns.values()) {
                RosterRefresh.Screen match = pattern.match(bounds, image::getPixel);
                if (match != null) {
                    missedFrame = false;
                    List<SeatLogic.Box> vacancies = detectVacancies && match.active() == RosterRefresh.Tab.ROOMS
                            ? scanVacantRows(match, bounds, image) : List.of();
                    image.recycle();
                    complete.accept(new Result(match, null, vacancies, SeatLogic.Feedback.WAIT, false));
                    return;
                }
            }
            // A transition animation can hide both tabs for a frame. Check again before running OCR.
            if (!patterns.isEmpty() && !missedFrame && !allowOcrResult) {
                missedFrame = true;
                image.recycle();
                complete.accept(null);
                return;
            }
        }
        // 保留上半屏（0..58% 全宽）以覆盖列表「默认分组」、首页卡片及座位图顶栏/图例，底栏保留 86..100%。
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
                            ? identify(task.getResult(), region, image, header + gap, footerOffset, detectVacancies) : null;
                    if (result != null && result.screen() != null) {
                        RosterRefresh.Screen screen = result.screen();
                        patterns.put(screen.active(), new RosterRefresh.Pattern(screen, bounds, image::getPixel));
                        missedFrame = false;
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

    private static Result identify(Text text, Rect window, Bitmap image, int footerTop, int footerOffset,
                                   boolean detectVacancies) {
        String rawText = text.getText();
        String words = SeatLogic.controlLabel(rawText);
        boolean success = words.contains("预约成功")
                || (words.contains("签到帮助") && (words.contains("去扫码") || words.contains("二维码签到")));
        SeatLogic.Feedback feedback = SeatLogic.feedback(rawText, success);
        if (feedback == SeatLogic.Feedback.PAUSE) {
            return new Result(null, null, List.of(), feedback, true);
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
                    controls.roomName());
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
