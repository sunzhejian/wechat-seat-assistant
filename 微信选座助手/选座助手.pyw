"""Windows 微信前台选座。F8 开始或再刷新一次，F10 停止。"""
import ctypes
import json
import os
import queue
import re
import sys
import threading
import time
from dataclasses import dataclass
from pathlib import Path
from statistics import median
from urllib.parse import parse_qs, urlsplit
from api_grabber import GlobalLeakRunner, GrabConfig
from map_vision import analyze_map
from mail_alert import MailConfig, send_mail, success_message
from seat_preference import DOOR_LABELS, Position, rank_seats
from room_roster import ROOM, normalize, visible_rooms
from traceint_api import (
    AUTH_QR_URL,
    SessionStore,
    TraceIntClient,
    exchange_code_for_cookie,
    is_cookie_expired,
    normalize_cookie,
    parse_cookie_expiry,
)

ctypes.windll.user32.SetProcessDpiAwarenessContext(ctypes.c_void_p(-4))

import numpy as np
from comtypes import COMError
from PIL import Image, ImageGrab, ImageTk
import tkinter as tk
from tkinter import ttk
import uiautomation as auto
from uiautomation.uiautomation import _AutomationClient
import win32api
import win32con
import win32gui
import win32process


PAUSE_NOTICE = re.compile(
    r"操作(?:过于|太)?频繁|访问(?:过于|太)?频繁|请求(?:过于|太)?频繁"
    r"|请稍后再试|安全验证|验证码|请重新登录|已有(?:有效)?预约|已有座位"
    r"|(?:退座|取消(?:预定|预约))[^\n。]{0,24}(?:分钟|秒)[^\n。]{0,12}(?:后|再次|重新)"
)
SEAT_TAKEN_NOTICE = re.compile(
    r"(?:当前|该|此)?座位[^\n：:，。！？]{0,12}(?:已经?被|已由|已让)"
    r"(?:人|他人|其他人|其他用户|别人|其他读者)?(?:预约|预订|预定|占用|抢占|选走)"
    r"|(?:已被他人|已被别人|被人)(?:预约|预订|预定|占用|抢占|选走)"
)
SUCCESS_NOTICE = re.compile(r"(?:^|[\r\n\ufffc])\s*预约成功\s*(?:$|[\r\n\ufffc])")
SELECTION_TIMEOUT = .65
ROOM_LIST = "/pages/reserve/index"
SEAT_MAP = "/pages/reserve/seatMap"
HOME_ROUTES = {"", "/", "/pages/index/index"}
PREFERENCE_FILE = Path(os.getenv("LOCALAPPDATA") or Path.home()) / "WechatSeatAssistant" / "seats.json"
# (上界比例, 下界比例, 分段步数, 每步间隔秒, 抬起前停顿消惯性秒, 抬起后初次稳定等待秒)
PAN_PROFILES = {
    "稳健防漏": (0.31, 0.69, 14, 0.018, 0.095, 0.14),
    "标准": (0.28, 0.72, 12, 0.016, 0.080, 0.12),
    "快速": (0.25, 0.75, 10, 0.014, 0.065, 0.10),
}
DEFAULT_PAN_SPEED = "稳健防漏"


def _pan_trajectory(start, end, steps):
    """使用缓出（ease-out）插值，末段自动减速，配合抬起前停顿消除 H5 惯性滑过头。"""
    steps = max(1, int(steps))
    points = []
    for step in range(1, steps + 1):
        t = step / steps
        eased = 1.0 - (1.0 - t) ** 2
        points.append(round(start + (end - start) * eased))
    if points[-1] != end:
        points[-1] = end
    return points


def _choose_drag_x(area, numbers, start_y):
    """尽量避开直接按在某个座号上起拖，减少误触或被座位元素拦截拖动。"""
    width = area.right - area.left
    candidates = [area.left + round(width * ratio) for ratio in (0.68, 0.50, 0.32, 0.82, 0.18)]
    for x in candidates:
        if not any(b.left - 4 <= x <= b.right + 4 and b.top - 4 <= start_y <= b.bottom + 4
                   for _, b in numbers):
            return x
    return candidates[0]


def _view_settled(prev_numbers, curr_numbers, max_drift=2):
    """判断两次采样之间座位图是否已停止惯性滑动。"""
    if len(prev_numbers) != len(curr_numbers):
        return False
    prev_map = {name: box for name, box in prev_numbers}
    curr_map = {name: box for name, box in curr_numbers}
    if prev_map.keys() != curr_map.keys():
        return False
    for name, a in prev_map.items():
        b = curr_map[name]
        if abs(a.left - b.left) > max_drift or abs(a.top - b.top) > max_drift:
            return False
    return True


def _view_moved(before, after, min_shift=10):
    """判断翻屏是否产生真实位移，忽略边缘弹性回弹导致的 1~4px 微抖动。"""
    before_map = {name: box for name, box in before}
    after_map = {name: box for name, box in after}
    if before_map.keys() != after_map.keys():
        return True
    shifts = [abs(after_map[name].top - before_map[name].top) for name in before_map]
    return bool(shifts) and median(shifts) >= min_shift


