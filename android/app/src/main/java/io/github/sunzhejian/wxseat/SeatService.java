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
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

public final class SeatService extends AccessibilityService {
    private static final String WECHAT = "com.tencent.mm";
    private static final long SELECTION_TIMEOUT = 650;
    private static final long RESULT_TIMEOUT = 8000;
    private static final long SCREENSHOT_INTERVAL = 370;
    private static final long INSPECTION_LENGTH = 180_000;
    private static final long NAVIGATION_TIMEOUT = 5500;
    private static final long ROOM_LOAD_TIMEOUT = 18_000;
    private static final long VISUAL_TIMEOUT = 12000;
    private static final long AUTO_VISUAL_INTERVAL = 1000;
    private static final long TAB_RETRY_DELAY = 1500;
    private static final int MAX_TAB_RETRIES = 3;
    private static boolean connected;
    private static long inspectionUntil;
    private static String lastInspection;
    private static String lastVision;

    private enum Phase {
        IDLE, ROOMS, TO_HOME, TO_ROOMS, TO_ROOM, SCAN, PRESELECT, RESULT, REFRESH,
        VISUAL_ROOMS, VISUAL_TO_ROOM, VISUAL_SCAN, VISUAL_PRESELECT, VISUAL_RESULT
    }

    private record Element(String name, String key, Rect bounds) {}
    private record VisibleRoster(int windowId, Rect bounds, long observedAt) {}
    private record VisibleMap(int windowId, VisualSeatMap.Controls controls, long observedAt) {}

    static boolean connected() { return connected; }

    static void beginInspection() {
        inspectionUntil = SystemClock.uptimeMillis() + INSPECTION_LENGTH;
        lastInspection = "正在等待微信切到前台。";
    }

    static String inspectionSummary() { return lastInspection; }
    static String visionSummary() { return lastVision; }

    private static final class Page {
        final int windowId;
        final Rect bounds;
        final List<Element> elements = new ArrayList<>();
        final Set<String> labels = new HashSet<>();
        final StringBuilder text = new StringBuilder();
        int visited;
        boolean browserView;
        private List<RoomRoster.Room> roster;

        Page(int windowId, Rect bounds) {
            this.windowId = windowId;
            this.bounds = bounds;
        }

        Element control(String name) {
            Element match = null;
            for (Element element : elements) {
                if (!element.key.equals(name)) continue;
                if (match == null || match.bounds.contains(element.bounds)) {
                    match = element;
                } else if (!element.bounds.contains(match.bounds)) {
                    return null;
                }
            }
            return match;
        }

        boolean map() {
            return mapProblem() == null;
        }

        Element tab(String name) {
            Element bottom = null;
            for (Element element : elements) {
                if (element.key.equals(name) && (bottom == null || element.bounds.top > bottom.bounds.top)) {
                    bottom = element;
                }
            }
            return bottom;
        }

        private boolean bottomTabs() {
            Element home = tab("首页"), rooms = tab("选座"), rules = tab("规则");
            if (home == null || rooms == null || rules == null) return false;
            return home.bounds.centerX() < rooms.bounds.centerX()
                    && rooms.bounds.centerX() < rules.bounds.centerX()
                    && Math.abs(home.bounds.centerY() - rooms.bounds.centerY()) <= rooms.bounds.height()
                    && Math.abs(rules.bounds.centerY() - rooms.bounds.centerY()) <= rooms.bounds.height();
        }

        boolean roomList() {
            return bottomTabs() && elements.stream().anyMatch(element -> element.key.startsWith("默认分组"));
        }

        boolean home() {
            return bottomTabs() && !roomList() && (labels.contains("常用座位")
                    || labels.contains("您还没有选座哦") || activeReservation());
        }

        boolean activeReservation() {
            return labels.contains("待签到") || labels.contains("取消预定") || labels.contains("去签到")
                    || labels.contains("正在使用") || labels.contains("退座");
        }

        boolean traceintBrowser() {
            String all = SeatLogic.controlLabel(text.toString()).toLowerCase(java.util.Locale.ROOT);
            if (all.contains("webtraceintcom") || all.contains("traceintcom") || all.contains("我去图书馆")) {
                return true;
            }
            return browserView && (labels.contains("选座") || labels.contains("首页") || !roomName().isEmpty());
        }

        List<RoomRoster.Room> rooms() {
            if (roster != null) return roster;
            List<RoomRoster.Text> cells = new ArrayList<>();
            for (Element element : elements) {
                Rect b = element.bounds;
                cells.add(new RoomRoster.Text(element.key, b.left, b.top, b.right, b.bottom));
            }
            roster = RoomRoster.visibleRooms(cells, tab("选座").bounds.top);
            return roster;
        }

        boolean inRoom(String room) {
            return elements.stream().anyMatch(element -> element.key.equals(room)
                    || (element.key.startsWith(room) && element.key.endsWith("楼")));
        }

        String roomName() {
            for (Element element : elements) {
                String name = RoomRoster.roomName(element.key);
                if (!name.isEmpty()) return name;
            }
            return "";
        }

        Element legend() {
            Element marker = control("可选");
            if (marker != null && (control("有人") != null || control("已选") != null)) return marker;
            // Android WebView 有时把整行图例合成一个可访问文本节点。
            for (Element element : elements) {
                if (element.key.contains("可选") && (element.key.contains("有人") || element.key.contains("已选"))) {
                    return element;
                }
            }
            // 有些内核只公开提示和座号，图例图标本身不可访问。
            return control("请选择座位");
        }

        String mapProblem() {
            Element refresh = control("刷新");
            Element confirm = control("确认选座");
            if (refresh == null || confirm == null) {
                if (refresh == null && confirm == null) return "未读到刷新和确认按钮";
                return refresh == null ? "未读到刷新按钮" : "未读到确认按钮";
            }
            if (!browserView && labels.stream().noneMatch(label -> label.contains("自习室")
                    || label.contains("阅览室") || label.equals("请选择座位"))) return "未识别到自习室座位图";
            Element legend = legend();
            if (legend == null) return "未读到可选图例或选座提示";
            if (refresh.bounds.centerY() >= legend.bounds.bottom
                    || confirm.bounds.top <= legend.bounds.bottom) return "座位图控件顺序未识别";
            return elements.stream().anyMatch(element -> seatWithin(element, legend.bounds.bottom, confirm.bounds.top))
                    ? null : "未读到可见座号";
        }

        boolean selected(String seat) {
            Element marker = control(seat + "号");
            Element legend = legend();
            Element confirm = control("确认选座");
            return marker != null && confirm != null && marker.bounds.bottom <= confirm.bounds.top
                    && (legend == null || marker.bounds.bottom <= legend.bounds.bottom);
        }

        Map<String, SeatLogic.Box> seatBoxes() {
            Element legend = legend();
            Element confirm = control("确认选座");
            if (legend == null || confirm == null) return Map.of();
            int top = legend.bounds.bottom, bottom = confirm.bounds.top;
            Map<String, SeatLogic.Box> map = new LinkedHashMap<>();
            for (Element element : elements) {
                if (!seatWithin(element, top, bottom)) continue;
                Rect b = element.bounds;
                map.putIfAbsent(element.name, new SeatLogic.Box(b.left, b.top, b.right, b.bottom));
            }
            return map;
        }

        boolean success(String seat) {
            return labels.contains("预约成功")
                    || (labels.contains(seat + "号") && labels.contains("签到帮助")
                    && (labels.contains("去扫码") || labels.contains("二维码签到")));
        }
    }

