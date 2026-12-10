"""融合升级模块（traceint_api + api_grabber + mail_alert）单元测试。"""

from __future__ import annotations

import base64
import json
import tempfile
import unittest
from datetime import datetime, timedelta
from pathlib import Path

from api_grabber import (
    GlobalLeakRunner,
    GrabConfig,
    layout_to_map_features,
    select_candidates,
)
from mail_alert import MailConfig, success_message
from traceint_api import (
    CHINA_TIME,
    AuthError,
    FacilityInfo,
    LibraryLayout,
    LibrarySummary,
    ReservationInfo,
    RetryLaterError,
    SeatInfo,
    SeatTakenError,
    SessionStore,
    StopRequiredError,
    UserProfile,
    _collect_set_cookies,
    extract_code,
    is_cookie_expired,
    map_index,
    map_libraries,
    map_library_layout,
    map_reserve_result,
    parse_cookie_expiry,
)


def _make_jwt(expire_at: int) -> str:
    header = base64.urlsafe_b64encode(json.dumps({"alg": "RS256"}).encode()).decode().rstrip("=")
    payload = base64.urlsafe_b64encode(json.dumps({"expireAt": expire_at}).encode()).decode().rstrip("=")
    return f"{header}.{payload}.sig"


class TraceIntProtocolTests(unittest.TestCase):
    def test_extract_code(self):
        code = "0123456789abcdef0123456789ABCDEF"
        url = f"https://wechat.v2.traceint.com/index.php/graphql?code={code}&state=1"
        self.assertEqual(extract_code(url), code)
        self.assertEqual(extract_code(code), code)
        with self.assertRaises(ValueError):
            extract_code("https://example.com/?code=short")

    def test_jwt_expiry(self):
        future_ts = int((datetime.now(CHINA_TIME) + timedelta(hours=2)).timestamp())
        past_ts = int((datetime.now(CHINA_TIME) - timedelta(minutes=5)).timestamp())
        future_cookie = f"SERVERID=abc; Authorization={_make_jwt(future_ts)}"
        past_cookie = f"Authorization={_make_jwt(past_ts)}"
        self.assertIsNotNone(parse_cookie_expiry(future_cookie))
        self.assertFalse(is_cookie_expired(future_cookie))
        self.assertTrue(is_cookie_expired(past_cookie))

    def test_collect_set_cookies(self):
        bag = {}
        _collect_set_cookies(
            [
                "SERVERID=s1|123|456; Path=/; HttpOnly",
                "Authorization=eyJ.abc.def; Path=/; SameSite=None; Secure",
                "old=deleted; Expires=Thu, 01 Jan 1970 00:00:00 GMT",
            ],
            bag,
        )
        self.assertEqual(bag, {"SERVERID": "s1|123|456", "Authorization": "eyJ.abc.def"})

    def test_register_cookie_without_authorization_is_rejected(self):
        from unittest.mock import patch
        import traceint_api

        class FakeHeaders:
            def get_all(self, name):
                return ["Register=0123456789abcdef0123456789abcdef; Path=/", "SERVERID=s1|1|2; Path=/"]
            def get(self, name):
                return None

        class FakeResp:
            status = 200
            headers = FakeHeaders()
            def __enter__(self): return self
            def __exit__(self, *a): return False

        class FakeOpener:
            def open(self, req, timeout=12): return FakeResp()

        with patch.object(traceint_api.urllib.request, "build_opener", return_value=FakeOpener()):
            with self.assertRaises(AuthError) as ctx:
                traceint_api.exchange_code_for_cookie("0123456789abcdef0123456789abcdef")
            self.assertIn("Register", str(ctx.exception))

    def test_map_libraries_and_layout(self):
        libs = map_libraries(
            {
                "data": {
                    "userAuth": {
                        "reserve": {
                            "libs": [
                                {"lib_id": 1, "lib_floor": "0", "is_open": True, "lib_name": "占位"},
                                {
                                    "lib_id": 101,
                                    "lib_floor": "2楼",
                                    "is_open": True,
                                    "lib_name": "二楼自习室",
                                    "lib_rt": {
                                        "seats_total": 100,
                                        "seats_used": 95,
                                        "seats_booking": 2,
                                        "seats_has": 3,
                                    },
                                },
                            ]
                        }
                    }
                }
            }
        )
        self.assertEqual(len(libs), 1)
        self.assertEqual(libs[0].lib_id, 101)
        self.assertEqual(libs[0].estimated_free, 3)

        layout = map_library_layout(
            {
                "data": {
                    "userAuth": {
                        "reserve": {
                            "libs": [
                                {
                                    "lib_id": 101,
                                    "is_open": True,
                                    "lib_floor": "2楼",
                                    "lib_name": "二楼自习室",
                                    "lib_layout": {
                                        "seats_total": 2,
                                        "seats_booking": 0,
                                        "seats_used": 1,
                                        "seats": [
                                            {"x": 1, "y": 1, "key": "1,1", "type": 1, "name": "10", "seat_status": 1, "status": False},
                                            {"x": 2, "y": 1, "key": "2,1", "type": 1, "name": "2", "seat_status": 3, "status": True},
                                            {"x": 0, "y": 0, "key": "", "type": 3, "name": "入口", "seat_status": 0, "status": False},
                                        ],
                                    },
                                }
                            ]
                        }
                    }
                }
            }
        )
        self.assertEqual([s.name for s in layout.seats], ["2", "10"])
        self.assertEqual(len(layout.facilities), 1)
        self.assertEqual(layout.facilities[0].item_type, 3)

    def test_error_classification(self):
        with self.assertRaises(AuthError):
            map_libraries({"data": {"userAuth": None}, "errors": [{"code": 40001, "message": "access denied!"}]})
        with self.assertRaises(StopRequiredError):
            map_reserve_result({"errors": [{"code": 1, "message": "请输入验证码"}]})
        with self.assertRaises(StopRequiredError):
            map_reserve_result({"errors": [{"code": 1, "message": "取消预约后5分钟内不可再次预约"}]})
        with self.assertRaises(SeatTakenError):
            map_reserve_result({"errors": [{"code": 1, "message": "该座位已被他人预定"}]})
        with self.assertRaises(RetryLaterError):
            map_reserve_result({"errors": [{"code": 1, "message": "请重新尝试"}]})
        self.assertTrue(map_reserve_result({"data": {"userAuth": {"reserve": {"reserueSeat": True}}}}))

    def test_dpapi_session_store(self):
        with tempfile.TemporaryDirectory() as tmp:
            store = SessionStore(Path(tmp) / "session.json")
            future_ts = int((datetime.now(CHINA_TIME) + timedelta(hours=1)).timestamp())
            cookie = f"Authorization={_make_jwt(future_ts)}; SERVERID=xyz"
            store.save(cookie, source="test")
            loaded = store.load()
            self.assertIsNotNone(loaded)
            self.assertEqual(loaded.cookie, cookie)
            self.assertIn("protected_cookie", (Path(tmp) / "session.json").read_text(encoding="utf-8"))
            self.assertNotIn("SERVERID=xyz", (Path(tmp) / "session.json").read_text(encoding="utf-8"))
            store.clear()
            self.assertIsNone(store.load())


