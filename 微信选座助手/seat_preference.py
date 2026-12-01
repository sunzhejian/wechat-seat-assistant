"""按座位图的相对位置排序。坐标使用图上北、右东。"""

from dataclasses import dataclass
from math import hypot
from statistics import median


SIDES = ("north", "east", "south", "west")
DOOR_LABELS = {
    "north": ("北门（图上）", ("无门", "有门，位置未知", "靠左", "居中", "靠右")),
    "east": ("东门（图右）", ("无门", "有门，位置未知", "靠上", "居中", "靠下")),
    "south": ("南门（图下）", ("无门", "有门，位置未知", "靠左", "居中", "靠右")),
    "west": ("西门（图左）", ("无门", "有门，位置未知", "靠上", "居中", "靠下")),
}


@dataclass(frozen=True)
class Position:
    seat: str
    x: float
    y: float
    width: float
    height: float


def _aisle_depth(layout, horizontal):
    """只对几何上可见的内部宽间隙计分，不把图边猜成过道。"""
    def axis(seat):
        return seat.x if horizontal else seat.y

    def cross(seat):
        return seat.y if horizontal else seat.x

    tolerance = max(1, median(seat.height if horizontal else seat.width for seat in layout) * .65)
    lines = []
    for seat in sorted(layout, key=cross):
        if not lines or cross(seat) - cross(lines[-1][0]) > tolerance:
            lines.append([])
        lines[-1].append(seat)
    for line in lines:
        line.sort(key=axis)

    gaps = sorted(axis(b) - axis(a) for line in lines for a, b in zip(line, line[1:])
                  if axis(b) - axis(a) > tolerance)
    if len(gaps) < 3:
        return {}
    pitch = gaps[(len(gaps) - 1) * 2 // 5]
    depths = {}
    for line in lines:
        aisle_edges = [i for i in range(len(line) - 1) if axis(line[i+1]) - axis(line[i]) > 1.7 * pitch]
        if not aisle_edges:
            continue
        for i, seat in enumerate(line):
            depth = min(min(abs(i - edge), abs(i - edge - 1)) for edge in aisle_edges)
            depths[seat.seat] = min(2, depth) / 2
    return depths


def rank_seats(layout, candidates, doors, preferred=True, features=None):
    """三个以上空位时才排序，保留原始遍历顺序作为并列回退。"""
    if not preferred or len(candidates) < 3:
        return list(candidates)
    geometry = {p.seat: p for p in layout}
    if not geometry or any(seat not in geometry for seat in candidates):
        return list(candidates)
    layout = list(geometry.values())
    min_x, max_x = min(p.x for p in layout), max(p.x for p in layout)
    min_y, max_y = min(p.y for p in layout), max(p.y for p in layout)
    auto_entrances = features.entrances if features else ()
    auto_sides = {
        ("east" if door.fixed > (min_x + max_x) / 2 else "west") if door.vertical
        else ("south" if door.fixed > (min_y + max_y) / 2 else "north")
        for door in auto_entrances
    }
    side_doors = [(side, slot) for side, slot in doors.items()
                  if side in SIDES and side not in auto_sides and 1 <= slot <= 4]
    real_aisles = features.aisles if features else ()
    row_depth = {} if features else _aisle_depth(layout, True)
    col_depth = {} if features else _aisle_depth(layout, False)
    span_x, span_y = max(max_x - min_x, 1), max(max_y - min_y, 1)

    def score(seat):
        p = geometry[seat]
        x = (p.x - min_x) / (max_x - min_x) if max_x > min_x else .5
        y = (p.y - min_y) / (max_y - min_y) if max_y > min_y else .5
        aisle = 1.3 * row_depth.get(seat, 0) + .65 * col_depth.get(seat, 0)
        if real_aisles:
            nearest = min(hypot(*lane.offsets(p.x, p.y)) for lane in real_aisles)
            aisle = 1.95 * min(1, nearest / (2 * features.pitch))
        if not side_doors and not auto_entrances:
            return aisle + .8 * min(x, 1 - x, y, 1 - y)
        distance = {"north": y, "east": 1 - x, "south": 1 - y, "west": x}
        door_distances = [distance[side] for side, _ in side_doors]
        straight_passage = 0.
        for lane in auto_entrances:
            cross, along = lane.offsets(p.x, p.y)
            perpendicular, parallel = (span_x, span_y) if lane.vertical else (span_y, span_x)
            door_distances.append(min(1, hypot(cross / perpendicular, along / parallel)))
            straight_passage = max(straight_passage, 1 - along / (2.5 * features.pitch))
        for side, slot in side_doors:
            if slot == 1:
                continue
            offset = y if side in ("east", "west") else x
            door_position = (.15, .5, .85)[slot - 2]
            straight_passage = max(straight_passage, 1 - abs(offset - door_position) / .18)
        return aisle + 4 * min(door_distances) + 2 * sum(door_distances) / len(door_distances) - 3 * straight_passage

    return sorted(candidates, key=score, reverse=True)