    private static boolean seatWithin(Element element, int top, int bottom) {
        return SeatLogic.NUMBER.matcher(element.name).matches()
                && element.bounds.top >= top && element.bounds.bottom <= bottom;
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable tick = this::tick;
    private final Map<String, Long> rejected = new HashMap<>();
    private final Map<String, Long> emptyRooms = new HashMap<>();
    private final Map<String, Integer> emptyStrikes = new HashMap<>();
    private LinearLayout overlay;
    private WindowManager.LayoutParams overlayParams;
    private TextView overlayAction, overlayRefresh;
    private WindowManager windows;
    private Phase phase = Phase.IDLE;
    private boolean scheduled, screenshotPending, autoConfirm, keepAwake = true, alertSound = true;
    private boolean quietSeats;
    private boolean listReady, visualListReady, visualMapReady;
    private boolean fromList, fromVisualList, panEnabled, lookDown, refreshNeeded, waitingSettle, flippedThisPass;
    private Map<String, SeatLogic.Box> seatsBeforePan;
    private Map<String, SeatLogic.Box> settleSnapshot;
    private int moves, settleChecks, panSpeed;
    private long mapUnreadyUntil;
    private long lastListRefresh;
    private String enteringRoom = "";
    private final Map<SeatPreference.Side, Integer> doors = new EnumMap<>(SeatPreference.Side.class);
    private List<SeatPreference.Position> visionLayout = List.of();
    private MapVision.Features vision;
    private String overlayProblem;
    private VisualRosterReader visualReader;
    private VisibleRoster visibleRoster;
    private VisibleMap visibleMap;
    private VisualSeatMap.Controls activeVisualMap;
    private int[] mapPixels;
    private SeatLogic.Box visualSelectedBox;
    private String visualSelectedKey = "";
    private int visualEnteredBand = -1;
    private RosterRefresh.Tab expectedTab;
    private int refreshRounds, tabTapRetries;
    private boolean awaitingReturn;
    private long nextRound, lastTabTapAt;
    private boolean visualPending;
    private long visualStarted;
    private long previewUntil;
    private String recognitionIssue;
    private int missedPages;
    private long visualRevision, nextVisualCheck, visualDeadline;
    private long generation, lastScreenshot, lastRefresh, scanAfter, deadline, occupiedUntil;
    private int selectedWindow, interval;
    private String selectedSeat = "";

    @Override protected void onServiceConnected() {
        connected = true;
        windows = getSystemService(WindowManager.class);
        schedule(0);
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        CharSequence owner = event.getPackageName();
        if (owner != null && WECHAT.contentEquals(owner)
                && event.getEventType() == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            visualRevision++;
            visibleRoster = null;
            visibleMap = null;
            recognitionIssue = null;
            missedPages = 0;
            if (phase == Phase.IDLE) nextVisualCheck = 0;
        }
        if (phase == Phase.IDLE && windows != null) schedule(120);
    }

    @Override public void onInterrupt() {
        finish(null);
    }

    @Override public void onDestroy() {
        connected = false;
        inspectionUntil = 0;
        generation++;
        phase = Phase.IDLE;
        handler.removeCallbacks(tick);
        showOverlay(false);
        if (visualReader != null) visualReader.close();
        super.onDestroy();
    }

    private void schedule(long wait) {
        if (scheduled) return;
        scheduled = true;
        handler.postDelayed(tick, wait);
    }

    private void tick() {
        scheduled = false;
        long now = SystemClock.uptimeMillis();
        Page page = readPage();
        overlayProblem = page == null ? null : page.mapProblem();
        boolean map = page != null && overlayProblem == null;
        listReady = page != null && !map && page.roomList();
        boolean inspecting = now < inspectionUntil;
        boolean inTraceint = page != null && page.traceintBrowser();
        if (page == null || page.windowId != selectedWindow || listReady || page.home()) previewUntil = 0;
        boolean preview = phase == Phase.IDLE && now < previewUntil;
        if (page == null || map || listReady || page.home()) {
            visibleMap = null;
            visibleRoster = null;
            recognitionIssue = null;
            missedPages = 0;
        }
        visualListReady = !map && !listReady && visibleRosterReady(page, now);
        visualMapReady = !map && !listReady && !visualListReady && visibleMapReady(page, now);
        if (!preview && !map && !listReady && phase == Phase.IDLE && (inspecting || inTraceint) && canReadVisualRoster(page)) {
            requestVisualRoster(page, now, inspecting ? SCREENSHOT_INTERVAL : AUTO_VISUAL_INTERVAL);
        }
        if (!preview && inspecting && page != null && phase == Phase.IDLE) {
            lastInspection = map ? "已读到微信座位图，可以在页面上开始选座。"
                    : listReady ? "已读到自习室列表，可点「刷新列表」或「开始等空位」。"
                    : visualListReady ? "已从画面识别到自习室列表，可点「视觉等空位」或「刷新列表」。"
                    : visualMapReady ? "已从画面识别到座位图，可点「视觉选座」。"
                    : recognitionIssue != null ? recognitionIssue
                    : "请打开微信自习室列表或座位图，等待画面识别。";
        }
        boolean selecting = phase == Phase.PRESELECT && page != null
                && page.windowId == selectedWindow && page.control("确认选座") != null;
        showOverlay(preview || map || listReady || visualListReady || visualMapReady || selecting || (inTraceint && page != null)
                || ((inspecting || waitingForRooms() || isVisualActive()) && page != null));
        if (positionOverlay(page, map || selecting)) {
            schedule(90);
            return;
        }
        if (phase != Phase.IDLE) {
            if (page == null) {
                finish(phase == Phase.RESULT || phase == Phase.VISUAL_RESULT
                        ? "已点击确认，请回微信核对预约。" : "已离开微信，等待已停止。");
            } else if (isVisualActive() && SeatLogic.feedback(page.text.toString(), false) == SeatLogic.Feedback.PAUSE) {
                finish("微信提示限频、验证或需手动处理，已停止。");
            } else if (phase == Phase.REFRESH || phase == Phase.VISUAL_ROOMS) {
                processRosterRefresh(page, now);
            } else if (phase == Phase.VISUAL_TO_ROOM) {
                processVisualToRoom(page, now);
            } else if (phase == Phase.VISUAL_SCAN || phase == Phase.VISUAL_PRESELECT || phase == Phase.VISUAL_RESULT) {
                processVisualMap(page, now);
            } else if (phase == Phase.RESULT) {
                checkResult(page, now);
            } else if (waitingForRooms()) {
                processRooms(page, now, map);
            } else if (page.windowId != selectedWindow || (!enteringRoom.isEmpty()
                    && !page.roomName().isEmpty() && !page.inRoom(enteringRoom))) {
                finish("座位图已切换，等待已停止。");
            } else if ((!map && phase == Phase.SCAN) || page.control("确认选座") == null) {
                if (mapUnreadyUntil == 0) mapUnreadyUntil = now + 1500;
                if (now >= mapUnreadyUntil) finish("座位图暂时不可读，已停止。请调整地图后重新开始。");
            } else {
                mapUnreadyUntil = 0;
                processMap(page, now);
            }
        }
        updateOverlay();
        schedule(phase == Phase.IDLE ? 650 : 95);
    }

    private boolean isVisualActive() {
        return phase == Phase.REFRESH || phase == Phase.VISUAL_ROOMS || phase == Phase.VISUAL_TO_ROOM
                || phase == Phase.VISUAL_SCAN || phase == Phase.VISUAL_PRESELECT || phase == Phase.VISUAL_RESULT;
    }

    private boolean canReadVisualRoster(Page page) {
        return page != null && !page.bounds.isEmpty() && !page.map()
                && SeatLogic.feedback(page.text.toString(), false) == SeatLogic.Feedback.WAIT;
    }

    private boolean visibleRosterReady(Page page, long now) {
        return visibleRoster != null && canReadVisualRoster(page) && !page.home()
                && visibleRoster.windowId == page.windowId && page.bounds.equals(visibleRoster.bounds)
                && now - visibleRoster.observedAt < VISUAL_TIMEOUT;
    }

    private boolean visibleMapReady(Page page, long now) {
        return visibleMap != null && canReadVisualRoster(page) && !page.home()
                && visibleMap.windowId == page.windowId && page.bounds.equals(rect(visibleMap.controls.window()))
                && now - visibleMap.observedAt < VISUAL_TIMEOUT;
    }

    private void processRosterRefresh(Page page, long now) {
        if (page.home() && page.activeReservation()) {
            finish("微信首页显示已有座位，已停止刷新。");
            return;
        }
        if (page.windowId != selectedWindow || !canReadVisualRoster(page) || now >= visualDeadline) {
            finish(phase == Phase.VISUAL_ROOMS ? "无法核对首页或选座列表，视觉等座已停止。" : "无法核对首页或选座列表，已停止刷新。");
            return;
        }
        if (page.labels.contains("加载中") || (!awaitingReturn && expectedTab == RosterRefresh.Tab.ROOMS
                && now < nextRound)) return;
        if (phase == Phase.REFRESH && page.roomList()) {
            switchRosterTab(page, RosterRefresh.Tab.ROOMS, page.tab("首页").bounds, now);
        } else if (phase == Phase.REFRESH && page.home()) {
            switchRosterTab(page, RosterRefresh.Tab.HOME, page.tab("选座").bounds, now);
        } else {
            requestVisualRoster(page, now, SCREENSHOT_INTERVAL);
        }
    }

    private void processVisualToRoom(Page page, long now) {
        if (page.map() && page.windowId == selectedWindow && now < visualDeadline) {
            enteringRoom = page.roomName();
            fromVisualList = true;
            enterMap(page);
            return;
        }
        if (page.windowId != selectedWindow || !canReadVisualRoster(page)) {
            finish("页面已离开微信，视觉等座已停止。");
            return;
        }
        if (now >= visualDeadline) {
            // 未成功进入目标座位图，退回列表继续等其他房间。
            if (visualEnteredBand >= 0) markRoomEmpty("band_" + visualEnteredBand, now);
            returnToVisualRooms(now);
            return;
        }
        requestVisualRoster(page, now, SCREENSHOT_INTERVAL);
    }

    private void returnToVisualRooms(long now) {
        activeVisualMap = null;
        visualSelectedBox = null;
        visualSelectedKey = "";
        visualEnteredBand = -1;
        tabTapRetries = 0;
        lastTabTapAt = 0;
        awaitingReturn = false;
        expectedTab = RosterRefresh.Tab.ROOMS;
        nextRound = now + 260;
        nextVisualCheck = now + 260;
        visualDeadline = now + VISUAL_TIMEOUT;
        phase = Phase.VISUAL_ROOMS;
        updateOverlay();
    }

    private void enterVisualMap(VisualSeatMap.Controls controls, boolean visualList, long now) {
        activeVisualMap = controls;
        fromVisualList = visualList;
        enteringRoom = controls.roomName();
        selectedSeat = "";
        visualSelectedBox = null;
        visualSelectedKey = "";
        rejected.clear();
        lastRefresh = lastScreenshot = occupiedUntil = 0;
        scanAfter = now + 220;
        visionLayout = List.of();
        vision = null;
        moves = 0;
        settleChecks = 0;
        waitingSettle = false;
        flippedThisPass = false;
        seatsBeforePan = null;
        settleSnapshot = null;
        lookDown = true;
        refreshNeeded = !fromList && !fromVisualList;
        mapUnreadyUntil = 0;
        phase = Phase.VISUAL_SCAN;
        updateOverlay();
    }

    private void processVisualMap(Page page, long now) {
        if (activeVisualMap == null || page.windowId != selectedWindow
                || !page.bounds.equals(rect(activeVisualMap.window()))) {
            finish("座位图已切换，视觉选座已停止。");
            return;
        }
        if (phase == Phase.VISUAL_RESULT) {
            if (now >= deadline) {
                finish("已点击确认，请在微信核对预约结果。");
                return;
            }
            requestVisualRoster(page, now, SCREENSHOT_INTERVAL);
            return;
        }
        if (phase == Phase.VISUAL_PRESELECT && now >= deadline) {
            finish("未能核对预选状态，请在微信确认当前座位。");
            return;
        }
        if (mapUnreadyUntil != 0 && now >= mapUnreadyUntil) {
            finish("座位图持续不可读，已停止。请检查页面或调整地图缩放。");
            return;
        }
        if (screenshotPending || now < scanAfter || now - lastScreenshot < SCREENSHOT_INTERVAL
                || (refreshNeeded && lastRefresh != 0 && now - lastRefresh < interval)) return;
        if (mapUnreadyUntil == 0) mapUnreadyUntil = now + ROOM_LOAD_TIMEOUT;
        if (page.labels.contains("加载中")) return;
        rejected.entrySet().removeIf(entry -> entry.getValue() <= now);
        scanVisualMap(page);
    }

    private static Rect rect(SeatLogic.Box box) {
        return new Rect(box.left(), box.top(), box.right(), box.bottom());
    }

    private void scanVisualMap(Page captured) {
        long session = generation, revision = visualRevision;
        Phase action = phase;
        screenshotPending = true;
        lastScreenshot = SystemClock.uptimeMillis();
        takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(), new TakeScreenshotCallback() {
            @Override public void onSuccess(ScreenshotResult result) {
                if (session != generation || revision != visualRevision || phase != action) {
                    result.getHardwareBuffer().close();
                    if (session == generation) screenshotPending = false;
                    return;
                }
                try (HardwareBuffer buffer = result.getHardwareBuffer()) {
                    Bitmap pixels = copyScreenshot(buffer, result);
                    if (pixels == null) {
                        finish("无法读取座位图画面。");
                        return;
                    }
                    // 识别操作按钮、弹窗和目标座位必须使用同一帧。禁止沿用上次识别到的按钮直接点击。
                    var mode = action != Phase.VISUAL_PRESELECT ? VisualRosterReader.Mode.MAP
                            : autoConfirm ? VisualRosterReader.Mode.REQUIRE_NAME : VisualRosterReader.Mode.MANUAL_PREVIEW;
                    visualReader.read(pixels, captured.bounds, false, false, mode, getMainExecutor(), match -> {
                        if (session != generation) return;
                        screenshotPending = false;
                        if (phase != action || revision != visualRevision) return;
                        try {
                            handleVerifiedFrame(captured, pixels, match);
                        } catch (RuntimeException error) {
                            finish("视觉识别座位图失败，已停止。");
                        }
                    });
                } catch (RuntimeException error) {
                    if (session == generation) finish("无法读取微信座位图，已停止。");
                }
            }

            @Override public void onFailure(int code) {
                if (session != generation) return;
                screenshotPending = false;
                if (code != ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                    finish("无法截取微信座位图画面（" + code + "），已停止。");
                }
            }
        });
    }

