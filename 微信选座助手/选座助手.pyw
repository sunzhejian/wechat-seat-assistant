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
from urllib.parse import parse_qs, urlsplit
from map_vision import analyze_map
from seat_preference import DOOR_LABELS, Position, rank_seats

ctypes.windll.user32.SetProcessDpiAwarenessContext(ctypes.c_void_p(-4))

import numpy as np
from comtypes import COMError
from PIL import ImageGrab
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
PREFERENCE_FILE = Path(os.getenv("LOCALAPPDATA") or Path.home()) / "WechatSeatAssistant" / "seats.json"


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


class SeatPage:
    def __init__(self, hwnd):
        self.hwnd = hwnd
        self.prioritize = True
        self.doors = {}
        self.map_report = lambda _: None
        self.ui = _AutomationClient.instance().IUIAutomation
        self.doc = self.document()
        self.identity = self.route()
        self.check()
        self.rebuild()

    def document(self):
        root = auto.ControlFromHandle(self.hwnd)
        doc = root.Element.FindFirst(4, self.ui.CreatePropertyCondition(30003, 50030))
        if not doc:
            raise ValueError("请把电脑微信的自习室座位图放在最前面。")
        return auto.Control.CreateControlFromElement(doc)

    @staticmethod
    def foreground():
        hwnd = win32gui.GetForegroundWindow()
        _, pid = win32process.GetWindowThreadProcessId(hwnd)
        h = win32api.OpenProcess(0x0410, False, pid)
        try:
            process = os.path.basename(win32process.GetModuleFileNameEx(h, 0)).lower()
        finally:
            h.Close()
        if process != "wechatappex.exe":
            raise ValueError("先切到电脑微信的自习室座位图，再按 F8。")
        return SeatPage(hwnd)

    def location(self):
        url = urlsplit(self.doc.GetValuePattern().Value)
        if (url.scheme != "https" or url.hostname != "web.traceint.com"
                or url.path != "/web/index.html"):
            raise ValueError("当前页不属于「我去图书馆」。")
        route = urlsplit(url.fragment)
        return route.path, parse_qs(route.query, keep_blank_values=True)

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

    def check_foreground(self):
        if win32gui.GetForegroundWindow() != self.hwnd:
            raise ValueError("微信窗口失去焦点，已停止。")

    def check(self):
        self.check_foreground()
        if self.doc.IsOffscreen or self.route() != self.identity:
            raise ValueError("座位页面已切换，已停止。")

    def label(self, name, required=True):
        raw = self.doc.Element.FindFirst(4, self.ui.CreatePropertyCondition(30005, name))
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

    def rebuild(self, layout=None):
        self.alignment = self.layout() if layout is None else layout
        area, legend, confirm = self.alignment
        self.region = Box(area.left, max(area.top, legend.bottom),
                          area.right, min(area.bottom, confirm.top))
        if self.region.bottom <= self.region.top or self.region.right <= self.region.left:
            raise ValueError("座位图未展开。")
        request = self.ui.CreateCacheRequest()
        for prop in (30005, 30001):
            request.AddProperty(prop)
        result = self.doc.Element.FindAllBuildCache(
            4, self.ui.CreatePropertyCondition(30003, 50020), request)
        self.numbers = []
        for i in range(result.Length):
            elem = result.GetElement(i)
            name = elem.CachedName or ""
            if re.fullmatch(r"[0-9]{1,5}", name):
                b = Box.from_rect(elem.CachedBoundingRectangle)
                if b.inside(self.region):
                    self.numbers.append((name, b))
        if not self.numbers:
            raise ValueError("当前区域没有完整可见的座号，请在地图上滚动或缩小后再试。")
        self.positions = [Position(name, *b.center, b.right - b.left, b.bottom - b.top)
                          for name, b in self.numbers]
        self.map_features = None
        self.map_analyzed = False

    def words(self):
        return self.doc.GetTextPattern().DocumentRange.GetText(-1) or ""

    def page_status(self):
        words = self.words()
        notice = PAUSE_NOTICE.search(words)
        if notice:
            raise ValueError("微信页面提示「" + notice.group() + "」，等待已停止。")
        if SEAT_TAKEN_NOTICE.search(words):
            return "座位已被占"
        return "加载中" if "加载中" in words else "就绪"

    def candidate(self, skipped):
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
            # 地图被滚动或布局变化后，旧位置不能直接用来点击。
            elem = self.label(name, required=False)
            if elem and Box.from_rect(elem.BoundingRectangle) == b and looks_available(screen_box(b)):
                return name, b
        return None

    def click(self, b, stop):
        self.check()
        x, y = b.center
        hit = win32gui.WindowFromPoint((x, y))
        if not hit or win32gui.GetAncestor(hit, 2) != self.hwnd:
            raise ValueError("控件被其他窗口遮挡，已停止。")
        if stop.is_set():
            return False
        win32api.SetCursorPos((x, y))
        if stop.is_set() or win32gui.GetForegroundWindow() != self.hwnd:
            return False
        win32api.mouse_event(win32con.MOUSEEVENTF_LEFTDOWN, 0, 0)
        win32api.mouse_event(win32con.MOUSEEVENTF_LEFTUP, 0, 0)
        return True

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