@dataclass(frozen=True)
class Box:
    left: int
    top: int
    right: int
    bottom: int

    @property
    def center(self):
        return ((self.left + self.right) // 2, (self.top + self.bottom) // 2)

    @classmethod
    def from_rect(cls, r):
        return cls(r.left, r.top, r.right, r.bottom)

    def inside(self, other):
        return (other.left <= self.left < self.right <= other.right
                and other.top <= self.top < self.bottom <= other.bottom)


def screen_box(b):
    return np.asarray(ImageGrab.grab((b.left, b.top, b.right, b.bottom), all_screens=True).convert("RGB"))


def looks_available(rgb):
    # 白底、深色数字。文字抗锯齿会在边缘产生少量彩色像素。
    if rgb.size == 0:
        return False
    low, high = rgb.min(axis=2), rgb.max(axis=2)
    return (np.mean(low >= 248) > .48 and np.mean(high < 165) > .008
            and np.mean(high - low > 75) < .20)


def looks_blue(rgb):
    r, g, b = rgb.astype(np.int16).transpose(2, 0, 1)
    return np.mean((b > 205) & (g > 100) & (b - r > 75)) > .35


class WechatPage:
    def __init__(self, hwnd, doc=None):
        self.hwnd = hwnd
        self.ui = _AutomationClient.instance().IUIAutomation
        self.doc = doc if doc is not None else self.document()

    def document(self):
        root = auto.ControlFromHandle(self.hwnd)
        condition = self.ui.CreateAndCondition(self.ui.CreatePropertyCondition(30003, 50030),
                                                self.ui.CreatePropertyCondition(30022, False))
        doc = root.Element.FindFirst(4, condition)
        if not doc:
            raise ValueError("请把电脑微信的选座网页放在最前面。")
        return auto.Control.CreateControlFromElement(doc)

    @classmethod
    def foreground(cls):
        hwnd = win32gui.GetForegroundWindow()
        _, pid = win32process.GetWindowThreadProcessId(hwnd)
        h = win32api.OpenProcess(0x0410, False, pid)
        try:
            process = os.path.basename(win32process.GetModuleFileNameEx(h, 0)).lower()
        finally:
            h.Close()
        if process != "wechatappex.exe":
            raise ValueError("先切到电脑微信的自习室列表或座位图，再按 F8。")
        return cls(hwnd)

    def location(self):
        url = urlsplit(self.doc.GetValuePattern().Value)
        if (url.scheme != "https" or url.hostname != "web.traceint.com"
                or url.path != "/web/index.html"):
            raise ValueError("当前页不属于「我去图书馆」。")
        route = urlsplit(url.fragment)
        return route.path, parse_qs(route.query, keep_blank_values=True)

    def check_foreground(self):
        if win32gui.GetForegroundWindow() != self.hwnd:
            raise ValueError("微信窗口失去焦点，已停止。")

    def check(self):
        self.check_foreground()
        if self.doc.IsOffscreen:
            raise ValueError("选座网页不可见，已停止。")
        self.location()

    def words(self):
        return self.doc.GetTextPattern().DocumentRange.GetText(-1) or ""

    def text_controls(self, restricted=None):
        area = restricted if restricted is not None else Box.from_rect(self.doc.BoundingRectangle)
        request = self.ui.CreateCacheRequest()
        request.AutomationElementMode = 0
        for prop in (30005, 30001):
            request.AddProperty(prop)
        condition = self.ui.CreatePropertyCondition(30003, 50020)
        if restricted is None:
            condition = self.ui.CreateOrCondition(condition, self.ui.CreatePropertyCondition(30003, 50000))
        result = self.doc.Element.FindAllBuildCache(4, condition, request)
        for i in range(result.Length):
            raw = result.GetElement(i)
            name, bounds = raw.CachedName or "", Box.from_rect(raw.CachedBoundingRectangle)
            if restricted is None and normalize(name) in ("首页", "选座", "规则"):
                # 微信的固定底栏可能把文字压到网页可视区边缘。
                bounds = Box(max(bounds.left, area.left), max(bounds.top, area.top),
                             min(bounds.right, area.right), min(bounds.bottom, area.bottom))
            if name and bounds.inside(area):
                yield name, bounds

    def click(self, b, stop, paths=None):
        self.check()
        if paths is not None and self.location()[0] not in paths:
            raise ValueError("选座页已切换，已停止。")
        x, y = self.visible_target(b)
        if stop.is_set():
            return False
        win32api.SetCursorPos((x, y))
        if stop.is_set() or win32gui.GetForegroundWindow() != self.hwnd:
            return False
        win32api.mouse_event(win32con.MOUSEEVENTF_LEFTDOWN, 0, 0)
        try:
            stop.wait(.035)
        finally:
            win32api.mouse_event(win32con.MOUSEEVENTF_LEFTUP, 0, 0)
        return True

    def visible_target(self, bounds):
        point = bounds.center
        hit = win32gui.WindowFromPoint(point)
        if not hit or win32gui.GetAncestor(hit, 2) != self.hwnd:
            raise ValueError("控件被其他窗口遮挡，已停止。")
        return point

    def activate_control(self, label, bounds, stop, paths):
        """优先使用网页控件自身的「按」动作，再使用同一个可见坐标。"""
        self.check()
        if self.location()[0] not in paths or stop.is_set():
            return False
        x, y = self.visible_target(bounds)
        try:
            condition = self.ui.CreateAndCondition(self.ui.CreatePropertyCondition(30005, label),
                                                    self.ui.CreatePropertyCondition(30022, False))
            matches = self.doc.Element.FindAll(4, condition)
            for i in range(matches.Length):
                control = auto.Control.CreateControlFromElement(matches.GetElement(i))
                if not control or Box.from_rect(control.BoundingRectangle) != bounds:
                    continue
                for _ in range(4):
                    if not control or control.IsOffscreen or not control.IsEnabled:
                        break
                    rect = Box.from_rect(control.BoundingRectangle)
                    if not (rect.left <= x < rect.right and rect.top <= y < rect.bottom
                            and rect.bottom - rect.top <= max(72, 3 * (bounds.bottom - bounds.top))):
                        break
                    pattern = control.GetLegacyIAccessiblePattern()
                    if pattern and pattern.DefaultAction in ("按", "单击", "点击", "Press", "Click"):
                        self.check_foreground()
                        if stop.is_set() or self.location()[0] not in paths:
                            return False
                        pattern.DoDefaultAction()
                        return True
                    control = control.GetParentControl()
        except COMError:
            # 如果动作调用期间网页已切换，交给调用方核对目标页面。
            if self.location()[0] not in paths:
                return True
        return self.click(bounds, stop, paths)


class SeatPage(WechatPage):
    def __init__(self, hwnd, doc=None):
        super().__init__(hwnd, doc)
        self.prioritize = True
        self.doors = {}
        self.pan_speed = DEFAULT_PAN_SPEED
        self.map_report = lambda _: None
        self.room_name = ""
        self.identity = self.route()
        self.check()
        self.rebuild()

    def route(self):
        path, params = self.location()
        lib_id = params.get("libId", [""])
        if (path != "/pages/reserve/seatMap" or len(lib_id) != 1
                or not re.fullmatch(r"[1-9][0-9]*", lib_id[0])):
            raise ValueError("当前页不是「我去图书馆」的自习室座位图。")
        if any(value not in ("", "null", "undefined")
               for key in ("goodId", "libInfo", "recordUser")
               for value in params.get(key, ())):
            raise ValueError("请从「选座」列表进入普通的当日座位图。")
        return lib_id[0]

    def check(self):
        self.check_foreground()
        if self.doc.IsOffscreen or self.route() != self.identity:
            raise ValueError("座位页面已切换，已停止。")

    def label(self, name, required=True):
        condition = self.ui.CreateAndCondition(self.ui.CreatePropertyCondition(30005, name),
                                                self.ui.CreatePropertyCondition(30022, False))
        raw = self.doc.Element.FindFirst(4, condition)
        if not raw:
            if required:
                raise ValueError("座位图上找不到「" + name + "」。")
            return None
        return auto.Control.CreateControlFromElement(raw)

    def layout(self):
        return (
            Box.from_rect(self.doc.BoundingRectangle),
            Box.from_rect(self.label("可选").BoundingRectangle),
            Box.from_rect(self.label("确认选座").BoundingRectangle),
        )

    def rebuild(self, layout=None, allow_empty=False):
        self.alignment = self.layout() if layout is None else layout
        area, legend, confirm = self.alignment
        self.region = Box(area.left, max(area.top, legend.bottom),
                          area.right, min(area.bottom, confirm.top))
        if self.region.bottom <= self.region.top or self.region.right <= self.region.left:
            raise ValueError("座位图未展开。")
        self.numbers = [(name, bounds) for name, bounds in self.text_controls(self.region)
                        if re.fullmatch(r"[0-9]{1,5}", name)]
        if not self.numbers and not allow_empty:
            raise ValueError("当前区域没有完整可见的座号，请在地图上滚动或缩小后再试。")
        self.positions = [Position(name, *b.center, b.right - b.left, b.bottom - b.top)
                          for name, b in self.numbers]
        self.map_features = None
        self.map_analyzed = False

    def page_status(self):
        words = self.words()
        notice = PAUSE_NOTICE.search(words)
        if notice:
            raise ValueError("微信页面提示「" + notice.group() + "」，等待已停止。")
        if SEAT_TAKEN_NOTICE.search(words):
            return "座位已被占"
        return "加载中" if "加载中" in words else "就绪"

    def candidate(self, skipped):
        if not self.numbers:
            return None
        frame = screen_box(self.region)
        available = {}
        for name, b in self.numbers:
            if name in skipped:
                continue
            rgb = frame[b.top-self.region.top:b.bottom-self.region.top,
                        b.left-self.region.left:b.right-self.region.left]
            if looks_available(rgb):
                available.setdefault(name, b)
        if self.prioritize and len(available) >= 3 and not self.map_analyzed:
            self.map_analyzed = True
            self.map_features = analyze_map(frame, (self.region.left, self.region.top), self.positions)
            if self.map_features:
                self.map_report(f"地图识别到 {len(self.map_features.entrances)} 处入口，"
                                f"{len(self.map_features.aisles)} 个过道段。")
            else:
                self.map_report("当前画面未识别到入口或过道。")
        for name in rank_seats(self.positions, list(available), self.doors, self.prioritize, self.map_features):
            b = available[name]
            # 地图被滚动或布局变化后，核对实时坐标并容忍 6px 内的微稳定偏移。
            elem = self.label(name, required=False)
            if elem:
                fresh = Box.from_rect(elem.BoundingRectangle)
                if (fresh.inside(self.region)
                        and abs(fresh.left - b.left) <= 6
                        and abs(fresh.top - b.top) <= 6
                        and looks_available(screen_box(fresh))):
                    return name, fresh
        return None

    def _settle_and_rebuild(self, stop, initial_wait):
        if stop.wait(initial_wait):
            return False
        self.check()
        self.rebuild(allow_empty=True)
        prev = tuple(self.numbers)
        for _ in range(4):
            if stop.wait(.075):
                return False
            self.check()
            self.rebuild(allow_empty=True)
            curr = tuple(self.numbers)
            if _view_settled(prev, curr):
                return True
            prev = curr
        return True

    def advance_view(self, stop, downward):
        """官网的滚轮是缩放。用低步幅、缓出减速且抬起前停顿的纵向拖动避免惯性跳过中间座位。"""
        self.check()
        if stop.is_set():
            return False
        before = tuple(self.numbers)
        area = self.region
        width, height = area.right - area.left, area.bottom - area.top
        if width < 45 or height < 100:
            return False
        upper_r, lower_r, steps, step_wait, hold_before_up, settle_wait = PAN_PROFILES.get(
            self.pan_speed, PAN_PROFILES[DEFAULT_PAN_SPEED]
        )
        upper, lower = area.top + round(height * upper_r), area.top + round(height * lower_r)
        start, end = (lower, upper) if downward else (upper, lower)
        x = _choose_drag_x(area, self.numbers, start)
        for y in (start, end):
            self.visible_target(Box(x, y, x + 1, y + 1))
        win32api.SetCursorPos((x, start))
        win32api.mouse_event(win32con.MOUSEEVENTF_LEFTDOWN, 0, 0)
        try:
            for y in _pan_trajectory(start, end, steps):
                if stop.wait(step_wait) or win32gui.GetForegroundWindow() != self.hwnd:
                    break
                self.visible_target(Box(x, y, x + 1, y + 1))
                win32api.SetCursorPos((x, y))
            # 抬起前停顿以把末速度归零，避免触发 H5 座位图的惯性猛滑而跳过中间排。
            if not stop.is_set() and win32gui.GetForegroundWindow() == self.hwnd:
                stop.wait(hold_before_up)
        finally:
            win32api.mouse_event(win32con.MOUSEEVENTF_LEFTUP, 0, 0)
        if not self._settle_and_rebuild(stop, settle_wait):
            return False
        return _view_moved(before, tuple(self.numbers))

    def update(self, stop):
        layout = self.layout()
        if layout != self.alignment:
            self.rebuild(layout)
        refresh = self.label("刷新")
        return self.click(Box.from_rect(refresh.BoundingRectangle), stop)

    def is_selected(self, seat):
        marker = self.label(seat + "号", required=False)
        return marker and not marker.IsOffscreen and marker.BoundingRectangle.top < self.region.top

    def finish(self, seat, stop):
        if not self.is_selected(seat):
            return False
        button = self.label("确认选座")
        bounds = Box.from_rect(button.BoundingRectangle)
        if button.IsOffscreen or not button.IsEnabled or not looks_blue(screen_box(bounds)):
            return False
        return self.click(bounds, stop)

    def booking_feedback(self):
        self.check_foreground()
        try:
            path, params = self.location()
            words = self.words() if path == "/pages/reserve/seatMap" else ""
        except COMError:
            # 微信切换网页时可能重建文档节点，下一轮读取新的活动文档。
            self.doc = self.document()
            return "等待", ""
        if path in ("/pages/sign/index", "/pages/sign/success"):
            return "成功", ""
        if path != "/pages/reserve/seatMap" or params.get("libId") != [self.identity]:
            return "暂停", "微信打开了其他页面"
        if SUCCESS_NOTICE.search(words):
            return "成功", ""
        if match := PAUSE_NOTICE.search(words):
            return "暂停", match.group()
        if match := SEAT_TAKEN_NOTICE.search(words):
            return "已被占", match.group()
        return "等待", ""


def wait_for_booking(page, stop):
    deadline = time.monotonic() + 8
    while not stop.is_set() and time.monotonic() < deadline:
        state, detail = page.booking_feedback()
        if state != "等待":
            return state, detail
        stop.wait(.07)
    return "待核对", "已手动停止" if stop.is_set() else "微信尚未显示明确的结果"


def watch(page, stop, refresh_now, interval, submit, report, room_wait=None, on_booked=None):
    # 从列表新打开的图已经加载过余位，先看一遍再刷新。
    began = time.monotonic()
    refreshed = began if room_wait is not None else 0.
    refresh_count = 0
    downward = True
    view_done = False
    pan_steps = 0
    flipped_this_pass = False
    empty_pans = 0
    skipped = set()
    rejected_until = {}
    notice_deadline = 0.
    while not stop.is_set():
        page.check()
        status = page.page_status()
        if status == "座位已被占":
            if not notice_deadline:
                notice_deadline = time.monotonic() + 5
            if time.monotonic() >= notice_deadline:
                report("占座提示仍未关闭，已停止等待。")
                return
            stop.wait(.1)
            continue
        notice_deadline = 0.
        now = time.monotonic()
        if room_wait is not None and now - began >= room_wait:
            return "empty"
        if status == "加载中":
            stop.wait(.1)
            continue
        if not refreshed or refresh_now.is_set() or (view_done and interval and now - refreshed >= interval):
            refresh_now.clear()
            if not page.update(stop):
                break
            skipped.clear()
            refreshed = time.monotonic()
            refresh_count += 1
            view_done = False
            pan_steps = 0
            flipped_this_pass = False
            empty_pans = 0
            rejected_until = {seat: expiry for seat, expiry in rejected_until.items()
                              if expiry > refreshed}
            # 刷新后等待页面绘制完成并重建当前可见座号，避免沿用刷新前的旧坐标漏掉座位。
            if stop.wait(.22):
                break
            load_deadline = time.monotonic() + 1.8
            while not stop.is_set() and time.monotonic() < load_deadline:
                page.check()
                if page.page_status() != "加载中":
                    break
                stop.wait(.08)
            if stop.is_set():
                break
            page.rebuild(allow_empty=True)
        found = page.candidate(skipped | rejected_until.keys())
        if found:
            seat, b = found
            if not page.click(b, stop):
                break
            end = time.monotonic() + SELECTION_TIMEOUT
            while not stop.is_set() and time.monotonic() < end:
                page.check()
                if not submit and page.is_selected(seat):
                    report(f"已预选 {seat} 号，尚未提交。")
                    return
                if submit and page.finish(seat, stop):
                    try:
                        state, detail = wait_for_booking(page, stop)
                    except (ValueError, COMError) as err:
                        state, detail = "待核对", str(err)
                    if state == "成功":
                        report(f"微信显示 {seat} 号预约成功，请到馆签到。")
                        if on_booked:
                            on_booked(page.room_name, seat)
                        return
                    if state != "已被占":
                        report(f"已提交 {seat} 号。{detail}，请在微信核对预约。")
                        return
                    rejected_until[seat] = time.monotonic() + 12
                    report(f"{seat} 号已被占，继续等其他空位。")
                    break
                stop.wait(.035)
            else:
                if stop.is_set():
                    break
                skipped.add(seat)
                report(f"{seat} 号未完成预选，继续等待。")
        elif not view_done:
            if page.advance_view(stop, downward):
                pan_steps += 1
                if page.numbers:
                    empty_pans = 0
                    continue
                empty_pans += 1
                if empty_pans < 2:
                    continue
            if stop.is_set():
                break
            # 若起手就顶在边缘（一步都未动），立即反向扫完另一侧（含中间区域），不等下一次刷新。
            if pan_steps == 0 and not flipped_this_pass:
                downward = not downward
                flipped_this_pass = True
                empty_pans = 0
                continue
            view_done = True
            downward = not downward
            pan_steps = 0
            flipped_this_pass = False
            empty_pans = 0
            if room_wait is not None:
                if refresh_count:
                    return "empty"
                refreshed = 0.
                continue
        if stop.wait(.09):
            break
    report("已停止等待。")


def navigation(elements):
    tabs = {}
    for name, bounds in elements:
        name = normalize(name)
        if name not in ("首页", "选座", "规则"):
            continue
        if name not in tabs or tabs[name].top < bounds.top:
            tabs[name] = bounds
    if tabs.keys() != {"首页", "选座", "规则"}:
        return {}
    home, rooms, rules = [tabs[name].center for name in ("首页", "选座", "规则")]
    if not (home[0] < rooms[0] < rules[0] and max(home[1], rooms[1], rules[1]) - min(home[1], rooms[1], rules[1]) < 30):
        return {}
    return tabs


def wait_for_page(page, paths, stop, ready=lambda: True, timeout=5.5):
    deadline = time.monotonic() + timeout
    renew_at = 0.
    while not stop.is_set() and time.monotonic() < deadline:
        page.check_foreground()
        try:
            if not page.doc.IsOffscreen and page.location()[0] in paths and ready():
                return True
        except COMError:
            renew_at = 0.
        now = time.monotonic()
        if now >= renew_at:
            renew_at = now + .35
            try:
                page.doc = page.document()
                if not page.doc.IsOffscreen and page.location()[0] in paths and ready():
                    return True
            except (COMError, ValueError):
                pass
        stop.wait(.055)
    return False


def room_map(page, name, stop):
    def ready():
        words = page.words()
        return name in words and "刷新" in words and "确认选座" in words and "加载中" not in words

    if not wait_for_page(page, {SEAT_MAP}, stop, ready):
        raise ValueError("微信未及时打开对应的座位图。")
    # 地图标题比所有座号先绘制，短时间内允许补读座位控件。
    deadline = time.monotonic() + 1.5
    while not stop.is_set():
        try:
            return SeatPage(page.hwnd, page.doc)
        except (COMError, ValueError):
            if time.monotonic() >= deadline:
                raise
            page.check()
            if page.location()[0] != SEAT_MAP:
                raise
            stop.wait(.06)
    return None


def watch_list(page, stop, refresh_now, interval, submit, report, configure, make_map=room_map, on_booked=None):
    missed = {}
    last_refresh = 0.
    unreadable_since = None
    def list_loaded():
        words = page.words()
        return "默认分组" in words and "加载中" not in words
    report("正在查看可见自习室的余位。F10 可停止。")
    while not stop.is_set():
        try:
            if page.location()[0] != ROOM_LIST:
                raise ValueError("已离开自习室列表。")
            page.check()
            words = page.words()
            elements = [] if "加载中" in words else list(page.text_controls())
        except COMError:
            if not wait_for_page(page, {ROOM_LIST}, stop, list_loaded, timeout=1.5):
                raise ValueError("微信列表尚未恢复，等座已停止。")
            continue
        if notice := PAUSE_NOTICE.search(words):
            raise ValueError("微信提示「" + notice.group() + "」，等座已停止。")
        tabs = navigation(elements)
        if not tabs:
            unreadable_since = unreadable_since or time.monotonic()
            if time.monotonic() - unreadable_since >= 5.5:
                raise ValueError("无法定位自习室列表的底部标签。")
            stop.wait(.08)
            continue
        unreadable_since = None
        now = time.monotonic()
        rooms = visible_rooms(elements, tabs["选座"].top)
        room = next((room for room in rooms if room.vacancies > 0 and missed.get(room.name, 0) <= now), None)
        if room:
            if not page.click(room.bounds, stop, {ROOM_LIST}):
                break
            report(f"{room.name} 显示有余位，正在打开座位图。")
            seat_page = make_map(page, room.name, stop)
            if seat_page is None or stop.is_set():
                break
            seat_page.room_name = room.name
            configure(seat_page)
            if watch(seat_page, stop, refresh_now, interval or 1, submit, report,
                     room_wait=15., on_booked=on_booked) != "empty":
                return
            missed[room.name] = time.monotonic() + 5
            back = seat_page.label("返回")
            back_bounds = Box.from_rect(back.BoundingRectangle)
            if not seat_page.activate_control("返回", back_bounds, stop, {SEAT_MAP}):
                break
            page.doc = seat_page.doc
            if (not wait_for_page(page, {ROOM_LIST}, stop, timeout=.85)
                    and not stop.is_set() and page.location()[0] == SEAT_MAP):
                seat_page.click(back_bounds, stop, {SEAT_MAP})
            if not wait_for_page(page, {ROOM_LIST}, stop, list_loaded):
                raise ValueError("微信未及时返回自习室列表。")
            continue
        if not last_refresh or refresh_now.is_set() or (interval and now - last_refresh >= interval):
            refresh_now.clear()
            last_refresh = now
            if not page.activate_control("首页", tabs["首页"], stop, {ROOM_LIST}):
                break
            def home_loaded():
                words = page.words()
                return "加载中" not in words and any(s in words for s in ("常用座位", "您还没有选座", "待签到", "取消预定"))
            if not wait_for_page(page, HOME_ROUTES, stop, home_loaded, timeout=.9):
                if stop.is_set():
                    break
                if page.location()[0] == ROOM_LIST:
                    # 微信可能忽略页面刚切换时的首个标签点击。
                    continue
                if not wait_for_page(page, HOME_ROUTES, stop, home_loaded):
                    raise ValueError("微信首页未及时加载。")
            if any(s in page.words() for s in ("待签到", "取消预定", "去签到", "正在使用", "退座")):
                report("微信首页显示已有座位，已停止等座。")
                return
            if stop.wait(.15):
                break
            home_elements = list(page.text_controls())
            home_tabs = navigation(home_elements)
            entry = next((bounds for name, bounds in home_elements if normalize(name) == "去选座"), None)
            target = home_tabs.get("选座") or entry
            if target is None or not page.activate_control("选座" if target != entry else "去选座", target, stop, HOME_ROUTES):
                break
            if not wait_for_page(page, {ROOM_LIST}, stop, timeout=1.2) and not stop.is_set():
                # 无障碍动作有时让底栏高亮，但没有切换路由。重新定位后点可见的标签。
                page.doc = page.document()
                if page.location()[0] in HOME_ROUTES:
                    home_elements = list(page.text_controls())
                    retry_tab = navigation(home_elements).get("选座")
                    if retry_tab is not None:
                        page.click(retry_tab, stop, HOME_ROUTES)
            if stop.is_set():
                break
            if not wait_for_page(page, {ROOM_LIST}, stop, timeout=8.0):
                raise ValueError("微信未及时刷新自习室列表。")
            continue
        stop.wait(.12)
    report("已停止等待。")


def watch_foreground(stop, refresh_now, interval, submit, report, configure, on_booked=None):
    page = WechatPage.foreground()
    path, _ = page.location()
    if path == ROOM_LIST:
        watch_list(page, stop, refresh_now, interval or 1, submit, report, configure, on_booked=on_booked)
        return
    if path != SEAT_MAP:
        raise ValueError("请打开微信自习室列表或座位图。")
    seat_page = SeatPage(page.hwnd, page.doc)
    if on_booked:
        for line in seat_page.words().splitlines():
            if title := ROOM.fullmatch(normalize(line)):
                seat_page.room_name = title.group(1)
                break
    configure(seat_page)
    report(f"正在检测 {len(seat_page.numbers)} 个可见座号。F10 可停止。")
    watch(seat_page, stop, refresh_now, interval, submit, report, on_booked=on_booked)


class Panel:
    def __init__(self, root):
        self.root = root
        root.title("微信当日选座助手 · 协议直连融合版")
        container = ttk.Frame(root, padding=12)
        container.pack(fill="both", expand=True)

        self.notebook = ttk.Notebook(container)
        self.notebook.pack(fill="both", expand=True)

        fg_tab = ttk.Frame(self.notebook, padding=12)
        api_tab = ttk.Frame(self.notebook, padding=12)
        self.notebook.add(fg_tab, text="微信前台辅助（F8/F10）")
        self.notebook.add(api_tab, text="协议后台抢座（IGoLibrary）")

        self.session_store = SessionStore()
        self.api_cookie = ""
        self.api_libraries = []
        self.api_stop = threading.Event()
        self.api_worker = None
        self._qr_photo = None

        self._build_api_tab(api_tab)
        self._build_foreground_tab(fg_tab)

        mail_row = ttk.Frame(container)
        mail_row.pack(fill="x", pady=(10, 0))
        ttk.Button(mail_row, text="QQ 邮箱提醒", command=self.open_mail_settings).pack(side="left")
        self.mail_status = tk.StringVar(value="已启用" if MailConfig.load().enabled else "未启用")
        ttk.Label(mail_row, textvariable=self.mail_status, wraplength=420).pack(side="left", padx=8)

        self.stop = threading.Event()
        self.refresh_now = threading.Event()
        self.messages = queue.Queue()
        self.hotkeys = queue.Queue()
        self.hotkey_shutdown = threading.Event()
        self.worker = None
        threading.Thread(target=self.listen_hotkeys, daemon=True).start()
        root.protocol("WM_DELETE_WINDOW", self.close)
        self._restore_saved_session()
        self.poll()

    def _build_api_tab(self, parent):
        ttk.Label(
            parent,
            text="基于 TraceInt GraphQL 协议后台运行，无需保持微信在前台。",
            font=("Microsoft YaHei UI", 11),
        ).pack(anchor="w")

        auth_box = ttk.LabelFrame(parent, text="1. 微信授权与会话", padding=8)
        auth_box.pack(fill="x", pady=(8, 8))
        self.api_session_status = tk.StringVar(value="未登录：请扫码复制授权链接，或直接粘贴 Cookie。")
        ttk.Label(auth_box, textvariable=self.api_session_status, wraplength=470).pack(anchor="w")

        input_row = ttk.Frame(auth_box)
        input_row.pack(fill="x", pady=(6, 4))
        self.auth_input = tk.StringVar()
        ttk.Entry(input_row, textvariable=self.auth_input).pack(side="left", fill="x", expand=True)

        btn_row = ttk.Frame(auth_box)
        btn_row.pack(fill="x", pady=(2, 0))
        ttk.Button(btn_row, text="显示扫码二维码", command=self.open_qr_dialog).pack(side="left")
        ttk.Button(btn_row, text="解析授权链接", command=self.login_from_link).pack(side="left", padx=6)
        ttk.Button(btn_row, text="使用 Cookie 登录", command=self.login_from_cookie).pack(side="left")
        ttk.Button(btn_row, text="清除会话", command=self.clear_api_session).pack(side="right")

        venue_box = ttk.LabelFrame(parent, text="2. 目标场馆（不选则自动扫描全部开放场馆）", padding=8)
        venue_box.pack(fill="both", expand=True, pady=(0, 8))

        list_wrap = ttk.Frame(venue_box)
        list_wrap.pack(fill="both", expand=True)
        self.venue_listbox = tk.Listbox(list_wrap, selectmode="extended", height=6, exportselection=False)
        scroll = ttk.Scrollbar(list_wrap, orient="vertical", command=self.venue_listbox.yview)
        self.venue_listbox.configure(yscrollcommand=scroll.set)
        self.venue_listbox.pack(side="left", fill="both", expand=True)
        scroll.pack(side="right", fill="y")

        ctrl_row = ttk.Frame(venue_box)
        ctrl_row.pack(fill="x", pady=(6, 0))
        ttk.Button(ctrl_row, text="刷新场馆余位", command=self.refresh_api_libraries).pack(side="left")
        ttk.Label(ctrl_row, text="策略").pack(side="left", padx=(10, 4))
        self.api_mode = tk.StringVar(value="极速任意空座")
        ttk.Combobox(
            ctrl_row,
            state="readonly",
            width=12,
            textvariable=self.api_mode,
            values=("极速任意空座", "优先安静位置"),
        ).pack(side="left")
        ttk.Label(ctrl_row, text="间隔").pack(side="left", padx=(8, 4))
        self.api_interval = tk.StringVar(value="1.5 秒")
        ttk.Combobox(
            ctrl_row,
            state="readonly",
            width=7,
            textvariable=self.api_interval,
            values=("1 秒", "1.5 秒", "2 秒", "3 秒", "5 秒", "10 秒"),
        ).pack(side="left")

        action_row = ttk.Frame(parent)
        action_row.pack(fill="x", pady=(0, 6))
        self.api_start_btn = ttk.Button(action_row, text="开始全域捡漏 / 抢座", command=self.start_api_grab)
        self.api_start_btn.pack(side="left")
        self.api_stop_btn = ttk.Button(action_row, text="停止", command=self.stop_api_grab, state="disabled")
        self.api_stop_btn.pack(side="left", padx=8)
        self.api_run_status = tk.StringVar(value="空闲")
        ttk.Label(action_row, textvariable=self.api_run_status, wraplength=280).pack(side="left", padx=4)

        self.api_log = tk.Text(parent, height=7, state="disabled", wrap="word")
        self.api_log.pack(fill="both", expand=True)

    def _build_foreground_tab(self, frame):
        ttk.Label(frame, text="打开微信自习室列表或座位图，按 F8 开始。", font=("Microsoft YaHei UI", 12)).pack(anchor="w")
        ttk.Label(frame, text="列表有余位就进房间，首屏无空座时继续往下翻。保持微信在前台。").pack(anchor="w", pady=(6, 12))
        preferences = self.load_preferences()
        self.interval = tk.StringVar(value="手动")
        saved_speed = preferences.get("pan_speed", DEFAULT_PAN_SPEED)
        self.pan_speed = tk.StringVar(value=saved_speed if saved_speed in PAN_PROFILES else DEFAULT_PAN_SPEED)
        row = ttk.Frame(frame)
        row.pack(anchor="w")
        ttk.Label(row, text="刷新间隔").pack(side="left")
        ttk.Combobox(row, state="readonly", width=8, textvariable=self.interval,
                     values=("手动", "1 秒", "2 秒", "3 秒", "5 秒", "10 秒")).pack(side="left", padx=(6, 14))
        ttk.Label(row, text="翻屏速度").pack(side="left")
        ttk.Combobox(row, state="readonly", width=10, textvariable=self.pan_speed,
                     values=tuple(PAN_PROFILES.keys())).pack(side="left", padx=6)
        self.submit = tk.BooleanVar(value=False)
        ttk.Checkbutton(frame, text="发现可选座后自动确认。若座位已被占，继续等空位。",
                        variable=self.submit).pack(anchor="w", pady=8)
        self.prioritize = tk.BooleanVar(value=preferences.get("prioritize", True))
        ttk.Checkbutton(frame, text="至少 3 个可见空位时，优先安静位置",
                        variable=self.prioritize).pack(anchor="w")
        doors = ttk.LabelFrame(frame, text="手动补充门位（按座位图方向）", padding=8)
        doors.pack(fill="x", pady=(8, 8))
        self.door_fields = {}
        for index, (side, (label, choices)) in enumerate(DOOR_LABELS.items()):
            row, column = divmod(index, 2)
            ttk.Label(doors, text=label).grid(row=row, column=2 * column, sticky="w", padx=(0, 4), pady=2)
            field = ttk.Combobox(doors, width=15, state="readonly", values=choices)
            slot = preferences.get(side, 0)
            field.current(slot if isinstance(slot, int) and 0 <= slot < len(choices) else 0)
            field.grid(row=row, column=2 * column + 1, sticky="w", padx=(0, 12), pady=2)
            self.door_fields[side] = field
        ttk.Label(frame, text="列表默认每秒检查。座位图手动模式下再按 F8 刷新，F10 停止。").pack(anchor="w")
        self.status = tk.StringVar(value="就绪。默认只预选。")
        ttk.Label(frame, textvariable=self.status, wraplength=450).pack(anchor="w", pady=(10, 2))
        self.map_status = tk.StringVar()
        ttk.Label(frame, textvariable=self.map_status, wraplength=450).pack(anchor="w")

    def _append_api_log(self, line):
        self.api_log.configure(state="normal")
        self.api_log.insert("end", line + "\n")
        self.api_log.see("end")
        self.api_log.configure(state="disabled")

    def _restore_saved_session(self):
        saved = self.session_store.load()
        if not saved:
            return
        if is_cookie_expired(saved.cookie):
            self.api_session_status.set("本地保存的 Cookie 已过期，请重新扫码授权。")
            return
        self.api_cookie = saved.cookie
        exp = saved.expires_at.strftime("%Y-%m-%d %H:%M:%S") if saved.expires_at else "未知"
        self.api_session_status.set(f"已恢复加密会话（到期：{exp}），正在加载场馆…")
        self.refresh_api_libraries()

    def open_qr_dialog(self):
        win = tk.Toplevel(self.root)
        win.title("微信扫码获取授权链接")
        win.transient(self.root)
        body = ttk.Frame(win, padding=14)
        body.pack(fill="both", expand=True)
        ttk.Label(
            body,
            text="1. 用已绑定「我去图书馆」的微信扫码（或在微信打开下方链接）\n"
                 "2. 打开页面后点右上角「...」→「复制链接」\n"
                 "3. 回到助手粘贴链接，点击「解析授权链接」",
            justify="left",
        ).pack(anchor="w", pady=(0, 8))

        asset_root = Path(getattr(sys, "_MEIPASS", Path(__file__).resolve().parent))
        qr_path = asset_root / "assets" / "auth_qrcode.png"
        if qr_path.exists():
            try:
                img = Image.open(qr_path).resize((220, 220), Image.Resampling.NEAREST)
                self._qr_photo = ImageTk.PhotoImage(img)
                ttk.Label(body, image=self._qr_photo).pack(pady=4)
            except Exception:
                ttk.Label(body, text="二维码图片加载失败，请直接复制下方链接在微信中打开。").pack(pady=4)

        def copy_url():
            self.root.clipboard_clear()
            self.root.clipboard_append(AUTH_QR_URL)
            self.messages.put(("api_log", "已复制微信授权链接到剪贴板，可在微信中打开。"))

        ttk.Button(body, text="复制微信授权链接", command=copy_url).pack(pady=(6, 0))

    def login_from_link(self):
        raw = self.auth_input.get().strip()
        if not raw:
            self.api_session_status.set("请先粘贴微信扫码后复制的授权链接。")
            return
        self.api_session_status.set("正在换取 Cookie 并校验会话…")

        def run():
            try:
                cookie = exchange_code_for_cookie(raw)
                saved = self.session_store.save(cookie, source="oauth_link")
                client = TraceIntClient(saved.cookie)
                try:
                    reservation, profile = client.get_index()
                    libs = client.get_libraries()
                finally:
                    client.close()
                self.messages.put(("api_auth_ok", (saved, profile, reservation, libs)))
            except Exception as err:
                self.messages.put(("api_auth_err", str(err)))

        threading.Thread(target=run, daemon=True).start()

    def login_from_cookie(self):
        raw = self.auth_input.get().strip()
        if not raw:
            self.api_session_status.set("请先粘贴 Cookie 字符串。")
            return
        self.api_session_status.set("正在校验 Cookie…")

        def run():
            try:
                cookie = normalize_cookie(raw)
                saved = self.session_store.save(cookie, source="manual_cookie")
                client = TraceIntClient(saved.cookie)
                try:
                    reservation, profile = client.get_index()
                    libs = client.get_libraries()
                finally:
                    client.close()
                self.messages.put(("api_auth_ok", (saved, profile, reservation, libs)))
            except Exception as err:
                self.messages.put(("api_auth_err", str(err)))

        threading.Thread(target=run, daemon=True).start()

    def clear_api_session(self):
        self.stop_api_grab()
        self.session_store.clear()
        self.api_cookie = ""
        self.api_libraries = []
        self.venue_listbox.delete(0, "end")
        self.api_session_status.set("已清除本地保存的会话。")

    def refresh_api_libraries(self):
        if not self.api_cookie:
            self.api_session_status.set("请先完成微信授权登录。")
            return

        def run():
            try:
                client = TraceIntClient(self.api_cookie)
                try:
                    reservation, profile = client.get_index()
                    libs = client.get_libraries()
                finally:
                    client.close()
                saved = self.session_store.load()
                self.messages.put(("api_auth_ok", (saved, profile, reservation, libs)))
            except Exception as err:
                self.messages.put(("api_auth_err", str(err)))

        threading.Thread(target=run, daemon=True).start()

    def start_api_grab(self):
        if self.api_worker and self.api_worker.is_alive():
            return
        if not self.api_cookie:
            self.api_run_status.set("请先登录授权。")
            return
        selected_indices = self.venue_listbox.curselection()
        lib_ids = tuple(
            self.api_libraries[i].lib_id
            for i in selected_indices
            if 0 <= i < len(self.api_libraries)
        )
        mode = "fast" if self.api_mode.get() == "极速任意空座" else "quiet"
        interval = float(self.api_interval.get().split()[0])
        doors = {side: field.current() for side, field in self.door_fields.items()}
        config = GrabConfig(
            lib_ids=lib_ids,
            mode=mode,
            doors=doors,
            interval=interval,
            notify_mail=MailConfig.load().enabled,
        )
        self.api_stop.clear()
        self.api_start_btn.configure(state="disabled")
        self.api_stop_btn.configure(state="normal")
        self.api_run_status.set("协议后台抢座运行中…")

        def run():
            client = TraceIntClient(self.api_cookie)
            try:
                runner = GlobalLeakRunner(
                    client,
                    config,
                    stop_event=self.api_stop,
                    log_cb=lambda line: self.messages.put(("api_log", line)),
                )
                result = runner.run()
                self.messages.put(("api_done", result))
            except Exception as err:
                self.messages.put(("api_log", f"运行异常：{err}"))
                self.messages.put(("api_done", None))
            finally:
                client.close()

        self.api_worker = threading.Thread(target=run, daemon=True)
        self.api_worker.start()

    def stop_api_grab(self):
        self.api_stop.set()
        self.api_run_status.set("正在停止…")

    def open_mail_settings(self):
        window = tk.Toplevel(self.root)
        window.title("QQ 邮箱提醒")
        window.transient(self.root)
        frame = ttk.Frame(window, padding=16)
        frame.pack(fill="both", expand=True)
        saved = MailConfig.load()
        address = tk.StringVar(value=saved.address)
        code = tk.StringVar()
        enabled = tk.BooleanVar(value=saved.enabled)
        ttk.Label(frame, text="QQ 邮箱（发件和收件地址相同）").pack(anchor="w")
        ttk.Entry(frame, textvariable=address, width=42).pack(fill="x", pady=(4, 10))
        ttk.Label(frame, text="SMTP 授权码").pack(anchor="w")
        code_field = ttk.Entry(frame, textvariable=code, show="•", width=42)
        code_field.pack(fill="x", pady=(4, 5))
        note = tk.StringVar(value="授权码已保存，留空可沿用。" if saved.protected_code
                            else "请从 QQ 邮箱生成 SMTP 授权码，在这里输入。")
        ttk.Label(frame, textvariable=note, wraplength=380).pack(anchor="w")
        ttk.Checkbutton(frame, text="预约成功后自动发送邮件", variable=enabled).pack(anchor="w", pady=10)
        ttk.Label(frame, textvariable=self.mail_status, wraplength=380).pack(anchor="w", pady=(0, 6))
        buttons = ttk.Frame(frame)
        buttons.pack(fill="x")

        def save():
            try:
                updated = MailConfig.edited(address.get(), code.get(), enabled.get(), MailConfig.load())
                updated.save()
            except ValueError as err:
                self.mail_status.set(str(err))
                return None
            except (OSError, win32api.error):
                self.mail_status.set("保存失败，请检查 Windows 用户配置目录。")
                return None
            code.set("")
            self.mail_status.set("已保存并启用提醒。" if updated.enabled else "已保存，自动提醒关闭。")
            if updated.protected_code:
                note.set("授权码已保存，留空可沿用。")
            return updated

        def test():
            config = save()
            if config:
                self.deliver_mail(config, "微信选座助手测试邮件", "邮箱提醒已连通。本邮件没有进行任何选座或预约。")

        ttk.Button(buttons, text="保存设置", command=save).pack(side="left")
        ttk.Button(buttons, text="发送测试邮件", command=test).pack(side="left", padx=8)
        code_field.focus_set()

    def deliver_mail(self, config, subject, body):
        self.messages.put(("mail", "正在发送邮件…"))
        def run():
            try:
                send_mail(config, subject, body)
            except ValueError as err:
                self.messages.put(("mail", str(err)))
            else:
                self.messages.put(("mail", "QQ 邮箱已接受提醒邮件。"))
        threading.Thread(target=run, daemon=True).start()

    @staticmethod
    def load_preferences():
        try:
            data = json.loads(PREFERENCE_FILE.read_text(encoding="utf-8"))
            return data if isinstance(data, dict) else {}
        except (OSError, ValueError):
            return {}

    def save_preferences(self, doors):
        try:
            PREFERENCE_FILE.parent.mkdir(parents=True, exist_ok=True)
            PREFERENCE_FILE.write_text(
                json.dumps({
                    "prioritize": self.prioritize.get(),
                    "pan_speed": self.pan_speed.get(),
                    **doors,
                }),
                encoding="utf-8",
            )
        except OSError:
            pass

    def launch(self):
        if self.worker and self.worker.is_alive():
            self.refresh_now.set()
            return
        self.stop.clear()
        self.refresh_now.clear()
        self.map_status.set("")
        secs = 0 if self.interval.get()=="手动" else int(self.interval.get().split()[0])
        submit = self.submit.get()
        prioritize = self.prioritize.get()
        pan_speed = self.pan_speed.get()
        mail = MailConfig.load()
        doors = {side: field.current() for side, field in self.door_fields.items()}
        self.save_preferences(doors)
        def configure(page):
            page.prioritize = prioritize
            page.doors = doors
            page.pan_speed = pan_speed
            page.map_report = lambda summary: self.messages.put(("map", summary))
        def booked(room, seat):
            self.deliver_mail(mail, *success_message(room, seat))
        def run():
            try:
                with auto.UIAutomationInitializerInThread():
                    watch_foreground(self.stop, self.refresh_now, secs, submit, self.messages.put,
                                     configure, booked if mail.enabled else None)
            except Exception as err:
                self.messages.put(f"已停止：{err}")
        self.worker=threading.Thread(target=run,daemon=True)
        self.worker.start()

    def listen_hotkeys(self):
        registered = []
        try:
            for key in (win32con.VK_F8, win32con.VK_F10):
                win32gui.RegisterHotKey(0, key, win32con.MOD_NOREPEAT, key)
                registered.append(key)
            while not self.hotkey_shutdown.is_set():
                pending, message = win32gui.PeekMessage(
                    0, win32con.WM_HOTKEY, win32con.WM_HOTKEY, win32con.PM_REMOVE
                )
                if pending:
                    self.hotkeys.put(message[2])
                else:
                    self.hotkey_shutdown.wait(.025)
        except win32gui.error:
            self.messages.put("无法注册 F8/F10，请关闭其他占用这两个快捷键的程序，再重开助手。")
        finally:
            for key in registered:
                win32gui.UnregisterHotKey(0, key)

    def poll(self):
        while not self.hotkeys.empty():
            if self.hotkeys.get_nowait() == win32con.VK_F10:
                self.stop.set()
            else:
                self.launch()
        while not self.messages.empty():
            message = self.messages.get_nowait()
            if isinstance(message, tuple):
                field, value = message
                if field == "mail":
                    self.mail_status.set(value)
                elif field == "map":
                    self.map_status.set(value)
                elif field == "api_log":
                    self._append_api_log(value)
                elif field == "api_auth_ok":
                    saved, profile, reservation, libs = value
                    if saved:
                        self.api_cookie = saved.cookie
                        exp = saved.expires_at.strftime("%Y-%m-%d %H:%M:%S") if saved.expires_at else "未知"
                    else:
                        exp = parse_cookie_expiry(self.api_cookie)
                        exp = exp.strftime("%Y-%m-%d %H:%M:%S") if exp else "未知"
                    who = profile.student_name or profile.nick or profile.user_id or "已登录"
                    school = f"{profile.school} · " if profile.school else ""
                    res_text = (
                        f" | 当前预约：{reservation.lib_name} {reservation.seat_name}号"
                        if reservation
                        else ""
                    )
                    self.api_session_status.set(f"已授权：{school}{who}（到期：{exp}）{res_text}")
                    self.auth_input.set("")
                    self.api_libraries = libs
                    self.venue_listbox.delete(0, "end")
                    for lib in libs:
                        state = "开放" if lib.is_open else "关闭"
                        self.venue_listbox.insert(
                            "end",
                            f"[{state}] {lib.name}（{lib.floor}） · 估余位 {lib.estimated_free}/{lib.seats_total}",
                        )
                    self._append_api_log(f"已加载 {len(libs)} 个场馆。")
                elif field == "api_auth_err":
                    self.api_session_status.set(f"授权失败：{value}")
                    self._append_api_log(f"授权失败：{value}")
                elif field == "api_done":
                    self.api_start_btn.configure(state="normal")
                    self.api_stop_btn.configure(state="disabled")
                    if value is None:
                        self.api_run_status.set("已异常停止")
                    else:
                        self.api_run_status.set(value.reason)
                        self.root.title(f"微信当日选座助手 · {value.reason}")
            else:
                self.status.set(message)
                self.root.title(f"微信当日选座助手 · {message}")
        self.root.after(30,self.poll)

    def close(self):
        self.stop.set()
        self.api_stop.set()
        self.hotkey_shutdown.set()
        self.save_preferences({side: field.current() for side, field in self.door_fields.items()})
        self.root.destroy()


if __name__=="__main__":
    if "--inspect" in sys.argv:
        page=SeatPage.foreground()
        found=page.candidate(set())
        print(f"visible={len(page.numbers)} available={found[0] if found else '-'}")
    else:
        root=tk.Tk()
        Panel(root)
        root.mainloop()
