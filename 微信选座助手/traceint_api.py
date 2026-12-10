"""「我去图书馆」（TraceInt）GraphQL 协议客户端与 DPAPI 会话管理。

协议字段与请求头参考开源项目 EJianZQ/IGoLibrary（MIT License），
结合本项目的 Windows DPAPI 加密会话持久化与严格异常处理策略实现。
"""

from __future__ import annotations

import base64
import gzip
import json
import os
import re
import tempfile
import time
import urllib.error
import urllib.parse
import urllib.request
import zlib
from dataclasses import dataclass, field
from datetime import datetime, timedelta, timezone
from http.cookies import SimpleCookie
from pathlib import Path
from typing import Any

try:
    import requests
except ImportError:  # pragma: no cover - 无 requests 时退回标准库 urllib
    requests = None

try:
    import win32crypt
except ImportError:  # pragma: no cover - 非 Windows 环境回退
    win32crypt = None


CHINA_TIME = timezone(timedelta(hours=8))
DPAPI_NO_UI = 1
SESSION_FILE = Path(os.getenv("LOCALAPPDATA") or Path.home()) / "WechatSeatAssistant" / "session.json"

AUTH_QR_URL = (
    "https://open.weixin.qq.com/connect/oauth2/authorize"
    "?appid=wx2996d437cd442527"
    "&redirect_uri=https%3A//wechat.v2.traceint.com/index.php/graphql"
    "%3FoperationName%3Dindex%26query%3Dquery%257BuserAuth%257BtongJi%257Brank%257D%257D%257D"
    "&response_type=code&scope=snsapi_userinfo&state=1&connect_redirect=1"
)
COOKIE_AUTH_URL_TEMPLATE = (
    "http://wechat.v2.traceint.com/index.php/urlNew/auth.html"
    "?r={return_url}&code={code}&state=1"
)
COOKIE_RETURN_URL = "https://web.traceint.com/web/index.html"
GRAPHQL_URL = "https://wechat.v2.traceint.com/index.php/graphql/"
DEFAULT_REFERER = "https://web.traceint.com/web/index.html"
DEFAULT_ORIGIN = "https://web.traceint.com"
DESKTOP_USER_AGENT = (
    "Mozilla/5.0 (Windows NT 6.1; WOW64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/81.0.4044.138 Safari/537.36 "
    "NetType/WIFI MicroMessenger/7.0.20.1781(0x6700143B) WindowsWechat(0x63070626)"
)
APP_VERSION = "2.0.11"

CODE_IN_URL = re.compile(r"code=([A-Za-z0-9]{32})", re.IGNORECASE)
RAW_CODE = re.compile(r"^[A-Za-z0-9]{32}$")

AUTH_ERROR_KEYWORDS = (
    "access denied",
    "cookie",
    "授权",
    "未登录",
    "请重新登录",
    "登录",
    "失效",
    "过期",
    "token",
    "unauthorized",
    "forbidden",
    "expired",
)
STOP_NOTICE_RE = re.compile(
    r"验证码|安全验证|图形验证|滑动验证|人机验证"
    r"|操作(?:过于|太)?频繁|访问(?:过于|太)?频繁|请求(?:过于|太)?频繁"
    r"|已有(?:有效)?预约|已有座位|不可重复预约|您已预约"
    r"|(?:退座|取消(?:预定|预约))[^\n。]{0,24}(?:分钟|秒)[^\n。]{0,12}(?:后|再次|重新|不可)"
    r"|黑名单|禁止预约|违约"
)
SEAT_TAKEN_RE = re.compile(
    r"座位[^\n。]{0,16}(?:已被|已由|占用|预定|预约|不可预约|状态)"
    r"|已被(?:他人|别人|人)?(?:预定|预约|占用|抢占|选走)"
    r"|不可预约"
)
RETRY_REQUESTED_RE = re.compile(r"请重新尝试|请稍后再试|系统繁忙")

