"""识别自习室列表里可见的房间和对应余位。"""

import re
from dataclasses import dataclass


ROOM = re.compile(r"(.{1,36}?(?:自习室|自习区|阅览室))(?:[一二三四五六七八九十0-9]+楼)?(?:位置紧张)?")
COUNT = re.compile(r"([0-9]{1,4})可选")
NUMBER = re.compile(r"[0-9]{1,4}")
DECORATION = re.compile(r"[\s/()（）:：]+")


@dataclass(frozen=True)
class Room:
    name: str
    bounds: object
    vacancies: int


def normalize(label):
    return DECORATION.sub("", label)


def visible_rooms(text_elements, nav_y):
    elements = [(normalize(name), box) for name, box in text_elements if box.bottom <= nav_y]
    titles = [(match.group(1), box) for name, box in elements if (match := ROOM.fullmatch(name))]
    titles.sort(key=lambda pair: pair[1].center[1])
    statuses = []
    for label, box in elements:
        if label in ("关闭", "已满"):
            statuses.append((-1 if label == "关闭" else 0, box))
        elif match := COUNT.fullmatch(label):
            statuses.append((int(match.group(1)), box))
        elif label == "可选":
            height = box.bottom - box.top
            numbers = [(b.right, int(text)) for text, b in elements
                       if NUMBER.fullmatch(text) and 0 <= box.left - b.right <= max(28, height * 3)
                       and abs(b.center[1] - box.center[1]) <= max(10, height)]
            if numbers:
                statuses.append((max(numbers)[1], box))
    rooms = {}
    for name, title in titles:
        x, y = title.center
        radius = max(14, (title.bottom - title.top) * 2)
        related = [(abs(status.center[1] - y), vacancies) for vacancies, status in statuses
                   if status.center[0] > x and abs(status.center[1] - y) <= radius
                   and all(abs(status.center[1] - y) <= abs(status.center[1] - t.center[1])
                           for other, t in titles if other != name)]
        if related:
            rooms.setdefault(name, Room(name, title, min(related)[1]))
    return list(rooms.values())