    private void handleVerifiedFrame(Page captured, Bitmap pixels, VisualRosterReader.Result match) {
        long now = SystemClock.uptimeMillis();
        Page page = readPage();
        if (page == null || page.windowId != selectedWindow || !page.bounds.equals(captured.bounds)) {
            finish("微信窗口已切换，已停止选座。");
            return;
        }
        if (match == null || page.labels.contains("加载中")) return;
        if (match.paused()) {
            finish("微信显示验证、限频或已有预约提示，已停止。请在微信核对。");
            return;
        }
        if (match.feedback() != SeatLogic.Feedback.WAIT
                || SeatLogic.feedback(page.text.toString(), false) != SeatLogic.Feedback.WAIT) {
            finish("微信显示预约提示，请先核对当前状态。");
            return;
        }
        VisualSeatMap.Controls controls = match.mapControls();
        if (controls == null) return;
        if (!activeVisualMap.sameMap(controls)) {
            finish("房间或座位图位置已改变，已停止选座。");
            return;
        }
        activeVisualMap = controls;
        if (phase == Phase.VISUAL_PRESELECT) {
            if (now >= deadline || visualSelectedBox == null) return;
            if (!VisualSeatMap.isSeatSelectedGreen(pixels::getPixel, visualSelectedBox)) return;
            selectedSeat = controls.selectedSeat();
            String place = (controls.roomName() + (selectedSeat.isEmpty() ? "空位" : " " + selectedSeat + " 号")).trim();
            if (!autoConfirm) {
                previewFound(place);
            } else if (selectedSeat.isEmpty() || controls.roomName().isEmpty()
                    || !VisualSeatMap.isConfirmBlue(pixels::getPixel, controls.confirm())) {
                // 等待标题和按钮同步更新，超时后交给用户核对。
                return;
            } else if (tap(page, rect(controls.confirm()))) {
                phase = Phase.VISUAL_RESULT;
                deadline = now + ROOM_LOAD_TIMEOUT;
                nextVisualCheck = now + 360;
                updateOverlay();
            } else {
                finish("确认选座按钮不可操作，请在微信核对。");
            }
            return;
        }
        if (!controls.selectedSeat().isEmpty()) {
            finish("微信已显示预选座号，请先核对当前选择。");
            return;
        }
        if (refreshNeeded) {
            if (!tap(page, rect(controls.refresh()))) {
                finish("刷新按钮不可操作，视觉选座已停止。");
                return;
            }
            lastRefresh = now;
            refreshNeeded = false;
            mapUnreadyUntil = 0;
            scanAfter = now + 320;
            return;
        }
        handleVisualMapFrame(page, controls, pixels);
    }

