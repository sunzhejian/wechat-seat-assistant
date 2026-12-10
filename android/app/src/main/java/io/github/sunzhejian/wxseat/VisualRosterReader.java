package io.github.sunzhejian.wxseat;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.graphics.Rect;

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
    private record Mark(Rect bounds, int[] pixels) {
        boolean matches(Bitmap image) {
            int[] current = sample(image, bounds);
            int changed = 0;
            for (int i = 0; i < pixels.length; i++) {
                int a = pixels[i], b = current[i];
                if (Math.abs(Color.red(a) - Color.red(b)) > 28
                        || Math.abs(Color.green(a) - Color.green(b)) > 28
                        || Math.abs(Color.blue(a) - Color.blue(b)) > 28) changed++;
            }
            return changed <= pixels.length / 20;
        }
    }
    private record ScreenPattern(Rect window, RosterRefresh.Screen screen, List<Mark> marks) {}

    private final TextRecognizer recognizer = TextRecognition.getClient(
            new ChineseTextRecognizerOptions.Builder().build());
    private final Map<RosterRefresh.Tab, ScreenPattern> patterns = new EnumMap<>(RosterRefresh.Tab.class);

    void read(Bitmap image, Rect window, Executor main, Consumer<Result> complete) {
        Rect region = new Rect(window);
        if (!region.intersect(0, 0, image.getWidth(), image.getHeight())) {
            image.recycle();
            complete.accept(null);
            return;
        }
        for (ScreenPattern pattern : patterns.values()) {
            if (pattern.window.equals(region) && pattern.marks.stream().allMatch(mark -> mark.matches(image))) {
                image.recycle();
                complete.accept(new Result(pattern.screen, false));
                return;
            }
        }
        int header = Math.round(region.height() * .27f);
        int footer = Math.round(region.height() * .90f);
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
                    if (result != null && result.screen() != null) savePattern(result.screen(), region, image);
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
        var screen = RosterRefresh.identify(labels, new SeatLogic.Box(0, 0, window.width(), window.height()),
                (x, y) -> image.getPixel(window.left + x, window.top + y));
        return new Result(screen == null ? null : new RosterRefresh.Screen(screen.active(),
                offset(screen.home(), window), offset(screen.rooms(), window), offset(screen.heading(), window)), false);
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

    private void savePattern(RosterRefresh.Screen screen, Rect window, Bitmap image) {
        // A fresh frame must match the heading and the two tab icons before reusing their positions.
        List<Mark> marks = new ArrayList<>();
        for (SeatLogic.Box box : List.of(screen.heading(), screen.home(), screen.rooms())) {
            boolean tab = !box.equals(screen.heading());
            int top = tab ? box.top() - 2 * (box.bottom() - box.top()) : box.top();
            Rect area = new Rect(box.left(), top, box.right(), box.bottom());
            if (!area.intersect(window)) return;
            marks.add(new Mark(area, sample(image, area)));
        }
        patterns.put(screen.active(), new ScreenPattern(new Rect(window), screen, List.copyOf(marks)));
    }

    private static int[] sample(Bitmap image, Rect bounds) {
        int columns = 24, rows = 16;
        int[] pixels = new int[columns * rows];
        for (int row = 0; row < rows; row++) {
            int y = bounds.top + row * bounds.height() / rows;
            for (int column = 0; column < columns; column++) {
                int x = bounds.left + column * bounds.width() / columns;
                pixels[row * columns + column] = image.getPixel(x, y);
            }
        }
        return pixels;
    }

    @Override public void close() {
        recognizer.close();
    }
}
