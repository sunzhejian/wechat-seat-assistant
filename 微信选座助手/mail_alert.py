"""发送预约成功提醒。QQ 授权码由 Windows DPAPI 按当前账户加密。"""

import base64
import json
import os
import re
import smtplib
import ssl
import tempfile
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from email.message import EmailMessage
from pathlib import Path

import win32crypt


SETTINGS_FILE = Path(os.getenv("LOCALAPPDATA") or Path.home()) / "WechatSeatAssistant" / "mail.json"
QQ_ADDRESS = re.compile(r"[A-Za-z0-9_.-]+@(?:qq|foxmail)\.com", re.IGNORECASE)
DPAPI_NO_UI = 1
CHINA_TIME = timezone(timedelta(hours=8))


@dataclass(frozen=True)
class MailConfig:
    address: str = ""
    protected_code: str = ""
    enabled: bool = False

    @classmethod
    def load(cls):
        try:
            data = json.loads(SETTINGS_FILE.read_text(encoding="utf-8"))
            return cls(str(data.get("address", "")), str(data.get("protected_code", "")),
                       data.get("enabled") is True)
        except (OSError, AttributeError, ValueError):
            return cls()

    def save(self):
        SETTINGS_FILE.parent.mkdir(parents=True, exist_ok=True)
        payload = json.dumps({
            "address": self.address,
            "protected_code": self.protected_code,
            "enabled": self.enabled,
        })
        with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", dir=SETTINGS_FILE.parent, delete=False) as file:
            temporary = Path(file.name)
            file.write(payload)
        try:
            temporary.replace(SETTINGS_FILE)
        finally:
            temporary.unlink(missing_ok=True)

    @classmethod
    def edited(cls, address, code, enabled, previous):
        address, code = address.strip(), "".join(code.split())
        if address and not QQ_ADDRESS.fullmatch(address):
            raise ValueError("请填写正确的 QQ 邮箱地址。")
        if code:
            if not address:
                raise ValueError("请先填写 QQ 邮箱地址。")
            encrypted = win32crypt.CryptProtectData(code.encode("utf-8"), "微信选座助手", None, None, None, DPAPI_NO_UI)
            protected = base64.b64encode(encrypted).decode("ascii")
        else:
            protected = previous.protected_code if address.casefold() == previous.address.casefold() else ""
        if enabled and not (address and protected):
            raise ValueError("启用提醒前，请填写 QQ 邮箱和 SMTP 授权码。")
        return cls(address, protected, enabled)

    def authorize(self):
        if not QQ_ADDRESS.fullmatch(self.address) or not self.protected_code:
            raise ValueError("请先在邮箱设置中保存 QQ 邮箱和 SMTP 授权码。")
        try:
            _, code = win32crypt.CryptUnprotectData(base64.b64decode(self.protected_code, validate=True),
                                                    None, None, None, DPAPI_NO_UI)
            return code.decode("utf-8")
        except Exception:
            raise ValueError("无法解密旧授权码，请在当前 Windows 账户下重新保存。") from None


def success_message(room, seat, deadline="", floor=""):
    timestamp = datetime.now(CHINA_TIME).strftime("%Y-%m-%d %H:%M:%S")
    place = room or "请查看微信选座页"
    if floor and floor not in place:
        place_detail = f"{place}（{floor}）"
    else:
        place_detail = place
    lines = [
        "预约成功。",
        "",
        f"自习室：{place_detail}",
        f"座号：{seat} 号",
    ]
    if deadline:
        lines.append(f"签到截止：{deadline}")
    lines.append(f"提醒时间：{timestamp}（北京时间）")
    lines.append("")
    lines.append("请以微信选座页展示的签到截止时间为准，按时到馆签到。")
    return (
        f"图书馆座位预约成功 · {place} {seat} 号",
        "\n".join(lines),
    )


def alert_message(title, detail):
    timestamp = datetime.now(CHINA_TIME).strftime("%Y-%m-%d %H:%M:%S")
    return (
        f"图书馆选座助手提醒 · {title}",
        f"{title}\n\n详情：{detail}\n时间：{timestamp}（北京时间）",
    )


def send_mail(config, subject, body):
    code = config.authorize()
    message = EmailMessage()
    message["From"] = config.address
    message["To"] = config.address
    message["Subject"] = subject
    message.set_content(body)
    try:
        with smtplib.SMTP_SSL("smtp.qq.com", 465, timeout=12, context=ssl.create_default_context()) as server:
            server.login(config.address, code)
            server.send_message(message)
    except smtplib.SMTPAuthenticationError:
        raise ValueError("QQ 邮箱拒绝认证，请检查 SMTP 服务和授权码。") from None
    except (OSError, smtplib.SMTPException):
        raise ValueError("邮件发送失败，请检查网络或 QQ 邮箱发送状态。") from None
