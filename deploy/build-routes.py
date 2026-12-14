"""Builds the simulator's bundled routes so that they follow the real roads.

Each route is asked of the public OSRM routing service (OpenStreetMap data), thinned so that it stays within
4 m of the road, and written to backend/simulator/src/main/resources/routes/<name>.geojson. Only the town
coordinates below are sent. Rebuild the simulator afterwards:

    python deploy/build-routes.py
    python deploy/build-routes.py --only harare-mutare --out some/other/folder
    mvn -f backend/pom.xml -pl simulator -am package

To add a corridor, add a line to ROUTES (and to Route.BUNDLED in the simulator), or write the file somewhere
else with --out and give it to the simulator with --route <file>.

The geometry is (c) OpenStreetMap contributors, under the Open Database Licence.
"""
import argparse
import json
import math
import os
import time
import urllib.request

SERVICE = "https://router.project-osrm.org/route/v1/driving/"
EARTH_RADIUS_M = 6_371_008.8
TOLERANCE_M = 4.0

HARARE, BULAWAYO = (31.0522, -17.8292), (28.5833, -20.1500)
# name: (towns on the way, for people), (points the road must pass, longitude first). The first and last point
# are the ends; a point in between is only needed where the fastest road is not the one that is wanted.
ROUTES = {
    "harare-beitbridge": (["Harare", "Chivhu", "Masvingo", "Ngundu", "Rutenga", "Beitbridge"],
                          [HARARE, (30.0000, -22.2167)]),
    "harare-mutare": (["Harare", "Marondera", "Rusape", "Mutare"], [HARARE, (32.6709, -18.9707)]),
    "harare-chirundu": (["Harare", "Chinhoyi", "Karoi", "Makuti", "Chirundu"], [HARARE, (28.8500, -16.0333)]),
    # Through Kadoma and Kwekwe: left alone, the fastest road goes round by Chivhu and Mvuma.
    "harare-bulawayo": (["Harare", "Chegutu", "Kadoma", "Kwekwe", "Gweru", "Bulawayo"],
                        [HARARE, (29.9150, -18.3333), (29.8149, -18.9281), BULAWAYO]),
    "bulawayo-victoria-falls": (["Bulawayo", "Lupane", "Hwange", "Victoria Falls"], [BULAWAYO, (25.8572, -17.9243)]),
}


def distance(a, b):
    p1, p2 = math.radians(a[1]), math.radians(b[1])
    dp, dl = p2 - p1, math.radians(b[0] - a[0])
    h = math.sin(dp / 2) ** 2 + math.cos(p1) * math.cos(p2) * math.sin(dl / 2) ** 2
    return 2 * EARTH_RADIUS_M * math.asin(min(1, math.sqrt(h)))


def bearing(a, b):
    p1, p2 = math.radians(a[1]), math.radians(b[1])
    dl = math.radians(b[0] - a[0])
    y = math.sin(dl) * math.cos(p2)
    x = math.cos(p1) * math.sin(p2) - math.sin(p1) * math.cos(p2) * math.cos(dl)
    return (math.degrees(math.atan2(y, x)) + 360) % 360


def thin(points, tolerance):
    """Douglas-Peucker: keeps the points without which the line would stray more than the tolerance."""
    lat0 = math.radians(sum(p[1] for p in points) / len(points))
    xy = [(math.radians(p[0]) * math.cos(lat0) * EARTH_RADIUS_M, math.radians(p[1]) * EARTH_RADIUS_M)
          for p in points]
    keep = [False] * len(points)
    keep[0] = keep[-1] = True
    stack = [(0, len(points) - 1)]
    while stack:
        first, last = stack.pop()
        (ax, ay), (bx, by) = xy[first], xy[last]
        dx, dy = bx - ax, by - ay
        norm = dx * dx + dy * dy
        worst, index = 0.0, -1
        for i in range(first + 1, last):
            px, py = xy[i]
            t = 0.0 if norm == 0 else max(0.0, min(1.0, ((px - ax) * dx + (py - ay) * dy) / norm))
            d = math.hypot(px - (ax + t * dx), py - (ay + t * dy))
            if d > worst:
                worst, index = d, i
        if worst > tolerance:
            keep[index] = True
            stack.append((first, index))
            stack.append((index, last))
    return [p for p, kept in zip(points, keep) if kept]


def road(points):
    where = ";".join(f"{lon},{lat}" for lon, lat in points)
    url = f"{SERVICE}{where}?overview=full&geometries=geojson&steps=false&continue_straight=true"
    request = urllib.request.Request(url, headers={"User-Agent": "route-builder/1.0"})
    with urllib.request.urlopen(request, timeout=90) as response:
        answer = json.load(response)
    if answer.get("code") != "Ok":
        raise SystemExit(f"The routing service answered {answer.get('code')}: {answer.get('message', '')}")
    return [[float(c[0]), float(c[1])] for c in answer["routes"][0]["geometry"]["coordinates"]]


def build(name, towns, points):
    full = road(points)
    line = []
    for lon, lat in thin(full, TOLERANCE_M):
        point = [round(lon, 5), round(lat, 5)]
        if abs(point[0]) > 180 or abs(point[1]) > 90:
            raise SystemExit(f"{name}: coordinate out of range {point}")
        if not line or line[-1] != point:
            line.append(point)
    for i in range(1, len(line) - 1):
        turn = abs((bearing(line[i], line[i + 1]) - bearing(line[i - 1], line[i]) + 180) % 360 - 180)
        if turn > 150:
            raise SystemExit(f"{name}: the road doubles back at {line[i]}; move the point it must pass")
    properties = {
        "name": name,
        "via": towns,
        "note": "Follows the road. Geometry from OpenStreetMap through the OSRM routing service, "
                "thinned to within 4 m of the road.",
        "attribution": "(c) OpenStreetMap contributors, ODbL 1.0",
    }
    rows = ",\n".join(f"          [{lon}, {lat}]" for lon, lat in line)
    text = ('{\n  "type": "FeatureCollection",\n  "features": [\n    {\n      "type": "Feature",\n'
            f'      "properties": {json.dumps(properties)},\n'
            '      "geometry": {\n        "type": "LineString",\n        "coordinates": [\n'
            f'{rows}\n        ]\n      }}\n    }}\n  ]\n}}\n')
    json.loads(text)
    km = sum(distance(line[i - 1], line[i]) for i in range(1, len(line))) / 1000
    return text, f"{name}: {km:.0f} km, {len(full)} road points thinned to {len(line)}"


def main():
    here = os.path.dirname(os.path.abspath(__file__))
    default = os.path.join(here, "..", "backend", "simulator", "src", "main", "resources", "routes")
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--only", action="append", choices=sorted(ROUTES), help="build just this route; repeatable")
    parser.add_argument("--out", default=default, help="folder to write to (default: the simulator's routes)")
    options = parser.parse_args()
    os.makedirs(options.out, exist_ok=True)
    for index, name in enumerate(options.only or ROUTES):
        if index:
            time.sleep(2)  # the public service asks for no more than one request a second
        towns, points = ROUTES[name]
        text, summary = build(name, towns, points)
        with open(os.path.join(options.out, name + ".geojson"), "w", encoding="utf-8", newline="\n") as f:
            f.write(text)
        print(summary)


if __name__ == "__main__":
    main()