class FusionGrabberTests(unittest.TestCase):
    def test_structured_quiet_ranking_avoids_entrance(self):
        seats = []
        idx = 1
        for y in (1, 2, 4, 5):
            for x in (1, 2, 3, 5, 6, 7):
                seats.append(SeatInfo(f"{x},{y}", str(idx), x, y, is_occupied=False, seat_status=1))
                idx += 1
        facilities = (
            FacilityInfo(3, 1, 0, "北门"),
            FacilityInfo(3, 2, 0, "北门"),
        )
        layout = LibraryLayout(101, "测试馆", "2楼", True, len(seats), 0, 0, tuple(seats), facilities)
        _, features = layout_to_map_features(layout)
        self.assertIsNotNone(features)
        self.assertGreaterEqual(len(features.entrances), 1)

        ranked = select_candidates(layout, GrabConfig(mode="quiet"))
        # 最安静的座位应远离位于 (1..2, 0) 的北门，位于较深行 y=5 且远离入口 x
        self.assertEqual(ranked[0].y, 5)
        self.assertGreaterEqual(ranked[0].x, 5)

        fast = select_candidates(layout, GrabConfig(mode="fast", blacklist=frozenset({"101:1"})))
        self.assertNotEqual(fast[0].name, "1")

    def test_global_leak_skips_taken_and_books_next(self):
        class FakeClient:
            def __init__(self):
                self.booked = False
                self.attempts = []

            def get_index(self):
                if self.booked:
                    return (
                        ReservationInfo("tok", 101, "二楼自习室", "2楼", "2,1", "2", None, "15:25:00"),
                        UserProfile("u1", "小明", "测试大学"),
                    )
                return None, UserProfile("u1", "小明", "测试大学")

            def get_libraries(self):
                return [
                    LibrarySummary(100, "一楼满员", "1楼", True, 50, 50, 0, 0),
                    LibrarySummary(101, "二楼自习室", "2楼", True, 50, 48, 0, 2),
                ]

            def get_library_layout(self, lib_id):
                return LibraryLayout(
                    lib_id,
                    "二楼自习室",
                    "2楼",
                    True,
                    50,
                    0,
                    48,
                    (
                        SeatInfo("1,1", "1", 1, 1, False, 1),
                        SeatInfo("2,1", "2", 2, 1, False, 1),
                    ),
                )

            def reserve_seat(self, lib_id, seat_key):
                self.attempts.append((lib_id, seat_key))
                if seat_key == "1,1":
                    raise SeatTakenError("该座位已被他人预定")
                self.booked = True
                return True

        client = FakeClient()
        runner = GlobalLeakRunner(
            client,
            GrabConfig(mode="fast", interval=0.8, notify_mail=False),
            mail_config=MailConfig(enabled=False),
        )
        result = runner.run()
        self.assertTrue(result.success)
        self.assertEqual(result.seat_name, "2")
        self.assertEqual(result.deadline, "15:25:00")
        self.assertEqual(client.attempts, [(101, "1,1"), (101, "2,1")])

    def test_success_message_includes_deadline(self):
        subj, body = success_message("二楼自习室", "2", deadline="15:25:00", floor="2楼")
        self.assertIn("2 号", subj)
        self.assertIn("15:25:00", body)


class PanningOptimizationTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        import importlib.machinery
        import importlib.util

        path = Path(__file__).resolve().parent / "选座助手.pyw"
        loader = importlib.machinery.SourceFileLoader("seat_assistant_gui", str(path))
        spec = importlib.util.spec_from_loader(loader.name, loader)
        mod = importlib.util.module_from_spec(spec)
        loader.exec_module(mod)
        cls.gui = mod

    def test_ease_out_trajectory_slows_down_near_end(self):
        pts_down = self.gui._pan_trajectory(700, 300, 14)
        self.assertEqual(len(pts_down), 14)
        self.assertEqual(pts_down[-1], 300)
        deltas = [abs(b - a) for a, b in zip([700] + pts_down[:-1], pts_down)]
        self.assertGreater(deltas[0], deltas[-1])
        self.assertLessEqual(deltas[-1], 8)

        pts_up = self.gui._pan_trajectory(300, 700, 14)
        self.assertEqual(pts_up[-1], 700)

    def test_choose_drag_x_avoids_seat_box(self):
        Box = self.gui.Box
        area = Box(0, 100, 500, 900)
        # 默认 0.68 处 x=340，放一个座位挡住 (320..360, 620..660)
        numbers = [("12", Box(320, 620, 360, 660))]
        x = self.gui._choose_drag_x(area, numbers, 640)
        self.assertNotEqual(x, 340)
        self.assertEqual(x, 250)  # 应切换到次选 0.50 位置

    def test_view_settled_and_moved(self):
        Box = self.gui.Box
        s1 = [("1", Box(10, 100, 40, 130)), ("2", Box(60, 100, 90, 130))]
        s_jitter = [("1", Box(11, 102, 41, 132)), ("2", Box(60, 101, 90, 131))]
        s_moving = [("1", Box(10, 118, 40, 148)), ("2", Box(60, 118, 90, 148))]
        s_new = [("2", Box(60, 100, 90, 130)), ("3", Box(60, 200, 90, 230))]

        self.assertTrue(self.gui._view_settled(s1, s_jitter))
        self.assertFalse(self.gui._view_settled(s1, s_moving))
        self.assertFalse(self.gui._view_moved(s1, s_jitter))
        self.assertTrue(self.gui._view_moved(s1, s_moving))
        self.assertTrue(self.gui._view_moved(s1, s_new))

    def test_watch_rebuilds_after_refresh_and_flips_on_edge_to_find_middle_seat(self):
        import threading

        Box = self.gui.Box

        class FakeSeatPage:
            def __init__(self):
                self.room_name = "二楼自习室"
                self.screen = "bottom"  # 模拟起手已在最底部
                self.numbers = [("90", Box(10, 100, 40, 130))]
                self.rebuilt_after_update = False
                self.updated = False
                self.clicked = []

            def check(self):
                pass

            def page_status(self):
                return "就绪"

            def update(self, stop):
                self.updated = True
                return True

            def rebuild(self, layout=None, allow_empty=False):
                if self.updated:
                    self.rebuilt_after_update = True

            def candidate(self, skipped):
                if self.screen == "middle":
                    return ("45", Box(50, 300, 80, 330))
                return None

            def advance_view(self, stop, downward):
                if downward:
                    return False  # 已在底部，向下拖不动
                self.screen = "middle"
                self.numbers = [("45", Box(50, 300, 80, 330))]
                return True

            def click(self, b, stop):
                self.clicked.append(b)
                return True

            def is_selected(self, seat):
                return seat == "45"

        page = FakeSeatPage()
        reports = []
        stop = threading.Event()
        refresh_now = threading.Event()
        self.gui.watch(page, stop, refresh_now, interval=0, submit=False, report=reports.append)
        self.assertTrue(page.rebuilt_after_update)
        self.assertEqual(len(page.clicked), 1)
        self.assertTrue(any("45 号" in r for r in reports))


if __name__ == "__main__":
    unittest.main()
