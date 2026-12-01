"""从当前画面识别入口和通道。全部坐标与座号控件使用同一坐标系。"""

from bisect import bisect_left
from dataclasses import dataclass
from statistics import median

import numpy as np


@dataclass(frozen=True)
class Lane:
    vertical: bool
    fixed: float
    start: float
    end: float
    half: float = 0

    def offsets(self, x, y):
        cross, along = (x, y) if self.vertical else (y, x)
        return max(0, abs(cross - self.fixed) - self.half), max(self.start - along, along - self.end, 0)


@dataclass(frozen=True)
class MapFeatures:
    pitch: float
    entrances: tuple
    aisles: tuple


def _bands(layout):
    rows = []
    tolerance = max(1, .65 * median(p.height for p in layout))
    for item in sorted(layout, key=lambda p: p.y):
        if not rows or item.y - rows[-1][0].y > tolerance:
            rows.append([])
        rows[-1].append(item)
    for row in rows:
        row.sort(key=lambda p: p.x)
    return rows


class _Blue:
    def __init__(self, rgb, left, top):
        self.left, self.top = left, top
        r, g, b = rgb.astype(np.int16).transpose(2, 0, 1)
        self.mask = (g - r > 26) & (b - r > 53) & (b - g > 10) & (g > 132) & (r > 62)
        self.height, self.width = self.mask.shape
        self.sum = np.zeros((self.height + 1, self.width + 1), dtype=np.int32)
        self.sum[1:, 1:] = self.mask.cumsum(0, dtype=np.int32).cumsum(1, dtype=np.int32)

    def count(self, x, y, half_x, half_y):
        left = max(0, round(x - self.left - half_x))
        right = min(self.width, round(x - self.left + half_x))
        top = max(0, round(y - self.top - half_y))
        bottom = min(self.height, round(y - self.top + half_y))
        if left >= right or top >= bottom:
            return 0
        a = self.sum
        return int(a[bottom, right] - a[top, right] - a[bottom, left] + a[top, left])

    def door_centers(self, pitch):
        points = []
        for y, row in enumerate(self.mask):
            edges = np.flatnonzero(np.diff(row, prepend=False, append=False))
            for left, right in zip(edges[::2], edges[1::2]):
                if not .12 * pitch <= right - left <= .58 * pitch:
                    continue
                col = (left + right) // 2
                if y and self.mask[y - 1, col]:
                    continue
                column = self.mask[y:min(self.height, y + round(.85 * pitch) + 1), col]
                end = np.flatnonzero(~column)
                height = int(end[0]) if len(end) else len(column)
                if not .48 * pitch <= height <= .78 * pitch:
                    continue
                middle = self.mask[y + height // 2]
                left, right = col, col + 1
                while left > 0 and middle[left - 1]:
                    left -= 1
                while right < self.width and middle[right]:
                    right += 1
                width = int(right - left)
                if not .26 * pitch <= width <= .52 * pitch or not .47 <= width / height <= .77:
                    continue
                area = int(self.mask[y:y + height, left:right].sum())
                if area < .88 * width * height:
                    continue
                cx, cy = self.left + (left + right) / 2, self.top + y + height / 2
                # 书架可能含一块细蓝条。真实入口的图标格里只有一块实心矩形。
                if self.count(cx, cy, .43 * pitch, .44 * pitch) - area > max(3, .17 * area):
                    continue
                points.append((cx, cy))
        return points


def _join_marks(points, pitch, gap, horizontal):
    """把同一直线上相邻的入口格或过道采样合成一段。"""
    axes = [(y, x) if horizontal else (x, y) for x, y in points]
    groups = []
    for fixed, along in sorted(axes):
        if not groups or fixed - groups[-1][0][0] > .48 * pitch:
            groups.append([])
        groups[-1].append((fixed, along))
    for group in groups:
        along = sorted(group, key=lambda p: p[1])
        start = 0
        for i in range(1, len(along) + 1):
            if i == len(along) or along[i][1] - along[i - 1][1] > gap * pitch:
                fixed = median(mark[0] for mark in along[start:i])
                yield Lane(not horizontal, fixed, along[start][1], along[i - 1][1]), i - start
                start = i


def _doorways(points, pitch, extents):
    min_x, max_x, min_y, max_y = extents
    entries, used = [], set()
    for horizontal in (False, True):
        left = [p for i, p in enumerate(points) if i not in used]
        for lane, count in _join_marks(left, pitch, 1.65, horizontal):
            if count < 2:
                continue
            entries.append(lane)
            for i, (x, y) in enumerate(points):
                cross, along = (x, y) if lane.vertical else (y, x)
                if abs(cross - lane.fixed) <= .5 * pitch and lane.start <= along <= lane.end:
                    used.add(i)
    for i, (x, y) in enumerate(points):
        if i in used:
            continue
        vertical = min(abs(x - min_x), abs(x - max_x)) <= min(abs(y - min_y), abs(y - max_y))
        entries.append(Lane(True, x, y, y) if vertical else Lane(False, y, x, x))
    return tuple(entries)


def analyze_map(rgb, origin, layout):
    if len(layout) < 6:
        return None
    rows = _bands(layout)
    gaps = sorted(b.x - a.x for row in rows for a, b in zip(row, row[1:]) if b.x - a.x > 4)
    if len(gaps) < 5 or (pitch := gaps[(len(gaps) - 1) * 2 // 5]) < 9:
        return None
    min_x, max_x = min(p.x for p in layout), max(p.x for p in layout)
    min_y, max_y = min(p.y for p in layout), max(p.y for p in layout)
    ox, oy = origin
    left, top = max(0, int(min_x - 12 * pitch - ox)), max(0, int(min_y - 6 * pitch - oy))
    right = min(rgb.shape[1], int(max_x + 12 * pitch - ox) + 1)
    bottom = min(rgb.shape[0], int(max_y + 6 * pitch - oy) + 1)
    if right <= left or bottom <= top:
        return None
    blue = _Blue(rgb[top:bottom, left:right], ox + left, oy + top)
    if not blue.mask.any():
        return None
    doors = _doorways(blue.door_centers(pitch), pitch, (min_x, max_x, min_y, max_y))
    passages = []
    vertical = []
    for row in rows:
        for a, b in zip(row, row[1:]):
            if b.x - a.x <= 1.7 * pitch:
                continue
            center, y = (a.x + b.x) / 2, (a.y + b.y) / 2
            if blue.count(center, y, .34 * pitch, .36 * pitch) <= .018 * pitch * pitch:
                vertical.append((center, y))
    for lane, count in _join_marks(vertical, pitch, 3.25, False):
        if count >= 2:
            passages.append(Lane(True, lane.fixed, lane.start - .45 * pitch, lane.end + .45 * pitch, .45 * pitch))

    for upper, lower in zip(rows, rows[1:]):
        y0, y1 = median(p.y for p in upper), median(p.y for p in lower)
        if not 1.45 * pitch <= y1 - y0 <= 4 * pitch:
            continue
        y = (y0 + y1) / 2
        lower_x = [p.x for p in lower]
        clear = []
        for p in upper:
            index = bisect_left(lower_x, p.x)
            near = lower_x[max(0, index - 1):min(len(lower_x), index + 1)]
            if near and min(abs(x - p.x) for x in near) < .38 * pitch:
                if blue.count(p.x, y, .4 * pitch, .30 * pitch) <= .018 * pitch * pitch:
                    clear.append((p.x, y))
        for lane, count in _join_marks(clear, pitch, 1.65, True):
            if count >= 2:
                passages.append(Lane(False, lane.fixed, lane.start - .45 * pitch, lane.end + .45 * pitch,
                                     min(.75 * pitch, (y1 - y0 - pitch) / 2)))
    return MapFeatures(float(pitch), doors, tuple(passages))
