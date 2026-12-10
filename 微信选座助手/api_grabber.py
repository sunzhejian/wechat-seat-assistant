"""协议直连抢座与全域捡漏引擎（融合 IGoLibrary 协议层与本地安静选座算法）。

支持两种使用方式：
1. 被 `选座助手.pyw` 桌面界面调用（后台线程运行，无需微信前台）。
2. 直接命令行运行，实现快速授权、查看全馆余位、全域捡漏抢座并自动发 QQ 邮件。
"""

from __future__ import annotations

import argparse
import json
import sys
import threading
import time
from bisect import bisect_left
from dataclasses import dataclass, field
from datetime import datetime
from pathlib import Path
from statistics import median
from typing import Callable, Iterable

from mail_alert import MailConfig, alert_message, send_mail, success_message
from map_vision import Lane, MapFeatures, _bands, _doorways, _join_marks
from seat_preference import Position, rank_seats
from traceint_api import (
    AUTH_QR_URL,
    CHINA_TIME,
    AuthError,
    LibraryLayout,
    LibrarySummary,
    ReservationInfo,
    RetryLaterError,
    SeatInfo,
    SeatTakenError,
    SessionStore,
    StopRequiredError,
    TraceIntClient,
    TraceIntError,
    exchange_code_for_cookie,
    normalize_cookie,
    parse_cookie_expiry,
)


OBSTACLE_TYPES = frozenset({2, 6, 8})  # 桌子、柱子、书架
ENTRANCE_TYPE = 3


@dataclass(frozen=True)
class GrabConfig:
    lib_ids: tuple[int, ...] = ()  # 为空时表示扫描全部开放场馆（全域捡漏）
    target_seats: tuple[str, ...] = ()  # 按座号或 seat_key 限定目标座位；为空表示任意空座
    blacklist: frozenset[str] = frozenset()  # 格式："lib_id:seat_key" 或 "lib_id:seat_name" 或 "seat_key"
    mode: str = "fast"  # "fast"（最快抢任意空位）或 "quiet"（≥3空位时结合结构化入口/过道优先安静位）
    doors: dict[str, int] = field(default_factory=dict)
    interval: float = 1.5
    notify_mail: bool = True
    notify_on_error: bool = True
    direct_probe_count: int = 1  # 当列表全部显示 0 余位时，每轮顺带直查的开放场馆数，降低列表缓存延迟
    max_seconds: float | None = None
    seat_cooldown: float = 8.0


@dataclass(frozen=True)
class BookingResult:
    success: bool
    reason: str
    lib_id: int = 0
    lib_name: str = ""
    lib_floor: str = ""
    seat_key: str = ""
    seat_name: str = ""
    deadline: str = ""
    already_had_seat: bool = False
    mail_sent: bool = False
    mail_detail: str = ""
    rounds: int = 0
    requests: int = 0

    def to_dict(self) -> dict:
        return {
            "success": self.success,
            "reason": self.reason,
            "lib_id": self.lib_id,
            "lib_name": self.lib_name,
            "lib_floor": self.lib_floor,
            "seat_key": self.seat_key,
            "seat_name": self.seat_name,
            "deadline": self.deadline,
            "already_had_seat": self.already_had_seat,
            "mail_sent": self.mail_sent,
            "mail_detail": self.mail_detail,
            "rounds": self.rounds,
            "requests": self.requests,
        }