def watch(page, stop, refresh_now, interval, submit, report):
    refreshed = 0.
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
        if status == "加载中":
            stop.wait(.1)
            continue
        now = time.monotonic()
        if not refreshed or refresh_now.is_set() or (interval and now - refreshed >= interval):
            refresh_now.clear()
            if not page.update(stop):
                break
            skipped.clear()
            refreshed = time.monotonic()
            rejected_until = {seat: expiry for seat, expiry in rejected_until.items()
                              if expiry > refreshed}
            # 这里等网页绘制，随后只读本机屏幕。网络慢时仍持续检查。
            if stop.wait(.15):
                break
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
        if stop.wait(.09):
            break
    report("已停止等待。")


class Panel:
    def __init__(self, root):
        self.root = root
        root.title("微信当日选座助手")
        frame = ttk.Frame(root, padding=16)
        frame.pack(fill="both", expand=True)
        ttk.Label(frame, text="打开电脑微信的座位图，按 F8 开始。", font=("Microsoft YaHei UI",12)).pack(anchor="w")
        ttk.Label(frame, text="检测当前可见座号。先调整地图缩放和位置，等待时保持微信在前台。").pack(anchor="w", pady=(6,12))
        self.interval = tk.StringVar(value="手动")
        row = ttk.Frame(frame)
        row.pack(anchor="w")
        ttk.Label(row, text="点击网页「刷新」").pack(side="left")
        ttk.Combobox(row, state="readonly", width=8, textvariable=self.interval,
                     values=("手动","1 秒","2 秒","3 秒","5 秒","10 秒")).pack(side="left",padx=8)
        self.submit = tk.BooleanVar(value=False)
        ttk.Checkbutton(frame, text="发现可选座后自动确认。若座位已被占，继续等空位。",
                        variable=self.submit).pack(anchor="w", pady=8)
        preferences = self.load_preferences()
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
        ttk.Label(frame,text="手动模式下，等待时再按 F8 刷新。F10 停止。").pack(anchor="w")
        self.status = tk.StringVar(value="就绪。默认只预选。")
        ttk.Label(frame,textvariable=self.status,wraplength=450).pack(anchor="w",pady=(10,2))
        self.map_status = tk.StringVar()
        ttk.Label(frame,textvariable=self.map_status,wraplength=450).pack(anchor="w")
        self.stop = threading.Event()
        self.refresh_now = threading.Event()
        self.messages = queue.Queue()
        self.worker = None
        self.down = set()
        root.protocol("WM_DELETE_WINDOW",self.close)
        self.poll()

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
            PREFERENCE_FILE.write_text(json.dumps({"prioritize": self.prioritize.get(), **doors}), encoding="utf-8")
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
        doors = {side: field.current() for side, field in self.door_fields.items()}
        self.save_preferences(doors)
        def run():
            try:
                with auto.UIAutomationInitializerInThread():
                    page = SeatPage.foreground()
                    page.prioritize = prioritize
                    page.doors = doors
                    page.map_report = lambda summary: self.messages.put((summary,))
                    self.messages.put(f"正在检测 {len(page.numbers)} 个可见座号，F10 可停止。")
                    watch(page,self.stop,self.refresh_now,secs,submit,self.messages.put)
            except Exception as err:
                self.messages.put(f"已停止：{err}")
        self.worker=threading.Thread(target=run,daemon=True)
        self.worker.start()

    def poll(self):
        for key in (win32con.VK_F8,win32con.VK_F10):
            if win32api.GetAsyncKeyState(key) & 0x8000:
                if key not in self.down:
                    self.down.add(key)
                    if key==win32con.VK_F10:
                        self.stop.set()
                    else:
                        self.launch()
            else:
                self.down.discard(key)
        while not self.messages.empty():
            message = self.messages.get_nowait()
            if isinstance(message, tuple):
                self.map_status.set(message[0])
            else:
                self.status.set(message)
        self.root.after(30,self.poll)

    def close(self):
        self.stop.set()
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