QUERY_LIBRARIES = (
    "query list {\n"
    " userAuth {\n"
    "  reserve {\n"
    "   libs(libType: -1) {\n"
    "    lib_id\n"
    "    lib_floor\n"
    "    is_open\n"
    "    lib_name\n"
    "    lib_type\n"
    "    lib_group_id\n"
    "    lib_comment\n"
    "    lib_rt {\n"
    "     seats_total\n"
    "     seats_used\n"
    "     seats_booking\n"
    "     seats_has\n"
    "     reserve_ttl\n"
    "     open_time\n"
    "     open_time_str\n"
    "     close_time\n"
    "     close_time_str\n"
    "     advance_booking\n"
    "    }\n"
    "   }\n"
    "   libGroups {\n"
    "    id\n"
    "    group_name\n"
    "   }\n"
    "   reserve {\n"
    "    isRecordUser\n"
    "   }\n"
    "  }\n"
    " }\n"
    "}"
)

QUERY_LIBRARY_LAYOUT = (
    "query libLayout($libId: Int, $libType: Int) {\n"
    " userAuth {\n"
    "  reserve {\n"
    "   libs(libType: $libType, libId: $libId) {\n"
    "    lib_id\n"
    "    is_open\n"
    "    lib_floor\n"
    "    lib_name\n"
    "    lib_type\n"
    "    lib_layout {\n"
    "     seats_total\n"
    "     seats_booking\n"
    "     seats_used\n"
    "     max_x\n"
    "     max_y\n"
    "     seats {\n"
    "      x\n"
    "      y\n"
    "      key\n"
    "      type\n"
    "      name\n"
    "      seat_status\n"
    "      status\n"
    "     }\n"
    "    }\n"
    "   }\n"
    "  }\n"
    " }\n"
    "}"
)

QUERY_INDEX = (
    "query index {\n"
    " userAuth {\n"
    "  reserve {\n"
    "   reserve {\n"
    "    token\n"
    "    status\n"
    "    user_id\n"
    "    user_nick\n"
    "    sch_name\n"
    "    lib_id\n"
    "    lib_name\n"
    "    lib_floor\n"
    "    seat_key\n"
    "    seat_name\n"
    "    date\n"
    "    exp_date\n"
    "    exp_date_str\n"
    "    validate_date\n"
    "    hold_date\n"
    "   }\n"
    "   getSToken\n"
    "  }\n"
    "  currentUser {\n"
    "   user_id\n"
    "   user_nick\n"
    "   user_sch_id\n"
    "   user_sch\n"
    "   user_student_no\n"
    "   user_student_name\n"
    "   user_deny {\n"
    "    deny_deadline\n"
    "   }\n"
    "  }\n"
    " }\n"
    "}"
)

MUTATION_RESERVE_SEAT = (
    "mutation reserueSeat($libId: Int!, $seatKey: String!, $captchaCode: String, $captcha: String!) {\n"
    " userAuth {\n"
    "  reserve {\n"
    "   reserueSeat(\n"
    "    libId: $libId\n"
    "    seatKey: $seatKey\n"
    "    captchaCode: $captchaCode\n"
    "    captcha: $captcha\n"
    "   )\n"
    "  }\n"
    " }\n"
    "}"
)


class TraceIntError(RuntimeError):
    """协议请求基础异常。"""

    def __init__(self, message: str, code: int | None = None):
        super().__init__(message)
        self.code = code


class AuthError(TraceIntError):
    """Cookie 缺失、无效或已过期。"""


class StopRequiredError(TraceIntError):
    """命中验证码、限频、冷却期或已有预约，必须立即停止。"""


class SeatTakenError(TraceIntError):
    """目标座位已被占用，可跳过尝试其他空位。"""


class RetryLaterError(TraceIntError):
    """服务端短暂繁忙或要求稍后重试，退避后继续。"""