    private void handleVisualMapFrame(Page page, VisualSeatMap.Controls controls, Bitmap pixels) {
        SeatLogic.Box area = controls.mapArea();
        int w = area.right() - area.left(), h = area.bottom() - area.top();
        if (mapPixels == null || mapPixels.length < w * h) mapPixels = new int[w * h];
        pixels.getPixels(mapPixels, 0, w, area.left(), area.top(), w, h);
        VisualSeatMap.GridResult grid = VisualSeatMap.detectCrop(mapPixels, area);
        long now = SystemClock.uptimeMillis();
        if (grid.occupiedSample().isEmpty()) {
            lastVision = "未找到稳定的座位网格，请调整座位图缩放。";
            return;
        }
        lastVision = "视觉识别到 " + grid.allPositions().size() + " 个座位位置，"
                + grid.vacantBoxes().size() + " 个疑似空位。";
        mapUnreadyUntil = 0;
        if (waitingSettle) {
            if (settleSnapshot == null) {
                settleSnapshot = grid.occupiedSample();
                scanAfter = now + 120;
                return;
            }
            if (!SeatLogic.viewSettled(settleSnapshot, grid.occupiedSample(), dp(3))) {
                if (settleChecks >= 4) {
                    finish("座位图仍在移动，请停稳后再试。");
                    return;
                }
                settleSnapshot = grid.occupiedSample();
                settleChecks++;
                scanAfter = now + 120;
                return;
            }
            waitingSettle = false;
            settleSnapshot = null;
            settleChecks = 0;
        }
        Map<String, SeatLogic.Box> available = new LinkedHashMap<>();
        for (Map.Entry<String, SeatLogic.Box> entry : grid.vacantBoxes().entrySet()) {
            SeatLogic.Box b = entry.getValue();
            if (!rejected.containsKey(entry.getKey()) && !obscured(new Rect(b.left(), b.top(), b.right(), b.bottom()))) {
                available.put(entry.getKey(), b);
            }
        }
        if (!available.isEmpty()) {
            List<SeatPreference.Position> layout = grid.allPositions();
            if (quietSeats && available.size() >= 3 && !layout.equals(visionLayout)) {
                visionLayout = layout;
                vision = MapVision.analyze(mapPixels, w, h, area.left(), area.top(), layout);
            }
            List<String> ranked = SeatPreference.rank(layout, new ArrayList<>(available.keySet()), doors, quietSeats, vision);
            for (String key : ranked) {
                SeatLogic.Box box = available.get(key);
                if (box != null && tap(page, new Rect(box.left(), box.top(), box.right(), box.bottom()))) {
                    visualSelectedKey = key;
                    visualSelectedBox = box;
                    deadline = now + (autoConfirm ? VISUAL_TIMEOUT : 4500);
                    scanAfter = now + 260;
                    phase = Phase.VISUAL_PRESELECT;
                    seatsBeforePan = null;
                    waitingSettle = false;
                    settleSnapshot = null;
                    return;
                }
            }
        }
        advanceVisualMap(page, controls, grid.occupiedSample(), now);
    }

    private void advanceVisualMap(Page page, VisualSeatMap.Controls controls,
                                  Map<String, SeatLogic.Box> currentSample, long now) {
        if ((fromVisualList || fromList) && lastRefresh == 0) {
            refreshNeeded = true;
            return;
        }
        boolean reachedEdge = seatsBeforePan != null && !SeatLogic.viewMoved(seatsBeforePan, currentSample, dp(10));
        if (reachedEdge && moves == 1 && !flippedThisPass && panEnabled) {
            lookDown = !lookDown;
            flippedThisPass = true;
            seatsBeforePan = null;
            moves = 0;
            reachedEdge = false;
        }
        SeatLogic.PanProfile profile = SeatLogic.panProfile(panSpeed);
        if (panEnabled && !reachedEdge && moves < 24
                && panArea(page, controls.mapArea().top(), controls.mapArea().bottom(), profile, currentSample)) {
            seatsBeforePan = currentSample;
            moves++;
            waitingSettle = true;
            settleSnapshot = null;
            settleChecks = 0;
            scanAfter = now + profile.dragMs() + profile.holdMs() + profile.settleMs();
            return;
        }
        seatsBeforePan = null;
        settleSnapshot = null;
        waitingSettle = false;
        flippedThisPass = false;
        moves = 0;
        settleChecks = 0;
        lookDown = !lookDown;
        if (fromList || fromVisualList) {
            SeatLogic.Box back = controls.back();
            if (back == null || !tap(page, new Rect(back.left(), back.top(), back.right(), back.bottom()))) {
                finish("本房间暂无空位，请手动返回列表继续等座。");
                return;
            }
            resumeList(now);
        } else {
            refreshNeeded = true;
        }
    }

    private void resumeList(long now) {
        mapPixels = null;
        activeVisualMap = null;
        rejected.clear();
        if (fromVisualList) {
            if (visualEnteredBand >= 0) markRoomEmpty("band_" + visualEnteredBand, now);
            returnToVisualRooms(now);
        } else {
            markRoomEmpty(enteringRoom, now);
            phase = Phase.TO_ROOMS;
            deadline = now + NAVIGATION_TIMEOUT;
        }
    }

    private void markRoomEmpty(String key, long now) {
        int strikes = emptyStrikes.getOrDefault(key, 0) + 1;
        emptyStrikes.put(key, strikes);
        long cooldown = strikes >= 2 ? 12_000L : 6_000L;
        emptyRooms.put(key, now + cooldown);
    }

    private void switchRosterTab(Page page, RosterRefresh.Tab active, Rect target, long now) {
        if (active != expectedTab) {
            // 微信 WebView 偶发忽略底部标签点击：停留在原标签超过 1.5 秒后自动微调重试，避免死等超时。
            if (lastTabTapAt > 0 && now - lastTabTapAt >= TAB_RETRY_DELAY && tabTapRetries < MAX_TAB_RETRIES) {
                tabTapRetries++;
                int nudgeY = tabTapRetries == 1 ? -dp(4) : tabTapRetries == 2 ? dp(4) : -dp(8);
                Rect adjusted = new Rect(target.left, target.top + nudgeY, target.right, target.bottom + nudgeY);
                if (tap(page, adjusted) || tap(page, target)) {
                    lastTabTapAt = now;
                    visualDeadline = Math.max(visualDeadline, now + VISUAL_TIMEOUT);
                }
            }
            return;
        }
        tabTapRetries = 0;
        if (active == RosterRefresh.Tab.ROOMS && awaitingReturn) {
            awaitingReturn = false;
            refreshRounds++;
            nextRound = Math.max(nextRound, now + 180);
            visualDeadline = nextRound + VISUAL_TIMEOUT;
            updateOverlay();
            return;
        }
        if (!tap(page, target)) {
            finish("底部标签不可点击，已停止刷新。");
            return;
        }
        lastTabTapAt = now;
        if (active == RosterRefresh.Tab.ROOMS) {
            nextRound = now + interval;
            expectedTab = RosterRefresh.Tab.HOME;
        } else {
            awaitingReturn = true;
            expectedTab = RosterRefresh.Tab.ROOMS;
        }
        visualDeadline = now + VISUAL_TIMEOUT;
    }

    private void recognitionFailed(String reason) {
        if (phase != Phase.IDLE) return;
        visibleMap = null;
        visibleRoster = null;
        visualMapReady = visualListReady = false;
        recognitionIssue = lastInspection = reason;
        updateOverlay();
    }

