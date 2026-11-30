package io.github.sunzhejian.wxseat;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.hardware.HardwareBuffer;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Display;
import android.view.Gravity;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class SeatService extends AccessibilityService {
    private static final String WECHAT = "com.tencent.mm";
    private static final long SELECTION_TIMEOUT = 650;
    private static final long RESULT_TIMEOUT = 8000;
    private static final long SCREENSHOT_INTERVAL = 370;

    private enum Phase { IDLE, SCAN, PRESELECT, RESULT }

    private record Element(String name, Rect bounds) {}

    private static final class Page {
        final int windowId;
        final List<Element> elements = new ArrayList<>();
        final Set<String> labels = new HashSet<>();
        final StringBuilder text = new StringBuilder();
        boolean web;
        int visited;

        Page(int windowId) {
            this.windowId = windowId;
        }

        Element control(String name) {
            Element match = null;
            for (Element element : elements) {
                if (!element.name.equals(name)) continue;
                if (match == null || match.bounds.contains(element.bounds)) {
                    match = element;
                } else if (!element.bounds.contains(match.bounds)) {
                    return null;
                }
            }
            return match;
        }

        boolean map() {
            return web && control("刷新") != null && control("确认选座") != null
                    && legend() != null;
        }

        Element legend() {
            Element marker = control("可选");
            if (marker != null && labels.contains("有人") && labels.contains("已选")) return marker;
            // Android WebView 有时把整行图例合成一个可访问文本节点。
            for (Element element : elements) {
                if (element.name.contains("可选") && element.name.contains("有人") && element.name.contains("已选")) {
                    return element;
                }
            }
            return null;
        }

        boolean selected(String seat) {
            Element marker = control(seat + "号");
            Element legend = legend();
            return marker != null && legend != null && marker.bounds.bottom <= legend.bounds.bottom;
        }

        boolean success(String seat) {
            return labels.contains("预约成功")
                    || (labels.contains(seat + "号") && labels.contains("签到帮助")
                    && (labels.contains("去扫码") || labels.contains("二维码签到")));
        }
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable tick = this::tick;
    private final Map<String, Long> rejected = new HashMap<>();
    private TextView overlay;
    private WindowManager windows;
    private Phase phase = Phase.IDLE;
    private boolean scheduled, screenshotPending, autoConfirm;
    private long generation, lastScreenshot, lastRefresh, scanAfter, deadline, occupiedUntil;
    private int selectedWindow, interval;
    private String selectedSeat = "";

    @Override protected void onServiceConnected() {
        windows = getSystemService(WindowManager.class);
        schedule(0);
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        if (phase == Phase.IDLE && windows != null) schedule(120);
    }

    @Override public void onInterrupt() {
        finish(null);
    }

    @Override public void onDestroy() {
        generation++;
        phase = Phase.IDLE;
        handler.removeCallbacks(tick);
        showOverlay(false);
        super.onDestroy();
    }

    private void schedule(long wait) {
        if (scheduled) return;
        scheduled = true;
        handler.postDelayed(tick, wait);
    }

    private void tick() {
        scheduled = false;
        Page page = readPage();
        boolean map = page != null && page.map();
        showOverlay(map);
        if (phase != Phase.IDLE) {
            long now = SystemClock.uptimeMillis();
            if (page == null) {
                finish(phase == Phase.RESULT ? "已点击确认，请回微信核对预约。" : "已离开微信，等待已停止。");
            } else if (phase == Phase.RESULT) {
                checkResult(page, now);
            } else if (!map || page.windowId != selectedWindow) {
                finish("座位图已切换，等待已停止。");
            } else {
                processMap(page, now);
            }
        }
        schedule(phase == Phase.IDLE ? 650 : 95);
    }

    private void processMap(Page page, long now) {
        SeatLogic.Feedback feedback = SeatLogic.feedback(page.text.toString(), false);
        if (feedback == SeatLogic.Feedback.PAUSE) {
            finish("微信提示稍后重试、冷却期或需手动处理。");
            return;
        }
        if (feedback == SeatLogic.Feedback.TAKEN) {
            if (occupiedUntil == 0) occupiedUntil = now + 5000;
            if (now >= occupiedUntil) finish("座位已被占的提示仍在显示。");
            return;
        }
        occupiedUntil = 0;
        if (phase == Phase.PRESELECT) {
            if (page.selected(selectedSeat)) {
                if (!autoConfirm) {
                    finish("已预选 " + selectedSeat + " 号，可在微信确认。");
                } else if (tap(page, page.control("确认选座").bounds)) {
                    phase = Phase.RESULT;
                    deadline = now + RESULT_TIMEOUT;
                    updateOverlay();
                } else {
                    finish("确认选座按钮不可操作。");
                }
            } else if (now >= deadline) {
                rejected.put(selectedSeat, now + 3000);
                phase = Phase.SCAN;
            }
            return;
        }
        if (page.labels.contains("加载中")) return;
        if (lastRefresh == 0 || now - lastRefresh >= interval) {
            if (!tap(page, page.control("刷新").bounds)) {
                finish("刷新按钮不可操作。");
                return;
            }
            lastRefresh = now;
            scanAfter = now + 140;
            rejected.entrySet().removeIf(entry -> entry.getValue() <= now);
            return;
        }
        if (now >= scanAfter && now - lastScreenshot >= SCREENSHOT_INTERVAL && !screenshotPending) {
            scan();
        }
    }

    private void checkResult(Page page, long now) {
        SeatLogic.Feedback feedback = SeatLogic.feedback(page.text.toString(), page.success(selectedSeat));
        switch (feedback) {
            case SUCCESS -> finish("微信显示 " + selectedSeat + " 号预约成功，请到馆签到。");
            case PAUSE -> finish("已点击确认。请在微信查看冷却期、限频或验证提示。");
            case TAKEN -> {
                if (!page.map() || page.windowId != selectedWindow) {
                    finish("微信已切换页面，请核对预约。");
                    return;
                }
                rejected.put(selectedSeat, now + 12000);
                phase = Phase.SCAN;
                updateOverlay();
            }
            case WAIT -> {
                if (now >= deadline) finish("已点击确认，微信尚未显示明确结果。");
            }
        }
    }

    private void scan() {
        long session = generation;
        long scanRefresh = lastRefresh;
        screenshotPending = true;
        lastScreenshot = SystemClock.uptimeMillis();
        takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(), new TakeScreenshotCallback() {
            @Override public void onSuccess(ScreenshotResult result) {
                try (HardwareBuffer buffer = result.getHardwareBuffer()) {
                    if (session != generation || phase != Phase.SCAN || scanRefresh != lastRefresh) return;
                    screenshotPending = false;
                    Page page = readPage();
                    if (page == null || page.windowId != selectedWindow || !page.map()
                            || page.labels.contains("加载中")
                            || SeatLogic.feedback(page.text.toString(), false) != SeatLogic.Feedback.WAIT) return;
                    Bitmap hardware = Bitmap.wrapHardwareBuffer(buffer, result.getColorSpace());
                    if (hardware == null) {
                        finish("无法读取座位图画面。");
                        return;
                    }
                    Bitmap pixels;
                    try {
                        pixels = hardware.copy(Bitmap.Config.ARGB_8888, false);
                    } finally {
                        hardware.recycle();
                    }
                    if (pixels == null) {
                        finish("无法读取座位图画面。");
                        return;
                    }
                    try {
                        choose(page, pixels);
                    } finally {
                        pixels.recycle();
                    }
                } catch (RuntimeException error) {
                    if (session == generation) finish("识别座位图失败，等待已停止。");
                } finally {
                    if (session == generation) screenshotPending = false;
                }
            }

            @Override public void onFailure(int code) {
                if (session != generation) return;
                screenshotPending = false;
                if (code != ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                    finish("当前微信页面无法截屏识别，等待已停止（" + code + "）。");
                }
            }
        });
    }

    private void choose(Page page, Bitmap pixels) {
        int top = page.legend().bounds.bottom;
        int bottom = page.control("确认选座").bounds.top;
        for (Element element : page.elements) {
            Rect box = element.bounds;
            if (!SeatLogic.NUMBER.matcher(element.name).matches() || rejected.containsKey(element.name)
                    || box.top < top || box.bottom > bottom || box.left < 0
                    || box.right > pixels.getWidth() || box.bottom > pixels.getHeight()
                    || obscured(box)) continue;
            if (SeatLogic.isVacant(pixels::getPixel, box.left, box.top, box.right, box.bottom)
                    && tap(page, box)) {
                selectedSeat = element.name;
                deadline = SystemClock.uptimeMillis() + SELECTION_TIMEOUT;
                phase = Phase.PRESELECT;
                return;
            }
        }
    }

    private boolean tap(Page page, Rect target) {
        if (target.isEmpty() || obscured(target)) return false;
        AccessibilityNodeInfo current = getRootInActiveWindow();
        if (current == null) return false;
        try {
            if (current.getWindowId() != page.windowId || !WECHAT.equals(String.valueOf(current.getPackageName()))) {
                return false;
            }
            Rect rootBounds = new Rect();
            current.getBoundsInScreen(rootBounds);
            if (!rootBounds.contains(target.centerX(), target.centerY())) return false;
        } finally {
            current.recycle();
        }
        Path path = new Path();
        path.moveTo(target.centerX(), target.centerY());
        return dispatchGesture(new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, 35)).build(), null, null);
    }

    private boolean obscured(Rect box) {
        if (overlay == null) return false;
        int[] location = new int[2];
        overlay.getLocationOnScreen(location);
        return Rect.intersects(box, new Rect(location[0], location[1],
                location[0] + overlay.getWidth(), location[1] + overlay.getHeight()));
    }

    private Page readPage() {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return null;
        try {
            if (!WECHAT.equals(String.valueOf(root.getPackageName()))) return null;
            Page page = new Page(root.getWindowId());
            inspect(root, page, false, 0);
            return page;
        } finally {
            root.recycle();
        }
    }

    private void inspect(AccessibilityNodeInfo node, Page page, boolean inWeb, int depth) {
        if (++page.visited > 3200 || depth > 65 || !node.isVisibleToUser()) return;
        CharSequence className = node.getClassName();
        boolean inside = inWeb || (className != null && className.toString().endsWith("WebView"));
        page.web |= inside;
        CharSequence value = node.getText();
        if (value == null || value.length() == 0) value = node.getContentDescription();
        String label = value == null ? "" : value.toString().replace('\u00a0', ' ').trim();
        if (!label.isEmpty()) {
            label = label.replaceAll("([0-9])\\s+号$", "$1号");
            page.text.append(label).append('\n');
            if (inside) {
                Rect bounds = new Rect();
                node.getBoundsInScreen(bounds);
                if (!bounds.isEmpty()) page.elements.add(new Element(label, bounds));
            }
            page.labels.add(label);
        }
        for (int i = 0; i < node.getChildCount() && page.visited <= 3200; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            try {
                inspect(child, page, inside, depth + 1);
            } finally {
                child.recycle();
            }
        }
    }

    private void onOverlayClick() {
        if (phase != Phase.IDLE) {
            finish(phase == Phase.RESULT ? "已停止。请核对刚才的预约结果。" : "已停止等待。");
            return;
        }
        Page page = readPage();
        if (page == null || !page.map()) {
            finish("请打开微信内的当日自习室座位图。");
            return;
        }
        SharedPreferences preferences = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
        interval = Math.max(1000, preferences.getInt(MainActivity.INTERVAL, 1000));
        autoConfirm = preferences.getBoolean(MainActivity.AUTO, false);
        selectedWindow = page.windowId;
        selectedSeat = "";
        lastRefresh = lastScreenshot = scanAfter = occupiedUntil = 0;
        rejected.clear();
        generation++;
        phase = Phase.SCAN;
        updateOverlay();
        handler.removeCallbacks(tick);
        scheduled = false;
        schedule(0);
    }

    private void finish(String message) {
        generation++;
        phase = Phase.IDLE;
        screenshotPending = false;
        updateOverlay();
        if (message != null) Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

    private void showOverlay(boolean show) {
        if (overlay != null && !show) {
            windows.removeViewImmediate(overlay);
            overlay = null;
        }
        if (!show || overlay != null || windows == null) return;
        overlay = new TextView(this);
        overlay.setGravity(Gravity.CENTER);
        overlay.setTextSize(14);
        overlay.setTextColor(Color.WHITE);
        overlay.setPadding(dp(12), dp(8), dp(12), dp(8));
        GradientDrawable background = new GradientDrawable();
        background.setColor(Color.rgb(23, 107, 98));
        background.setCornerRadius(dp(16));
        overlay.setBackground(background);
        overlay.setOnClickListener(view -> onOverlayClick());
        updateOverlay();
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        params.y = dp(8);
        windows.addView(overlay, params);
    }

    private void updateOverlay() {
        if (overlay != null) {
            overlay.setText(switch (phase) {
                case IDLE -> "开始选座";
                case RESULT -> "核对结果 · 停止";
                default -> "等待中 · 停止";
            });
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