@dataclass(frozen=True)
class LibrarySummary:
    lib_id: int
    name: str
    floor: str
    is_open: bool
    seats_total: int = 0
    seats_used: int = 0
    seats_booking: int = 0
    seats_has: int | None = None
    open_time_str: str = ""
    close_time_str: str = ""

    @property
    def estimated_free(self) -> int:
        computed = max(0, self.seats_total - self.seats_used - self.seats_booking)
        if self.seats_has is not None:
            return max(self.seats_has, computed) if self.seats_has >= 0 else computed
        return computed


@dataclass(frozen=True)
class SeatInfo:
    key: str
    name: str
    x: int
    y: int
    is_occupied: bool
    seat_status: int | None = None

    @property
    def is_available(self) -> bool:
        return not self.is_occupied


@dataclass(frozen=True)
class FacilityInfo:
    item_type: int
    x: int
    y: int
    name: str = ""


@dataclass(frozen=True)
class LibraryLayout:
    lib_id: int
    name: str
    floor: str
    is_open: bool
    seats_total: int
    seats_booking: int
    seats_used: int
    seats: tuple[SeatInfo, ...]
    facilities: tuple[FacilityInfo, ...] = ()
    max_x: int | None = None
    max_y: int | None = None

    @property
    def available_seats(self) -> list[SeatInfo]:
        return [seat for seat in self.seats if seat.is_available]


@dataclass(frozen=True)
class ReservationInfo:
    token: str
    lib_id: int
    lib_name: str
    lib_floor: str
    seat_key: str
    seat_name: str
    exp_date: int | None = None
    exp_date_str: str = ""
    status: Any = None


@dataclass(frozen=True)
class UserProfile:
    user_id: str = ""
    nick: str = ""
    school: str = ""
    student_name: str = ""
    deny_deadline: str = ""


@dataclass(frozen=True)
class SavedSession:
    cookie: str
    source: str = ""
    saved_at: str = ""
    expires_at: datetime | None = None


def extract_code(text: str) -> str:
    """从微信授权链接或原始 code 字符串中提取 32 位授权码。"""
    cleaned = (text or "").strip()
    if not cleaned:
        raise ValueError("授权链接或 code 不能为空。")
    match = CODE_IN_URL.search(cleaned)
    if match:
        return match.group(1)
    if RAW_CODE.fullmatch(cleaned):
        return cleaned
    raise ValueError("未在输入中找到有效的 32 位 code 参数，请确认复制的是微信授权后的完整链接。")


def normalize_cookie(cookie: str) -> str:
    """规范化用户输入的 Cookie 字符串。"""
    cleaned = " ".join((cookie or "").strip().splitlines()).strip()
    if cleaned.lower().startswith("cookie:"):
        cleaned = cleaned.split(":", 1)[1].strip()
    if not cleaned:
        raise ValueError("Cookie 不能为空。")
    return cleaned


def extract_authorization_jwt(cookie: str) -> str:
    for segment in (cookie or "").split(";"):
        part = segment.strip()
        if part.lower().startswith("authorization="):
            token = part.split("=", 1)[1].strip()
            if token.count(".") == 2 and token.lower().startswith("ey"):
                return token
    candidate = (cookie or "").strip()
    if candidate.count(".") == 2 and candidate.lower().startswith("ey"):
        return candidate
    return ""


def parse_cookie_expiry(cookie: str) -> datetime | None:
    """从 Authorization JWT 中解析过期时间（北京时间）。"""
    token = extract_authorization_jwt(cookie)
    if not token:
        return None
    parts = token.split(".")
    if len(parts) < 2:
        return None
    payload = parts[1].replace("-", "+").replace("_", "/")
    padding = (-len(payload)) % 4
    payload += "=" * padding
    try:
        decoded = json.loads(base64.b64decode(payload).decode("utf-8"))
    except Exception:
        return None
    for key in ("expireAt", "exp"):
        raw = decoded.get(key)
        if raw is None:
            continue
        try:
            ts = int(raw)
        except (TypeError, ValueError):
            continue
        if ts > 0:
            return datetime.fromtimestamp(ts, tz=CHINA_TIME)
    return None