    private void requestVisualRoster(Page page, long now, long minInterval) {
        if (visualPending && phase == Phase.IDLE && now - visualStarted >= VISUAL_TIMEOUT) {
            generation++;
            visualPending = false;
            recognitionFailed("读取微信画面超时，请检查截屏权限，或点悬浮按钮重试。");
        }
        if (visualPending || now < nextVisualCheck) return;
        visualStarted = now;
        visualPending = true;
        nextVisualCheck = now + minInterval;
        long session = generation, revision = visualRevision;
        Phase requested = phase;
        boolean allowOcr = requested == Phase.IDLE || requested == Phase.VISUAL_RESULT;
        var mode = switch (requested) {
            case VISUAL_RESULT -> VisualRosterReader.Mode.RESULT;
            case VISUAL_TO_ROOM -> VisualRosterReader.Mode.ENTER;
            case TO_ROOM -> VisualRosterReader.Mode.ENTER_NAMED;
            default -> VisualRosterReader.Mode.BROWSE;
        };
        TakeScreenshotCallback callback = new TakeScreenshotCallback() {
            @Override public void onSuccess(ScreenshotResult result) {
                try (HardwareBuffer buffer = result.getHardwareBuffer()) {
                    if (session != generation || revision != visualRevision || phase != requested) {
                        if (session == generation) visualPending = false;
                        return;
                    }
                    if (visualReader == null) visualReader = new VisualRosterReader();
                    Bitmap image = copyScreenshot(buffer, result);
                    if (image == null) {
                        visualPending = false;
                        recognitionFailed("系统未返回可读画面，请重新打开微信选座页后点悬浮按钮重试。");
                        return;
                    }
                    if (!new Rect(0, 0, image.getWidth(), image.getHeight()).contains(page.bounds)) {
                        image.recycle();
                        visualPending = false;
                        recognitionFailed("微信窗口超出截图范围，请将微信切回全屏后重试。");
                        return;
                    }
                    visualReader.read(image, page.bounds, allowOcr, requested == Phase.VISUAL_ROOMS, mode,
                            getMainExecutor(), match -> {
                        if (session == generation) visualPending = false;
                        if (session == generation && revision == visualRevision && phase == requested && connected) {
                            handleVisualRoster(page, match);
                        }
                    });
                } catch (RuntimeException error) {
                    if (session == generation) {
                        visualPending = false;
                        recognitionFailed("画面识别暂不可用，请重试。若反复出现，请重新开启助手无障碍服务。");
                    }
                }
            }

            @Override public void onFailure(int code) {
                if (session == generation) visualPending = false;
                if (session == generation && code != ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                    recognitionFailed("系统截屏失败（" + code + "），请检查微信页面是否允许截屏及助手无障碍权限。");
                }
                if (session == generation && isVisualActive()
                        && code != ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT) {
                    finish("系统无法读取当前微信画面（" + code + "），已停止。");
                }
            }
        };
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(), callback);
        } catch (SecurityException denied) {
            visualPending = false;
            String message = "系统不允许截屏，请检查助手无障碍权限。";
            if (phase == Phase.IDLE) recognitionFailed(message);
            else finish(message);
        }
    }

    private void handleVisualRoster(Page captured, VisualRosterReader.Result match) {
        Page page = readPage();
        if (!canReadVisualRoster(page) || page.windowId != captured.windowId || !page.bounds.equals(captured.bounds)) return;
        long now = SystemClock.uptimeMillis();
        if (match != null && match.paused() && phase != Phase.IDLE) {
            finish("微信提示已有预约、验证或限频，请核对后再试。");
            return;
        }
        if (phase == Phase.VISUAL_RESULT && match != null) {
            if (match.feedback() == SeatLogic.Feedback.SUCCESS) {
                String room = activeVisualMap != null ? activeVisualMap.roomName() : enteringRoom;
                SeatAlert.notifyFound(this, alertSound);
                finish("微信显示预约成功，请按时到馆签到。");
                MailAlert.booked(this, room, selectedSeat);
                return;
            }
            if (match.feedback() == SeatLogic.Feedback.TAKEN) {
                if (!visualSelectedKey.isEmpty()) rejected.put(visualSelectedKey, now + 12_000);
                visualSelectedBox = null;
                visualSelectedKey = "";
                phase = Phase.VISUAL_SCAN;
                scanAfter = now + 260;
                updateOverlay();
                return;
            }
            return;
        }
        RosterRefresh.Screen screen = match == null ? null : match.screen();
        VisualSeatMap.Controls mapControls = match == null ? null : match.mapControls();
        if (screen != null && screen.active() == RosterRefresh.Tab.ROOMS) {
            visibleRoster = new VisibleRoster(page.windowId, page.bounds, now);
            visibleMap = null;
        } else if (mapControls != null) {
            visibleMap = new VisibleMap(page.windowId, mapControls, now);
            visibleRoster = null;
        } else {
            visibleRoster = null;
            visibleMap = null;
        }
        if (phase == Phase.IDLE) {
            visualListReady = !page.map() && !page.roomList() && visibleRosterReady(page, now);
            visualMapReady = !page.map() && !page.roomList() && !visualListReady && visibleMapReady(page, now);
            if (visualListReady || visualMapReady) {
                missedPages = 0;
                recognitionIssue = null;
                lastInspection = visualListReady ? "已识别自习室列表，可刷新列表或等空位。" : "已识别座位图，可点「视觉选座」。";
            } else if (match != null && match.paused()) {
                recognitionFailed("微信有验证、限频或已有预约提示，请先手动处理。");
            } else if (++missedPages >= 2) {
                recognitionFailed("未定位到选座控件，请完整显示列表底栏或座位图的图例和确认按钮，再点悬浮按钮重试。");
            }
            updateOverlay();
            return;
        }
        if (phase == Phase.TO_ROOM && mapControls != null && now < deadline
                && enteringRoom.equals(mapControls.roomName())) {
            selectedWindow = page.windowId;
            enterVisualMap(mapControls, false, now);
            return;
        }
        if (phase == Phase.VISUAL_TO_ROOM && mapControls != null && now < visualDeadline) {
            enterVisualMap(mapControls, true, now);
            return;
        }
        if (screen == null || (phase != Phase.REFRESH && phase != Phase.VISUAL_ROOMS)
                || page.windowId != selectedWindow) return;
        if (page.labels.contains("加载中") || now >= visualDeadline) return;
        // 视觉等空位模式下，在列表页看到右侧蓝色余位行时直接点击进房。
        if (phase == Phase.VISUAL_ROOMS && expectedTab == RosterRefresh.Tab.ROOMS
                && screen.active() == RosterRefresh.Tab.ROOMS && screen.heading() != null
                && match != null && !match.vacantRows().isEmpty()) {
            for (SeatLogic.Box row : match.vacantRows()) {
                int bandKey = ((row.top() + row.bottom()) / 2) / Math.max(1, dp(36));
                if (emptyRooms.getOrDefault("band_" + bandKey, 0L) > now) continue;
                if (tap(page, new Rect(row.left(), row.top(), row.right(), row.bottom()))) {
                    visualEnteredBand = bandKey;
                    phase = Phase.VISUAL_TO_ROOM;
                    visualDeadline = now + ROOM_LOAD_TIMEOUT;
                    nextVisualCheck = now + 450;
                    updateOverlay();
                    return;
                }
            }
        }
        SeatLogic.Box box = screen.tapTarget();
        switchRosterTab(page, screen.active(), new Rect(box.left(), box.top(), box.right(), box.bottom()), now);
    }

    private boolean waitingForRooms() {
        return phase == Phase.ROOMS || phase == Phase.TO_HOME || phase == Phase.TO_ROOMS || phase == Phase.TO_ROOM;
    }

    private void processRooms(Page page, long now, boolean map) {
        if (SeatLogic.feedback(page.text.toString(), false) == SeatLogic.Feedback.PAUSE) {
            finish("微信提示稍后重试、冷却期或需手动处理。");
            return;
        }
        if (phase != Phase.ROOMS && now >= deadline) {
            finish("微信没有及时显示预期页面，等座已停止。");
            return;
        }
        if (phase == Phase.TO_ROOM) {
            if (map && page.inRoom(enteringRoom)) {
                enterMap(page);
            } else if (!map && !page.roomList() && canReadVisualRoster(page)) {
                requestVisualRoster(page, now, SCREENSHOT_INTERVAL);
            }
            return;
        }
        if (page.labels.contains("加载中")) return;
        if (phase == Phase.TO_HOME) {
            if (page.home()) {
                if (page.activeReservation()) finish("微信首页显示已有座位，等座已停止。");
                else navigate(page, page.tab("选座").bounds, Phase.TO_ROOMS, now);
            }
            return;
        }
        if (phase == Phase.TO_ROOMS) {
            if (!listReady) return;
            if (page.rooms().isEmpty() && now < deadline - NAVIGATION_TIMEOUT + 1000) return;
            phase = Phase.ROOMS;
        }
        if (!listReady) {
            finish("已离开自习室列表，等座已停止。");
            return;
        }
        // 某些 XWeb 只开放分组和底栏，房间与余位整行被合并成无障碍文本。
        if (page.rooms().isEmpty()) {
            fromList = false;
            startVisualTabCycle(page.windowId, Phase.VISUAL_ROOMS, now);
            updateOverlay();
            return;
        }
        for (RoomRoster.Room room : page.rooms()) {
            if (room.vacancies() <= 0 || emptyRooms.getOrDefault(room.name(), 0L) > now) continue;
            enteringRoom = room.name();
            var title = room.title();
            navigate(page, new Rect(title.left(), title.top(), title.right(), title.bottom()), Phase.TO_ROOM, now);
            return;
        }
        if (lastListRefresh == 0 || now - lastListRefresh >= interval) {
            lastListRefresh = now;
            navigate(page, page.tab("首页").bounds, Phase.TO_HOME, now);
        }
    }

    private void enterMap(Page page) {
        selectedWindow = page.windowId;
        selectedSeat = "";
        rejected.clear();
        lastRefresh = lastScreenshot = scanAfter = occupiedUntil = mapUnreadyUntil = 0;
        visionLayout = List.of();
        vision = null;
        moves = 0;
        settleChecks = 0;
        waitingSettle = false;
        flippedThisPass = false;
        seatsBeforePan = null;
        settleSnapshot = null;
        lookDown = true;
        // 由列表刚进入时，先检查首屏。用户直接启动的座位图可能已过时。
        refreshNeeded = !fromList && !fromVisualList;
        phase = Phase.SCAN;
    }

    private void navigate(Page page, Rect target, Phase destination, long now) {
        if (tap(page, target)) {
            phase = destination;
            deadline = now + (destination == Phase.TO_ROOM ? ROOM_LOAD_TIMEOUT : NAVIGATION_TIMEOUT);
        } else {
            finish("微信页面按钮不可操作，等座已停止。");
        }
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
                    previewFound(selectedSeat + " 号");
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
        if (page.labels.contains("加载中") || screenshotPending || now < scanAfter) return;
        if (refreshNeeded) {
            if (lastRefresh != 0 && now - lastRefresh < interval) return;
            if (!tap(page, page.control("刷新").bounds)) {
                finish("刷新按钮不可操作。");
                return;
            }
            lastRefresh = now;
            refreshNeeded = false;
            seatsBeforePan = null;
            settleSnapshot = null;
            waitingSettle = false;
            flippedThisPass = false;
            moves = 0;
            settleChecks = 0;
            scanAfter = now + 240;
            return;
        }
        if (waitingSettle) {
            Map<String, SeatLogic.Box> currentSeats = page.seatBoxes();
            if (settleSnapshot == null) {
                settleSnapshot = currentSeats;
                scanAfter = now + 110;
                return;
            }
            if (!SeatLogic.viewSettled(settleSnapshot, currentSeats, dp(2))) {
                if (settleChecks >= 4) {
                    finish("座位图仍在移动，请停稳后再试。");
                    return;
                }
                settleSnapshot = currentSeats;
                settleChecks++;
                scanAfter = now + 110;
                return;
            }
            waitingSettle = false;
            settleSnapshot = null;
            settleChecks = 0;
        }
        rejected.entrySet().removeIf(entry -> entry.getValue() <= now);
        if (now - lastScreenshot >= SCREENSHOT_INTERVAL) {
            scan(page.seatBoxes());
        }
    }

    private void checkResult(Page page, long now) {
        SeatLogic.Feedback feedback = SeatLogic.feedback(page.text.toString(), page.success(selectedSeat));
        switch (feedback) {
            case SUCCESS -> {
                String room = enteringRoom, seat = selectedSeat;
                SeatAlert.notifyFound(this, alertSound);
                finish("微信显示 " + seat + " 号预约成功，请到馆签到。");
                MailAlert.booked(this, room, seat);
            }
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

    private void scan(Map<String, SeatLogic.Box> beforeBoxes) {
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
                            || !SeatLogic.viewSettled(beforeBoxes, page.seatBoxes(), dp(3))
                            || page.labels.contains("加载中")
                            || SeatLogic.feedback(page.text.toString(), false) != SeatLogic.Feedback.WAIT) return;
                    Bitmap pixels = copyScreenshot(buffer, result);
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

    private static Bitmap copyScreenshot(HardwareBuffer buffer, ScreenshotResult result) {
        Bitmap hardware = Bitmap.wrapHardwareBuffer(buffer, result.getColorSpace());
        if (hardware == null) return null;
        try {
            return hardware.copy(Bitmap.Config.ARGB_8888, false);
        } finally {
            hardware.recycle();
        }
    }

    private void choose(Page page, Bitmap pixels) {
        int top = page.legend().bounds.bottom;
        int bottom = page.control("确认选座").bounds.top;
        Map<String, SeatPreference.Position> positions = new LinkedHashMap<>();
        Map<String, Rect> available = new LinkedHashMap<>();
        for (Element element : page.elements) {
            Rect box = element.bounds;
            if (!seatWithin(element, top, bottom) || box.left < 0
                    || box.right > pixels.getWidth() || box.bottom > pixels.getHeight()
                    || obscured(box)) continue;
            positions.putIfAbsent(element.name, new SeatPreference.Position(
                    element.name, box.exactCenterX(), box.exactCenterY(), box.width(), box.height()));
            if (!rejected.containsKey(element.name)
                    && SeatLogic.isVacant(pixels::getPixel, box.left, box.top, box.right, box.bottom)) {
                available.putIfAbsent(element.name, box);
            }
        }
        List<SeatPreference.Position> layout = new ArrayList<>(positions.values());
        if (quietSeats && available.size() >= 3 && !layout.equals(visionLayout)) {
            visionLayout = layout;
            int imageTop = Math.max(0, top);
            int imageHeight = Math.min(pixels.getHeight(), bottom) - imageTop;
            vision = null;
            if (imageHeight > 0) {
                int[] colors = new int[pixels.getWidth() * imageHeight];
                pixels.getPixels(colors, 0, pixels.getWidth(), 0, imageTop, pixels.getWidth(), imageHeight);
                vision = MapVision.analyze(colors, pixels.getWidth(), imageHeight, 0, imageTop, layout);
            }
            lastVision = vision == null ? "当前画面未识别到入口或过道。"
                    : "地图识别到 " + vision.entrances().size() + " 处入口，" + vision.aisles().size() + " 个过道段。";
        }
        List<String> ranked = SeatPreference.rank(layout,
                new ArrayList<>(available.keySet()), doors, quietSeats, vision);
        for (String seat : ranked) {
            if (tap(page, available.get(seat))) {
                selectedSeat = seat;
                deadline = SystemClock.uptimeMillis() + SELECTION_TIMEOUT;
                phase = Phase.PRESELECT;
                seatsBeforePan = null;
                waitingSettle = false;
                settleSnapshot = null;
                return;
            }
        }
        advanceMap(page);
    }

    private void advanceMap(Page page) {
        long now = SystemClock.uptimeMillis();
        if ((fromList || fromVisualList) && lastRefresh == 0) {
            refreshNeeded = true;
            return;
        }
        Map<String, SeatLogic.Box> currentSeats = page.seatBoxes();
        boolean reachedEdge = seatsBeforePan != null && !SeatLogic.viewMoved(seatsBeforePan, currentSeats, dp(10));
        if (reachedEdge && moves == 1 && !flippedThisPass && panEnabled) {
            // 起手即顶在边缘时，立即转向扫完另一侧和中间排，不必等下轮刷新。
            lookDown = !lookDown;
            flippedThisPass = true;
            seatsBeforePan = null;
            moves = 0;
            reachedEdge = false;
        }
        SeatLogic.PanProfile profile = SeatLogic.panProfile(panSpeed);
        if (panEnabled && !reachedEdge && moves < 30 && pan(page, profile, currentSeats)) {
            seatsBeforePan = currentSeats;
            moves++;
            waitingSettle = true;
            settleSnapshot = null;
            settleChecks = 0;
            scanAfter = now + profile.dragMs() + profile.holdMs() + profile.settleMs();
            return;
        }

        seatsBeforePan = null;
        settleSnapshot = null;
        waitingSettle = false;
        flippedThisPass = false;
        moves = 0;
        settleChecks = 0;
        lookDown = !lookDown;
        if (fromList || fromVisualList) {
            Element back = page.control("返回");
            if (back == null || !tap(page, back.bounds)) {
                finish("本房间暂未找到空位。请回到自习室列表继续等座。");
                return;
            }
            resumeList(now);
        } else {
            refreshNeeded = true;
        }
    }

    private boolean pan(Page page, SeatLogic.PanProfile profile, Map<String, SeatLogic.Box> currentSeats) {
        return panArea(page, page.legend().bounds.bottom, page.control("确认选座").bounds.top, profile, currentSeats);
    }

    private boolean panArea(Page page, int top, int bottom, SeatLogic.PanProfile profile,
                            Map<String, SeatLogic.Box> currentSeats) {
        int span = bottom - top;
        if (span < dp(120)) return false;
        Rect screen = activeBounds(page);
        if (screen == null) return false;
        int upper = top + Math.round(span * profile.upperRatio());
        int lower = top + Math.round(span * profile.lowerRatio());
        int startY = lookDown ? lower : upper;
        int endY = lookDown ? upper : lower;
        int x = SeatLogic.chooseDragX(screen.left, screen.right, startY, currentSeats.values(), dp(4));
        if (!screen.contains(x, upper) || !screen.contains(x, lower)
                || obscured(new Rect(x - 1, upper, x + 1, lower))) {
            x = screen.left + screen.width() * 2 / 3;
            if (!screen.contains(x, upper) || !screen.contains(x, lower)
                    || obscured(new Rect(x - 1, upper, x + 1, lower))) return false;
        }
        Path dragPath = new Path();
        dragPath.moveTo(x, startY);
        for (int y : SeatLogic.panTrajectory(startY, endY, 12)) {
            dragPath.lineTo(x, y);
        }
        GestureDescription.StrokeDescription dragStroke = new GestureDescription.StrokeDescription(
                dragPath, 0, profile.dragMs(), true);
        int finalX = x;
        long session = generation;
        return dispatchGesture(new GestureDescription.Builder().addStroke(dragStroke).build(),
                new GestureResultCallback() {
                    @Override public void onCompleted(GestureDescription gestureDescription) {
                        Path holdPath = new Path();
                        holdPath.moveTo(finalX, endY);
                        holdPath.lineTo(finalX, endY);
                        boolean active = session == generation && (phase == Phase.SCAN || phase == Phase.VISUAL_SCAN);
                        long holdDuration = active ? profile.holdMs() : 10L;
                        GestureDescription.StrokeDescription holdStroke =
                                dragStroke.continueStroke(holdPath, 0, holdDuration, false);
                        dispatchGesture(new GestureDescription.Builder().addStroke(holdStroke).build(), null, null);
                    }
                }, handler);
    }

    private Rect activeBounds(Page page) {
        AccessibilityNodeInfo current = wechatRoot();
        if (current == null) return null;
        try {
            if (current.getWindowId() != page.windowId) return null;
            Rect rootBounds = new Rect();
            current.getBoundsInScreen(rootBounds);
            return rootBounds.equals(page.bounds) ? rootBounds : null;
        } finally {
            current.recycle();
        }
    }

    private boolean tap(Page page, Rect target) {
        if (target.isEmpty() || overlayBounds().contains(target.centerX(), target.centerY())) return false;
        Rect screen = activeBounds(page);
        if (screen == null || !screen.contains(target.centerX(), target.centerY())) return false;
        Path path = new Path();
        path.moveTo(target.centerX(), target.centerY());
        return dispatchGesture(new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, 55)).build(), null, null);
    }

    private boolean obscured(Rect box) {
        return Rect.intersects(box, overlayBounds());
    }

    private Rect overlayBounds() {
        if (overlay == null) return new Rect();
        int[] location = new int[2];
        overlay.getLocationOnScreen(location);
        return new Rect(location[0], location[1],
                location[0] + overlay.getWidth(), location[1] + overlay.getHeight());
    }

    // 短屏和大字号下，顶部悬浮条可能盖住「刷新」。先让开，下一帧再派发手势。
    private boolean positionOverlay(Page page, boolean nativeMap) {
        if (page == null || overlay == null || overlayParams == null
                || !overlay.isAttachedToWindow() || overlay.getWidth() == 0) return false;
        Rect bar = overlayBounds();
        int startY = bar.top - overlayParams.y;
        int y = dp(8);
        int x = 0;
        int origin = bar.centerX() - overlayParams.x;
        if (nativeMap) {
            Element refresh = page.control("刷新"), back = page.control("返回");
            if (refresh == null) return false;
            Rect target = new Rect(refresh.bounds);
            if (back != null) target.union(back.bounds);
            int top = startY + y;
            if (top < target.bottom && top + bar.height() > target.top) {
                int rightEdge = page.bounds.right - dp(8) - bar.width() / 2;
                int leftEdge = page.bounds.left + dp(8) + bar.width() / 2;
                if (rightEdge - bar.width() / 2 > target.right) x = rightEdge - origin;
                else if (leftEdge + bar.width() / 2 < target.left) x = leftEdge - origin;
                else y = target.bottom - startY + dp(4);
            }
        }
        if (overlayParams.y == y && Math.abs(overlayParams.x - x) <= 1) return false;
        overlayParams.x = x;
        overlayParams.y = y;
        try {
            windows.updateViewLayout(overlay, overlayParams);
        } catch (IllegalArgumentException | WindowManager.BadTokenException error) {
            if (phase != Phase.IDLE) finish("悬浮按钮位置异常，已停止。");
        }
        return true;
    }

    private Page readPage() {
        AccessibilityNodeInfo root = wechatRoot();
        if (root == null) return null;
        try {
            Rect bounds = new Rect();
            root.getBoundsInScreen(bounds);
            Page page = new Page(root.getWindowId(), bounds);
            inspect(root, page, 0);
            return page;
        } finally {
            root.recycle();
        }
    }

    private AccessibilityNodeInfo wechatRoot() {
        AccessibilityNodeInfo active = getRootInActiveWindow();
        if (active != null) {
            String owner = String.valueOf(active.getPackageName());
            if (WECHAT.equals(owner)) return active;
            active.recycle();
            // 无障碍悬浮层可能短暂成为活动节点。其他应用在前台时不向后台微信派发手势。
            if (!getPackageName().equals(owner)) return null;
        }
        List<AccessibilityWindowInfo> candidates = getWindows();
        AccessibilityNodeInfo matched = null;
        for (AccessibilityWindowInfo window : candidates) {
            try {
                if (matched != null || window.getType() != AccessibilityWindowInfo.TYPE_APPLICATION
                        || !window.isFocused()) continue;
                AccessibilityNodeInfo root = window.getRoot();
                if (root == null) continue;
                if (WECHAT.equals(String.valueOf(root.getPackageName()))) {
                    matched = root;
                } else {
                    root.recycle();
                }
            } finally {
                window.recycle();
            }
        }
        return matched;
    }

    private void inspect(AccessibilityNodeInfo node, Page page, int depth) {
        if (++page.visited > 3200 || depth > 65 || !node.isVisibleToUser()) return;
        String type = String.valueOf(node.getClassName()).toLowerCase(java.util.Locale.ROOT);
        page.browserView |= type.contains("webview") || type.contains("xweb")
                || type.contains("xwalk") || type.contains("chromium");
        CharSequence value = node.getText();
        if (value == null || value.length() == 0) value = node.getContentDescription();
        String label = value == null ? "" : value.toString().replace('\u00a0', ' ').trim();
        if (!label.isEmpty()) {
            label = label.replaceAll("([0-9])\\s+号$", "$1号");
            page.text.append(label).append('\n');
            Rect bounds = new Rect();
            node.getBoundsInScreen(bounds);
            if (!bounds.isEmpty()) page.elements.add(new Element(label, SeatLogic.controlLabel(label), bounds));
            page.labels.add(label);
        }
        for (int i = 0; i < node.getChildCount() && page.visited <= 3200; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) continue;
            try {
                inspect(child, page, depth + 1);
            } finally {
                child.recycle();
            }
        }
    }

    private void onOverlayClick(boolean refreshOnly) {
        if (phase == Phase.IDLE && SystemClock.uptimeMillis() < previewUntil) {
            Toast.makeText(this, "请在微信底部点「确认选座」。", Toast.LENGTH_SHORT).show();
            return;
        }
        if (phase != Phase.IDLE) {
            finish(phase == Phase.RESULT || phase == Phase.VISUAL_RESULT
                    ? "已停止。请核对刚才的预约结果。" : "已停止等待。");
            return;
        }
        long now = SystemClock.uptimeMillis();
        Page page = readPage();
        boolean map = page != null && page.map();
        boolean rooms = page != null && !map && page.roomList();
        boolean vRooms = !map && !rooms && visibleRosterReady(page, now);
        boolean vMap = !map && !rooms && !vRooms && visibleMapReady(page, now);
        if (refreshOnly && !rooms && !vRooms) {
            finish("请返回自习室列表，再点「刷新列表」。");
            return;
        }
        if (!map && !rooms && !vRooms && !vMap) {
            if (page == null) finish("请将微信置于前台。");
            else {
                beginInspection();
                generation++;
                visualPending = false;
                recognitionIssue = null;
                missedPages = 0;
                nextVisualCheck = 0;
                lastInspection = "正在识别微信自习室列表或座位图…";
                handler.removeCallbacks(tick);
                scheduled = false;
                schedule(0);
            }
            return;
        }
        SharedPreferences preferences = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
        interval = Math.max(1000, preferences.getInt(MainActivity.INTERVAL, 1000));
        autoConfirm = preferences.getBoolean(MainActivity.AUTO, false);
        panEnabled = preferences.getBoolean(MainActivity.PAN, true);
        panSpeed = preferences.getInt(MainActivity.PAN_SPEED, 0);
        keepAwake = preferences.getBoolean(MainActivity.KEEP_AWAKE, true);
        alertSound = preferences.getBoolean(MainActivity.ALERT_SOUND, true);
        quietSeats = preferences.getBoolean(SeatPreference.ENABLED, true);
        for (SeatPreference.Side side : SeatPreference.Side.values()) {
            doors.put(side, preferences.getInt(side.key(), 0));
        }
        fromList = rooms;
        fromVisualList = false;
        lastListRefresh = 0;
        enteringRoom = map ? page.roomName() : "";
        lastVision = null;
        emptyRooms.clear();
        emptyStrikes.clear();
        generation++;
        visualPending = false;
        lastInspection = null;
        if (refreshOnly) {
            startVisualTabCycle(page.windowId, Phase.REFRESH, now);
        } else if (vRooms) {
            startVisualTabCycle(page.windowId, Phase.VISUAL_ROOMS, now);
        } else if (vMap && visibleMap != null) {
            selectedWindow = page.windowId;
            enterVisualMap(visibleMap.controls(), false, now);
        } else if (map) {
            enterMap(page);
        } else {
            phase = Phase.ROOMS;
        }
        updateOverlay();
        handler.removeCallbacks(tick);
        scheduled = false;
        schedule(0);
    }

    private void startVisualTabCycle(int windowId, Phase targetPhase, long now) {
        selectedWindow = windowId;
        refreshRounds = 0;
        tabTapRetries = 0;
        lastTabTapAt = 0;
        awaitingReturn = false;
        nextRound = nextVisualCheck = 0;
        expectedTab = RosterRefresh.Tab.ROOMS;
        visualDeadline = now + VISUAL_TIMEOUT;
        phase = targetPhase;
    }

    private void previewFound(String place) {
        SeatAlert.notifyFound(this, alertSound);
        previewUntil = SystemClock.uptimeMillis() + 6500;
        lastInspection = null;
        finish("已预选" + (place.equals("空位") ? "" : " ") + place + "，请在微信确认。");
    }

    private void finish(String message) {
        generation++;
        phase = Phase.IDLE;
        screenshotPending = false;
        visualPending = false;
        visibleRoster = null;
        visibleMap = null;
        visualListReady = visualMapReady = false;
        mapPixels = null;
        activeVisualMap = null;
        visualSelectedBox = null;
        visualSelectedKey = "";
        updateOverlay();
        if (message != null) {
            String when = LocalDateTime.now().format(DateTimeFormatter.ofPattern("MM-dd HH:mm"));
            getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE).edit()
                    .putString("last_result", "上次操作  " + when + "\n" + message).apply();
            Toast.makeText(this, message, Toast.LENGTH_LONG).show();
        }
    }

    private void showOverlay(boolean show) {
        if (overlay != null && !show) {
            windows.removeViewImmediate(overlay);
            overlay = null;
            overlayParams = null;
            overlayAction = overlayRefresh = null;
        }
        if (!show || overlay != null || windows == null) return;
        overlay = new LinearLayout(this);
        overlay.setPadding(dp(3), dp(3), dp(3), dp(3));
        GradientDrawable bar = new GradientDrawable();
        bar.setColor(Color.argb(232, 16, 46, 42));
        bar.setCornerRadius(dp(19));
        bar.setStroke(dp(1), Color.argb(70, 255, 255, 255));
        overlay.setBackground(bar);
        overlay.setElevation(dp(4));

        overlayAction = overlayButton(Color.rgb(20, 118, 105));
        overlayAction.setOnClickListener(view -> onOverlayClick(false));
        overlay.addView(overlayAction);
        overlayRefresh = overlayButton(Color.rgb(42, 86, 80));
        overlayRefresh.setText("刷新列表");
        overlayRefresh.setOnClickListener(view -> onOverlayClick(true));
        LinearLayout.LayoutParams refreshLayout = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        refreshLayout.leftMargin = dp(5);
        overlay.addView(overlayRefresh, refreshLayout);
        overlayParams = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT);
        overlayParams.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        overlayParams.y = dp(2);
        updateOverlay();
        try {
            windows.addView(overlay, overlayParams);
        } catch (WindowManager.BadTokenException | SecurityException error) {
            lastInspection = "当前系统没有显示助手悬浮按钮。可重新开关本助手的无障碍服务。";
            overlay = null;
            overlayParams = null;
            overlayAction = overlayRefresh = null;
        }
    }

    private TextView overlayButton(int bgColor) {
        TextView button = new TextView(this);
        button.setGravity(Gravity.CENTER);
        button.setTextSize(13);
        button.setMinHeight(dp(32));
        button.setMaxLines(1);
        button.setAutoSizeTextTypeUniformWithConfiguration(11, 14, 1, TypedValue.COMPLEX_UNIT_DIP);
        button.setTextColor(Color.WHITE);
        button.setPadding(dp(10), dp(3), dp(10), dp(3));
        GradientDrawable background = new GradientDrawable();
        background.setColor(bgColor);
        background.setCornerRadius(dp(16));
        button.setBackground(background);
        return button;
    }

    private void updateOverlay() {
        if (overlay != null) {
            String caption = switch (phase) {
                case IDLE -> SystemClock.uptimeMillis() < previewUntil ? "已预选 · 请在微信确认"
                        : listReady ? "开始等空位"
                        : visualListReady ? "视觉等空位"
                        : overlayProblem == null ? "开始选座"
                        : visualMapReady ? "视觉选座"
                        : recognitionIssue != null ? "未识别 · 点此重试"
                        : "识别选座页…";
                case ROOMS, TO_HOME, TO_ROOMS -> "列表等座 · 停止";
                case VISUAL_ROOMS -> "视觉等座(" + refreshRounds + ") · 停止";
                case TO_ROOM, VISUAL_TO_ROOM -> "进入自习室 · 停止";
                case RESULT, VISUAL_RESULT -> "核对结果 · 停止";
                case REFRESH -> "已刷 " + refreshRounds + " 轮 · 停止";
                case VISUAL_SCAN, VISUAL_PRESELECT -> "视觉选座 · 停止";
                default -> "等待中 · 停止";
            };
            if (!caption.contentEquals(overlayAction.getText())) overlayAction.setText(caption);
            boolean both = phase == Phase.IDLE && (listReady || visualListReady);
            overlayRefresh.setVisibility(both ? TextView.VISIBLE : TextView.GONE);
            int available = Math.max(dp(100), getResources().getDisplayMetrics().widthPixels - dp(32));
            int limit = both ? (available - dp(6)) / 2 : available;
            if (overlayAction.getMaxWidth() != limit) overlayAction.setMaxWidth(limit);
            if (overlayRefresh.getMaxWidth() != limit) overlayRefresh.setMaxWidth(limit);
            // 运行中自动保持屏幕常亮，避免手机息屏锁屏中断等座；停止后立即恢复省电。
            if (overlayParams != null && windows != null && overlay.isAttachedToWindow()) {
                int desiredFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | (phase != Phase.IDLE && keepAwake ? WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON : 0);
                if (overlayParams.flags != desiredFlags) {
                    overlayParams.flags = desiredFlags;
                    try {
                        windows.updateViewLayout(overlay, overlayParams);
                    } catch (RuntimeException ignored) {}
                }
            }
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