def layout_to_map_features(layout: LibraryLayout) -> tuple[list[Position], MapFeatures | None]:
    """把 TraceInt 官方 JSON 设施（入口/桌/柱/书架）转为 seat_preference 可消费的精确 MapFeatures。"""
    positions = [
        Position(seat.key, float(seat.x), float(seat.y), 1.0, 1.0)
        for seat in layout.seats
    ]
    if len(positions) < 6:
        return positions, None

    rows = _bands(positions)
    gaps = sorted(
        b.x - a.x
        for row in rows
        for a, b in zip(row, row[1:])
        if b.x - a.x > 0.1
    )
    if len(gaps) < 5:
        return positions, None
    pitch = float(gaps[(len(gaps) - 1) * 2 // 5])
    if pitch <= 0:
        return positions, None

    min_x = min(p.x for p in positions)
    max_x = max(p.x for p in positions)
    min_y = min(p.y for p in positions)
    max_y = max(p.y for p in positions)

    entrance_points = [
        (float(item.x), float(item.y))
        for item in layout.facilities
        if item.item_type == ENTRANCE_TYPE
    ]
    obstacles = [
        (float(item.x), float(item.y))
        for item in layout.facilities
        if item.item_type in OBSTACLE_TYPES
    ]

    def has_obstacle(cx: float, cy: float, half_x: float, half_y: float) -> bool:
        return any(
            abs(ox - cx) <= half_x and abs(oy - cy) <= half_y
            for ox, oy in obstacles
        )

    entrances = (
        _doorways(entrance_points, pitch, (min_x, max_x, min_y, max_y))
        if entrance_points
        else ()
    )

    passages: list[Lane] = []
    vertical: list[tuple[float, float]] = []
    for row in rows:
        for a, b in zip(row, row[1:]):
            if b.x - a.x <= 1.7 * pitch:
                continue
            cx, cy = (a.x + b.x) / 2.0, (a.y + b.y) / 2.0
            if not has_obstacle(cx, cy, 0.45 * pitch, 0.45 * pitch):
                vertical.append((cx, cy))
    for lane, count in _join_marks(vertical, pitch, 3.25, False):
        if count >= 2:
            passages.append(
                Lane(True, lane.fixed, lane.start - 0.45 * pitch, lane.end + 0.45 * pitch, 0.45 * pitch)
            )

    for upper, lower in zip(rows, rows[1:]):
        y0 = median(p.y for p in upper)
        y1 = median(p.y for p in lower)
        if not 1.45 * pitch <= y1 - y0 <= 4.0 * pitch:
            continue
        cy = (y0 + y1) / 2.0
        lower_x = [p.x for p in lower]
        clear: list[tuple[float, float]] = []
        for p in upper:
            idx = bisect_left(lower_x, p.x)
            near = lower_x[max(0, idx - 1):min(len(lower_x), idx + 1)]
            if near and min(abs(x - p.x) for x in near) < 0.38 * pitch:
                if not has_obstacle(p.x, cy, 0.45 * pitch, 0.35 * pitch):
                    clear.append((p.x, cy))
        for lane, count in _join_marks(clear, pitch, 1.65, True):
            if count >= 2:
                passages.append(
                    Lane(
                        False,
                        lane.fixed,
                        lane.start - 0.45 * pitch,
                        lane.end + 0.45 * pitch,
                        min(0.75 * pitch, (y1 - y0 - pitch) / 2.0),
                    )
                )

    if not entrances and not passages:
        return positions, None
    return positions, MapFeatures(pitch, entrances, tuple(passages))


def _is_blacklisted(lib_id: int, seat: SeatInfo, blacklist: frozenset[str]) -> bool:
    if not blacklist:
        return False
    return (
        seat.key in blacklist
        or f"{lib_id}:{seat.key}" in blacklist
        or f"{lib_id}:{seat.name}" in blacklist
    )


def _matches_target(seat: SeatInfo, targets: tuple[str, ...]) -> bool:
    if not targets:
        return True
    return seat.name in targets or seat.key in targets


def select_candidates(
    layout: LibraryLayout,
    config: GrabConfig,
    cooldown_keys: set[str] | None = None,
) -> list[SeatInfo]:
    """筛选并排序当前场馆的可预约座位。"""
    skipped = cooldown_keys or set()
    available = [
        seat
        for seat in layout.seats
        if seat.is_available
        and seat.key not in skipped
        and not _is_blacklisted(layout.lib_id, seat, config.blacklist)
        and _matches_target(seat, config.target_seats)
    ]
    if not available:
        return []

    # 优先 seat_status == 1（官方明确标记空闲）的座位，其他未占用状态放后面兜底。
    available.sort(key=lambda s: (0 if s.seat_status in (None, 1) else 1))

    if config.mode != "quiet" or len(available) < 3:
        return available

    positions, features = layout_to_map_features(layout)
    by_key = {seat.key: seat for seat in available}
    ordered_keys = rank_seats(
        positions,
        [seat.key for seat in available],
        config.doors,
        preferred=True,
        features=features,
    )
    return [by_key[k] for k in ordered_keys if k in by_key]


class GlobalLeakRunner:
    """后台极速全域捡漏与多场馆抢座协调器。"""

    def __init__(
        self,
        client: TraceIntClient,
        config: GrabConfig,
        stop_event: threading.Event | None = None,
        log_cb: Callable[[str], None] | None = None,
        mail_config: MailConfig | None = None,
    ):
        self.client = client
        self.config = config
        self.stop_event = stop_event or threading.Event()
        self.log_cb = log_cb or (lambda msg: None)
        self.mail_config = mail_config

    def _log(self, text: str) -> None:
        stamp = datetime.now(CHINA_TIME).strftime("%H:%M:%S")
        self.log_cb(f"[{stamp}] {text}")

    def _send_mail_safe(self, subject: str, body: str) -> tuple[bool, str]:
        if not self.config.notify_mail:
            return False, "未开启邮件提醒"
        cfg = self.mail_config if self.mail_config is not None else MailConfig.load()
        if not cfg.enabled:
            return False, "QQ 邮箱提醒未启用"
        try:
            send_mail(cfg, subject, body)
            self._log(f"已发送 QQ 邮件提醒到 {cfg.address}。")
            return True, f"已发送到 {cfg.address}"
        except Exception as err:
            self._log(f"邮件发送失败：{err}")
            return False, str(err)

    def _finish_with_reservation(
        self,
        lib_id: int,
        lib_name: str,
        lib_floor: str,
        seat_key: str,
        seat_name: str,
        rounds: int,
        requests: int,
        already_had: bool = False,
    ) -> BookingResult:
        deadline = ""
        try:
            current, _ = self.client.get_index()
            if current is not None:
                lib_id = current.lib_id or lib_id
                lib_name = current.lib_name or lib_name
                lib_floor = current.lib_floor or lib_floor
                seat_key = current.seat_key or seat_key
                seat_name = current.seat_name or seat_name
                deadline = current.exp_date_str or ""
        except Exception:
            pass

        reason = (
            f"账号当前已有座位：{lib_name} {seat_name} 号"
            if already_had
            else f"抢座成功：{lib_name} {seat_name} 号"
        )
        if deadline:
            reason += f"（签到截止：{deadline}）"
        self._log(reason)

        sent, detail = False, ""
        if not already_had or self.config.notify_mail:
            subj, body = success_message(lib_name, seat_name, deadline=deadline, floor=lib_floor)
            if already_had:
                subj = f"已有图书馆座位 · {lib_name} {seat_name} 号"
            sent, detail = self._send_mail_safe(subj, body)

        return BookingResult(
            success=True,
            reason=reason,
            lib_id=lib_id,
            lib_name=lib_name,
            lib_floor=lib_floor,
            seat_key=seat_key,
            seat_name=seat_name,
            deadline=deadline,
            already_had_seat=already_had,
            mail_sent=sent,
            mail_detail=detail,
            rounds=rounds,
            requests=requests,
        )

    def run(self) -> BookingResult:
        started = time.monotonic()
        rounds = 0
        requests = 0
        seat_cooldowns: dict[tuple[int, str], float] = {}
        probe_cursor = 0

        try:
            requests += 1
            existing, profile = self.client.get_index()
            if profile.school or profile.student_name or profile.nick:
                who = profile.student_name or profile.nick or profile.user_id
                self._log(f"会话校验通过：{profile.school} {who}".strip())
            if existing is not None:
                return self._finish_with_reservation(
                    existing.lib_id,
                    existing.lib_name,
                    existing.lib_floor,
                    existing.seat_key,
                    existing.seat_name,
                    rounds=0,
                    requests=requests,
                    already_had=True,
                )

            interval = max(0.8, float(self.config.interval))
            target_lib_set = set(self.config.lib_ids)
            self._log(
                f"开始后台{'全域捡漏' if not target_lib_set else f'监控 {len(target_lib_set)} 个场馆'}，"
                f"策略={'极速任意空座' if self.config.mode == 'fast' else '安静位置优先'}，"
                f"间隔={interval:.1f}s。"
            )

            while not self.stop_event.is_set():
                if self.config.max_seconds and (time.monotonic() - started) >= self.config.max_seconds:
                    msg = f"达到设定运行时长（{self.config.max_seconds:.0f} 秒），尚未发现可预约空位。"
                    self._log(msg)
                    return BookingResult(False, msg, rounds=rounds, requests=requests)

                rounds += 1
                now = time.monotonic()
                seat_cooldowns = {k: exp for k, exp in seat_cooldowns.items() if exp > now}

                try:
                    requests += 1
                    libraries = self.client.get_libraries()
                except RetryLaterError as err:
                    self._log(f"第 {rounds} 轮拉取场馆列表受限：{err}，退避 2 秒后重试。")
                    if self.stop_event.wait(2.0):
                        break
                    continue

                open_libs = [
                    lib for lib in libraries
                    if lib.is_open and (not target_lib_set or lib.lib_id in target_lib_set)
                ]
                if not open_libs:
                    self._log(f"第 {rounds} 轮：当前没有处于开放状态的目标场馆，继续等待。")
                    if self.stop_event.wait(interval):
                        break
                    continue

                # 1) 优先立即扫描列表显示有余位的场馆；2) 若仅选了少数场馆（<=3），直接全扫以消除列表缓存延迟。
                with_free = sorted(
                    (lib for lib in open_libs if lib.estimated_free > 0),
                    key=lambda lib: lib.estimated_free,
                    reverse=True,
                )
                if with_free:
                    to_scan = with_free
                elif len(open_libs) <= 3:
                    to_scan = open_libs
                else:
                    probe_n = max(0, min(self.config.direct_probe_count, len(open_libs)))
                    to_scan = [
                        open_libs[(probe_cursor + idx) % len(open_libs)]
                        for idx in range(probe_n)
                    ]
                    probe_cursor = (probe_cursor + max(1, probe_n)) % len(open_libs)

                if rounds == 1 or rounds % 10 == 0 or with_free:
                    free_summary = ", ".join(f"{l.name}({l.estimated_free})" for l in with_free[:5])
                    self._log(
                        f"第 {rounds} 轮：开放场馆 {len(open_libs)} 个，"
                        + (f"发现余位：{free_summary}" if free_summary else "列表暂报 0 余位，继续轮询。")
                    )

                for lib in to_scan:
                    if self.stop_event.is_set():
                        break
                    try:
                        requests += 1
                        layout = self.client.get_library_layout(lib.lib_id)
                    except RetryLaterError as err:
                        self._log(f"读取 {lib.name} 座位图受限：{err}，退避 2 秒。")
                        if self.stop_event.wait(2.0):
                            break
                        continue

                    cooling = {
                        seat_key for (cid, seat_key), exp in seat_cooldowns.items()
                        if cid == lib.lib_id and exp > time.monotonic()
                    }
                    candidates = select_candidates(layout, self.config, cooling)
                    if not candidates:
                        continue

                    self._log(f"{lib.name} 发现 {len(candidates)} 个可尝试空位，立即提交预约。")
                    for seat in candidates:
                        if self.stop_event.is_set():
                            break
                        try:
                            requests += 1
                            ok = self.client.reserve_seat(lib.lib_id, seat.key)
                        except SeatTakenError as err:
                            seat_cooldowns[(lib.lib_id, seat.key)] = time.monotonic() + self.config.seat_cooldown
                            self._log(f"{lib.name} {seat.name} 号已被占（{err}），立即切换下一空位。")
                            continue
                        except RetryLaterError as err:
                            self._log(f"提交 {lib.name} {seat.name} 号时触发重试提示（{err}），退避 2 秒。")
                            if self.stop_event.wait(2.0):
                                break
                            break

                        if ok:
                            return self._finish_with_reservation(
                                lib.lib_id,
                                lib.name,
                                lib.floor,
                                seat.key,
                                seat.name,
                                rounds=rounds,
                                requests=requests,
                                already_had=False,
                            )
                        seat_cooldowns[(lib.lib_id, seat.key)] = time.monotonic() + self.config.seat_cooldown
                        self._log(f"{lib.name} {seat.name} 号返回未成功，尝试下一个空位。")

                if self.stop_event.wait(interval):
                    break

            msg = "已手动停止抢座。"
            self._log(msg)
            return BookingResult(False, msg, rounds=rounds, requests=requests)

        except (AuthError, StopRequiredError, TraceIntError) as err:
            msg = str(err)
            self._log(f"任务已停止：{msg}")
            sent, detail = False, ""
            if self.config.notify_mail and self.config.notify_on_error:
                title = "会话已失效" if isinstance(err, AuthError) else "抢座任务已停止"
                sent, detail = self._send_mail_safe(*alert_message(title, msg))
            return BookingResult(
                False,
                msg,
                mail_sent=sent,
                mail_detail=detail,
                rounds=rounds,
                requests=requests,
            )


def _load_cookie(args: argparse.Namespace, store: SessionStore) -> str:
    if getattr(args, "cookie", None):
        return normalize_cookie(args.cookie)
    if getattr(args, "link", None):
        cookie = exchange_code_for_cookie(args.link)
        store.save(cookie, source="oauth_link")
        return cookie
    saved = store.load()
    if saved is None:
        raise AuthError("本机尚未保存会话 Cookie，请先执行 auth 命令或传入 --link / --cookie。")
    return saved.cookie


def _print_libraries(libs: Iterable[LibrarySummary]) -> None:
    print(f"{'ID':>8}  {'状态':<4}  {'估余位':>6}  {'总/用/约':<13}  {'楼层':<6}  名称")
    for lib in libs:
        state = "开放" if lib.is_open else "关闭"
        counts = f"{lib.seats_total}/{lib.seats_used}/{lib.seats_booking}"
        print(f"{lib.lib_id:>8}  {state:<4}  {lib.estimated_free:>6}  {counts:<13}  {lib.floor:<6}  {lib.name}")


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="微信选座助手 · TraceInt 协议直连极速抢座命令行")
    sub = parser.add_subparsers(dest="command", required=True)

    sub.add_parser("qr-url", help="打印微信扫码授权链接")

    p_auth = sub.add_parser("auth", help="用微信授权链接（含 code）或 Cookie 登录并加密保存")
    g_auth = p_auth.add_mutually_exclusive_group(required=True)
    g_auth.add_argument("--link", help="微信扫码后复制的授权链接或 32 位 code")
    g_auth.add_argument("--cookie", help="直接传入完整的 Cookie 字符串")

    p_status = sub.add_parser("status", help="查看当前会话、已有预约及全馆余位")
    p_status.add_argument("--cookie", help="临时覆盖 Cookie")

    p_grab = sub.add_parser("grab", help="启动后台极速抢座 / 全域捡漏")
    p_grab.add_argument("--link", help="顺便用授权链接换取并保存 Cookie")
    p_grab.add_argument("--cookie", help="临时使用指定 Cookie")
    p_grab.add_argument("--libs", help="逗号分隔的场馆 lib_id；不填则扫描全部开放场馆")
    p_grab.add_argument("--seats", help="逗号分隔的目标座号或 seat_key；不填则任意空座")
    p_grab.add_argument("--blacklist", help="逗号分隔的黑名单（lib_id:座号 或 seat_key）")
    p_grab.add_argument("--mode", choices=("fast", "quiet"), default="fast", help="选座模式，默认 fast")
    p_grab.add_argument("--interval", type=float, default=1.5, help="轮询间隔（秒），默认 1.5")
    p_grab.add_argument("--max-seconds", type=float, default=None, help="最长运行时长（秒），默认一直运行")
    p_grab.add_argument("--no-mail", action="store_true", help="关闭 QQ 邮件提醒")
    p_grab.add_argument("--result-file", help="将最终结果 JSON 写入指定路径")
    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    store = SessionStore()

    if args.command == "qr-url":
        print(AUTH_QR_URL)
        return 0

    if args.command == "auth":
        if args.link:
            cookie = exchange_code_for_cookie(args.link)
            saved = store.save(cookie, source="oauth_link")
        else:
            cookie = normalize_cookie(args.cookie)
            saved = store.save(cookie, source="manual_cookie")
        client = TraceIntClient(saved.cookie)
        try:
            reservation, profile = client.get_index()
            libs = client.get_libraries()
        finally:
            client.close()
        exp_text = saved.expires_at.strftime("%Y-%m-%d %H:%M:%S") if saved.expires_at else "未知"
        print(f"授权成功！学校：{profile.school or '未知'} | 用户：{profile.student_name or profile.nick or profile.user_id} | Cookie 到期：{exp_text}")
        if reservation:
            print(f"当前已有预约：{reservation.lib_name} {reservation.seat_name} 号（截止：{reservation.exp_date_str}）")
        _print_libraries(libs)
        return 0

    if args.command == "status":
        cookie = _load_cookie(args, store)
        exp = parse_cookie_expiry(cookie)
        client = TraceIntClient(cookie)
        try:
            reservation, profile = client.get_index()
            libs = client.get_libraries()
        finally:
            client.close()
        print(f"学校：{profile.school or '未知'} | 用户：{profile.student_name or profile.nick or profile.user_id}")
        print(f"Cookie 到期：{exp.strftime('%Y-%m-%d %H:%M:%S') if exp else '未知'}")
        if reservation:
            print(f"当前预约：{reservation.lib_name} {reservation.seat_name} 号（截止：{reservation.exp_date_str}）")
        else:
            print("当前预约：无")
        _print_libraries(libs)
        return 0

    if args.command == "grab":
        cookie = _load_cookie(args, store)
        lib_ids = tuple(int(x.strip()) for x in (args.libs or "").split(",") if x.strip())
        target_seats = tuple(x.strip() for x in (args.seats or "").split(",") if x.strip())
        blacklist = frozenset(x.strip() for x in (args.blacklist or "").split(",") if x.strip())
        config = GrabConfig(
            lib_ids=lib_ids,
            target_seats=target_seats,
            blacklist=blacklist,
            mode=args.mode,
            interval=args.interval,
            notify_mail=not args.no_mail,
            max_seconds=args.max_seconds,
        )
        client = TraceIntClient(cookie)
        try:
            runner = GlobalLeakRunner(client, config, log_cb=lambda m: print(m, flush=True))
            result = runner.run()
        finally:
            client.close()
        if args.result_file:
            Path(args.result_file).write_text(
                json.dumps(result.to_dict(), ensure_ascii=False, indent=2),
                encoding="utf-8",
            )
        return 0 if result.success else 1

    return 2


if __name__ == "__main__":
    raise SystemExit(main())