def is_cookie_expired(cookie: str, now: datetime | None = None) -> bool:
    expiry = parse_cookie_expiry(cookie)
    if expiry is None:
        return False
    current = now or datetime.now(CHINA_TIME)
    return expiry <= current


def _collect_set_cookies(headers_list: list[str], bag: dict[str, str]) -> None:
    for header in headers_list:
        first = (header or "").split(";", 1)[0].strip()
        if "=" not in first:
            continue
        name, value = first.split("=", 1)
        name, value = name.strip(), value.strip()
        if name and value and value.lower() != "deleted":
            bag[name] = value


class _NoRedirectHandler(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        return None


def exchange_code_for_cookie(code_or_url: str, timeout: float = 12.0) -> str:
    """用微信 OAuth 授权链接里的 32 位 code 向 TraceInt 换取 Cookie。"""
    code = extract_code(code_or_url)
    url = COOKIE_AUTH_URL_TEMPLATE.format(
        return_url=urllib.parse.quote(COOKIE_RETURN_URL, safe=""),
        code=urllib.parse.quote(code, safe=""),
    )
    headers = {
        "User-Agent": DESKTOP_USER_AGENT,
        "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language": "zh-CN,zh;q=0.9,en;q=0.8",
    }
    collected: dict[str, str] = {}
    current_url = url
    last_status = 0

    opener = urllib.request.build_opener(_NoRedirectHandler())
    for _ in range(4):
        req = urllib.request.Request(current_url, headers=headers, method="GET")
        try:
            with opener.open(req, timeout=timeout) as resp:
                last_status = resp.status
                _collect_set_cookies(resp.headers.get_all("Set-Cookie") or [], collected)
                location = resp.headers.get("Location")
        except urllib.error.HTTPError as err:
            last_status = err.code
            _collect_set_cookies(err.headers.get_all("Set-Cookie") or [], collected)
            location = err.headers.get("Location")
            if err.code not in (301, 302, 303, 307, 308):
                break
        except urllib.error.URLError as err:
            raise TraceIntError(f"换取 Cookie 时网络异常：{err.reason}") from err

        if "Authorization" in collected and len(collected) >= 2:
            break
        if not location:
            break
        next_url = urllib.parse.urljoin(current_url, location)
        # 仅在同主机或 traceint 域名内继续追踪，避免丢失已收集 Cookie。
        parsed = urllib.parse.urlsplit(next_url)
        if not parsed.hostname or not parsed.hostname.endswith("traceint.com"):
            break
        current_url = next_url
        if collected:
            headers["Cookie"] = "; ".join(f"{k}={v}" for k, v in collected.items())

    if "Register" in collected and "Authorization" not in collected:
        raise AuthError(
            "换取 Cookie 时服务端返回了 Register 而非 Authorization："
            "这说明你的微信号尚未在「我去图书馆」官方公众号（appid=wx2996d437cd442527）下完成学校/学号绑定，"
            "或你平时是从学校自有公众号进入选座的。"
            "请先在「我去图书馆」公众号绑定学校后重新获取授权链接，或直接粘贴含 Authorization=eyJ... 的有效 Cookie。"
        )
    if "Authorization" not in collected and "wechatSESS_ID" not in collected:
        raise AuthError(
            f"换取 Cookie 失败（HTTP {last_status or '未知'}）：返回中缺少 Authorization 身份信息，"
            "可能是授权 code 已过期或已被使用，请重新在微信扫码并复制新链接。"
        )
    ordered_keys = sorted(collected.keys(), key=lambda k: (0 if k == "Authorization" else 1, k))
    return "; ".join(f"{k}={collected[k]}" for k in ordered_keys)


class SessionStore:
    """使用 Windows DPAPI 加密持久化会话 Cookie。"""

    def __init__(self, path: Path = SESSION_FILE):
        self.path = path

    def save(self, cookie: str, source: str = "oauth_link") -> SavedSession:
        cleaned = normalize_cookie(cookie)
        if win32crypt is None:
            raise RuntimeError("当前环境不支持 Windows DPAPI 加密，无法安全保存 Cookie。")
        encrypted = win32crypt.CryptProtectData(
            cleaned.encode("utf-8"),
            "微信选座助手会话",
            None,
            None,
            None,
            DPAPI_NO_UI,
        )
        protected = base64.b64encode(encrypted).decode("ascii")
        saved_at = datetime.now(CHINA_TIME).strftime("%Y-%m-%d %H:%M:%S")
        payload = json.dumps(
            {
                "protected_cookie": protected,
                "source": source,
                "saved_at": saved_at,
            },
            ensure_ascii=False,
        )
        self.path.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.NamedTemporaryFile(
            mode="w", encoding="utf-8", dir=self.path.parent, delete=False
        ) as handle:
            tmp = Path(handle.name)
            handle.write(payload)
        try:
            tmp.replace(self.path)
        finally:
            tmp.unlink(missing_ok=True)
        return SavedSession(cleaned, source, saved_at, parse_cookie_expiry(cleaned))

    def load(self) -> SavedSession | None:
        if not self.path.exists():
            return None
        try:
            data = json.loads(self.path.read_text(encoding="utf-8"))
            protected = str(data.get("protected_cookie", ""))
            if not protected or win32crypt is None:
                return None
            _, raw = win32crypt.CryptUnprotectData(
                base64.b64decode(protected, validate=True),
                None,
                None,
                None,
                DPAPI_NO_UI,
            )
            cookie = raw.decode("utf-8")
        except Exception:
            return None
        return SavedSession(
            cookie=cookie,
            source=str(data.get("source", "")),
            saved_at=str(data.get("saved_at", "")),
            expires_at=parse_cookie_expiry(cookie),
        )

    def clear(self) -> None:
        try:
            self.path.unlink(missing_ok=True)
        except OSError:
            pass


def _read_int(obj: dict[str, Any], key: str, default: int = 0) -> int:
    val = obj.get(key)
    if val is None:
        return default
    try:
        return int(val)
    except (TypeError, ValueError):
        return default


def _read_opt_int(obj: dict[str, Any], key: str) -> int | None:
    val = obj.get(key)
    if val is None or val == "":
        return None
    try:
        return int(val)
    except (TypeError, ValueError):
        return None


def _read_bool(val: Any) -> bool | None:
    if isinstance(val, bool):
        return val
    if isinstance(val, int):
        return val != 0
    if isinstance(val, str):
        low = val.strip().lower()
        if low in ("true", "1"):
            return True
        if low in ("false", "0"):
            return False
    return None


def _find_error_info(node: Any) -> tuple[str, int | None] | None:
    if isinstance(node, dict):
        msg = node.get("message") if isinstance(node.get("message"), str) else node.get("msg")
        if isinstance(msg, str) and msg.strip():
            code = _read_opt_int(node, "code")
            return msg.strip(), code
        for value in node.values():
            found = _find_error_info(value)
            if found is not None:
                return found
    elif isinstance(node, list):
        for item in node:
            found = _find_error_info(item)
            if found is not None:
                return found
    return None


def raise_for_graphql_error(payload: dict[str, Any], for_reserve: bool = False) -> None:
    """解析 TraceInt GraphQL 响应中的错误并按严重级别分类抛出异常。"""
    errors = payload.get("errors")
    data = payload.get("data")
    if isinstance(errors, list) and errors:
        first = _find_error_info(errors[0])
        if first is not None:
            msg, code = first
            low = msg.lower().strip()
            if (code == 40001 and low in ("access denied!", "access denied")) or (
                isinstance(data, dict) and data.get("userAuth") is None and code == 40001
            ):
                raise AuthError(f"会话已失效（{msg}，code={code}）", code=code)
            _classify_and_raise(msg, code, for_reserve=for_reserve)

    found = _find_error_info(payload)
    if found is not None:
        msg, code = found
        _classify_and_raise(msg, code, for_reserve=for_reserve)


def _classify_and_raise(msg: str, code: int | None, for_reserve: bool = False) -> None:
    low = msg.lower()
    if low in ("access denied!", "access denied") or code == 40001:
        raise AuthError(f"登录态无效或已过期：{msg}", code=code)
    if STOP_NOTICE_RE.search(msg):
        raise StopRequiredError(f"服务端提示「{msg}」，已自动停止。", code=code)
    if RETRY_REQUESTED_RE.search(msg):
        raise RetryLaterError(f"服务端提示「{msg}」", code=code)
    if for_reserve and SEAT_TAKEN_RE.search(msg):
        raise SeatTakenError(msg, code=code)
    if any(keyword in low for keyword in AUTH_ERROR_KEYWORDS):
        raise AuthError(f"会话认证失败：{msg}", code=code)
    raise TraceIntError(f"GraphQL 错误(code={code})：{msg}", code=code)


def map_libraries(payload: dict[str, Any]) -> list[LibrarySummary]:
    raise_for_graphql_error(payload)
    libs = (
        payload.get("data", {})
        .get("userAuth", {})
        .get("reserve", {})
        .get("libs")
        or []
    )
    results: list[LibrarySummary] = []
    for item in libs:
        if not isinstance(item, dict):
            continue
        floor = str(item.get("lib_floor") or "")
        if floor == "0":
            continue
        rt = item.get("lib_rt") if isinstance(item.get("lib_rt"), dict) else {}
        results.append(
            LibrarySummary(
                lib_id=_read_int(item, "lib_id"),
                name=str(item.get("lib_name") or "未知场馆"),
                floor=floor,
                is_open=bool(_read_bool(item.get("is_open"))),
                seats_total=_read_int(rt, "seats_total"),
                seats_used=_read_int(rt, "seats_used"),
                seats_booking=_read_int(rt, "seats_booking"),
                seats_has=_read_opt_int(rt, "seats_has"),
                open_time_str=str(rt.get("open_time_str") or ""),
                close_time_str=str(rt.get("close_time_str") or ""),
            )
        )
    return results


def map_library_layout(payload: dict[str, Any]) -> LibraryLayout:
    raise_for_graphql_error(payload)
    libs = (
        payload.get("data", {})
        .get("userAuth", {})
        .get("reserve", {})
        .get("libs")
        or []
    )
    if not libs:
        raise TraceIntError("接口未返回目标场馆布局信息。")
    lib = libs[0]
    layout = lib.get("lib_layout") or {}
    seats: list[SeatInfo] = []
    facilities: list[FacilityInfo] = []
    for item in layout.get("seats") or []:
        if not isinstance(item, dict):
            continue
        x = _read_opt_int(item, "x")
        y = _read_opt_int(item, "y")
        if x is None or y is None:
            continue
        item_type = _read_opt_int(item, "type")
        if item_type is None:
            item_type = 1
        key = str(item.get("key") or "").strip()
        name = str(item.get("name") or "").strip()
        seat_status = _read_opt_int(item, "seat_status")
        occupied = _read_bool(item.get("status"))
        if item_type != 1:
            facilities.append(FacilityInfo(item_type=item_type, x=x, y=y, name=name))
            continue
        if not key or occupied is None:
            continue
        seats.append(
            SeatInfo(
                key=key,
                name=name or key,
                x=x,
                y=y,
                is_occupied=occupied,
                seat_status=seat_status,
            )
        )

    def _sort_key(seat: SeatInfo) -> tuple[int, int | str]:
        return (0, int(seat.name)) if seat.name.isdigit() else (1, seat.name)

    seats.sort(key=_sort_key)
    return LibraryLayout(
        lib_id=_read_int(lib, "lib_id"),
        name=str(lib.get("lib_name") or "未知场馆"),
        floor=str(lib.get("lib_floor") or ""),
        is_open=bool(_read_bool(lib.get("is_open"))),
        seats_total=_read_int(layout, "seats_total"),
        seats_booking=_read_int(layout, "seats_booking"),
        seats_used=_read_int(layout, "seats_used"),
        seats=tuple(seats),
        facilities=tuple(facilities),
        max_x=_read_opt_int(layout, "max_x"),
        max_y=_read_opt_int(layout, "max_y"),
    )


def map_index(payload: dict[str, Any]) -> tuple[ReservationInfo | None, UserProfile]:
    raise_for_graphql_error(payload)
    user_auth = payload.get("data", {}).get("userAuth") or {}
    user_raw = user_auth.get("currentUser") or {}
    deny = user_raw.get("user_deny") if isinstance(user_raw.get("user_deny"), dict) else {}
    profile = UserProfile(
        user_id=str(user_raw.get("user_id") or ""),
        nick=str(user_raw.get("user_nick") or ""),
        school=str(user_raw.get("user_sch") or ""),
        student_name=str(user_raw.get("user_student_name") or ""),
        deny_deadline=str(deny.get("deny_deadline") or ""),
    )
    reserve_wrap = user_auth.get("reserve") or {}
    res = reserve_wrap.get("reserve")
    if not isinstance(res, dict):
        return None, profile
    info = ReservationInfo(
        token=str(reserve_wrap.get("getSToken") or res.get("token") or ""),
        lib_id=_read_int(res, "lib_id"),
        lib_name=str(res.get("lib_name") or ""),
        lib_floor=str(res.get("lib_floor") or ""),
        seat_key=str(res.get("seat_key") or ""),
        seat_name=str(res.get("seat_name") or ""),
        exp_date=_read_opt_int(res, "exp_date"),
        exp_date_str=str(res.get("exp_date_str") or ""),
        status=res.get("status"),
    )
    return info, profile


def map_reserve_result(payload: dict[str, Any]) -> bool:
    raise_for_graphql_error(payload, for_reserve=True)
    raw = (
        payload.get("data", {})
        .get("userAuth", {})
        .get("reserve", {})
        .get("reserueSeat")
    )
    parsed = _read_bool(raw)
    if parsed is None:
        raise TraceIntError(f"reserueSeat 返回值无法解析：{raw!r}")
    return parsed


class TraceIntClient:
    """保持长连接的 TraceInt GraphQL HTTP 客户端。"""

    def __init__(
        self,
        cookie: str,
        timeout: float = 10.0,
        max_retries: int = 2,
        endpoint: str = GRAPHQL_URL,
    ):
        self.cookie = normalize_cookie(cookie)
        self.timeout = timeout
        self.max_retries = max_retries
        self.endpoint = endpoint
        self._session = requests.Session() if requests is not None else None

    def close(self) -> None:
        if self._session is not None:
            self._session.close()

    def _headers(self) -> dict[str, str]:
        return {
            "Content-Type": "application/json",
            "Cookie": self.cookie,
            "Connection": "keep-alive",
            "Origin": DEFAULT_ORIGIN,
            "Referer": DEFAULT_REFERER,
            "User-Agent": DESKTOP_USER_AGENT,
            "App-Version": APP_VERSION,
            "app-version": APP_VERSION,
            "Accept": "*/*",
            "Accept-Encoding": "gzip, deflate",
            "Accept-Language": "zh-CN,zh;q=0.9,en-US;q=0.8,en;q=0.7",
            "Sec-Fetch-Site": "same-site",
            "Sec-Fetch-Mode": "cors",
            "Sec-Fetch-Dest": "empty",
        }

    def _post_graphql(self, operation: str, query: str, variables: dict[str, Any] | None = None) -> dict[str, Any]:
        if is_cookie_expired(self.cookie):
            expiry = parse_cookie_expiry(self.cookie)
            when = expiry.strftime("%Y-%m-%d %H:%M:%S") if expiry else "未知"
            raise AuthError(f"Cookie 已过期（到期时间：{when}），请重新获取授权链接。")

        body: dict[str, Any] = {"operationName": operation, "query": query}
        if variables is not None:
            body["variables"] = variables
        raw_bytes = json.dumps(body, ensure_ascii=False, separators=(",", ":")).encode("utf-8")

        last_err: Exception | None = None
        for attempt in range(self.max_retries + 1):
            try:
                text = self._send_once(raw_bytes)
                return json.loads(text)
            except (AuthError, StopRequiredError, SeatTakenError):
                raise
            except RetryLaterError as err:
                last_err = err
            except json.JSONDecodeError as err:
                last_err = TraceIntError(f"接口返回的不是有效 JSON：{err}")
            except Exception as err:
                last_err = err

            if attempt < self.max_retries:
                time.sleep(0.25 * (attempt + 1))

        if isinstance(last_err, TraceIntError):
            raise last_err
        raise RetryLaterError(f"请求 {operation} 失败：{last_err}")

    def _send_once(self, raw_bytes: bytes) -> str:
        headers = self._headers()
        if self._session is not None:
            try:
                resp = self._session.post(
                    self.endpoint,
                    data=raw_bytes,
                    headers=headers,
                    timeout=self.timeout,
                )
            except requests.RequestException as err:
                raise RetryLaterError(f"网络请求异常：{err}") from err
            if resp.status_code in (401, 403):
                raise AuthError(f"服务器拒绝访问（HTTP {resp.status_code}）", code=resp.status_code)
            if resp.status_code == 429 or resp.status_code >= 500:
                raise RetryLaterError(f"服务端暂时不可用（HTTP {resp.status_code}）", code=resp.status_code)
            if resp.status_code >= 400:
                raise TraceIntError(f"HTTP 请求失败（HTTP {resp.status_code}）", code=resp.status_code)
            resp.encoding = resp.encoding or "utf-8"
            return resp.text

        req = urllib.request.Request(self.endpoint, data=raw_bytes, headers=headers, method="POST")
        try:
            with urllib.request.urlopen(req, timeout=self.timeout) as resp:
                data = resp.read()
                encoding = (resp.headers.get("Content-Encoding") or "").lower()
                if encoding == "gzip":
                    data = gzip.decompress(data)
                elif encoding == "deflate":
                    data = zlib.decompress(data)
                return data.decode("utf-8", errors="replace")
        except urllib.error.HTTPError as err:
            if err.code in (401, 403):
                raise AuthError(f"服务器拒绝访问（HTTP {err.code}）", code=err.code) from err
            if err.code == 429 or err.code >= 500:
                raise RetryLaterError(f"服务端暂时不可用（HTTP {err.code}）", code=err.code) from err
            raise TraceIntError(f"HTTP 请求失败（HTTP {err.code}）", code=err.code) from err
        except urllib.error.URLError as err:
            raise RetryLaterError(f"网络请求异常：{err.reason}") from err

    def get_libraries(self) -> list[LibrarySummary]:
        return map_libraries(self._post_graphql("list", QUERY_LIBRARIES))

    def get_library_layout(self, lib_id: int) -> LibraryLayout:
        return map_library_layout(
            self._post_graphql("libLayout", QUERY_LIBRARY_LAYOUT, {"libId": int(lib_id)})
        )

    def get_index(self) -> tuple[ReservationInfo | None, UserProfile]:
        return map_index(self._post_graphql("index", QUERY_INDEX))

    def get_reservation_info(self) -> ReservationInfo | None:
        info, _ = self.get_index()
        return info

    def reserve_seat(self, lib_id: int, seat_key: str) -> bool:
        return map_reserve_result(
            self._post_graphql(
                "reserueSeat",
                MUTATION_RESERVE_SEAT,
                {
                    "seatKey": str(seat_key),
                    "libId": int(lib_id),
                    "captchaCode": "",
                    "captcha": "",
                },
            )
        )
