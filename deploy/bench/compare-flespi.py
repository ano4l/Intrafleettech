#!/usr/bin/env python3
"""Bench validation (progress.md P5-2): compare what we stored for a tracker with what flespi decoded.

During the bench session the tracker's second server is set to Duplicate mode, pointing at a flespi channel, so the
same packets reach both decoders. flespi names and converts every reading; this script lines the two up record by
record (by the record's own time) and reports, for each reading, how often the values agree.

It decides nothing: a disagreement can be our dictionary, our gateway, the scale assumed in MAPPING below, or the
choice of flespi parameter. Read the examples it prints, settle each one, then correct the dictionary (P5-3).

Usage:
    python compare-flespi.py --api http://localhost:8080 --device 12 --from 2026-12-10T08:00:00Z --to 2026-12-10T10:00:00Z \
                             --flespi messages.json [--markdown report.md]
    python compare-flespi.py --ours records.json --flespi messages.json

    --api ...       reads our records from the application; asks for a staff e-mail address and password (the
                    password is not shown, stored or logged)
    records.json    or: records saved from  GET /api/v1/platform/devices/{id}/records?from=...&to=...&limit=5000
    messages.json   the tracker's messages for the same period, saved from flespi (a JSON array of messages, or an
                    object with a "result" array, as flespi's REST API returns them)

Standard library only.
"""
import argparse
import getpass
import json
import sys
import urllib.parse
import urllib.request
from datetime import datetime, timezone

# (our key, flespi parameter names to try in order, factor from our unit to flespi's, tolerance, note)
#
# flespi names and units: flespi.com/protocols/teltonika and the FMC150 / FMC920 device pages, read 2026-12-10. Those
# pages give ONE table for all Teltonika models: where an AVL ID has several candidate parameters, the first name
# below is our reading of which one applies, to be confirmed by this comparison. The factors are ours, derived from
# the units on both sides; flespi does not publish them.
MAPPING = [
    ("ignition",                ["engine.ignition.status"],            None,    0,     ""),
    ("movement",                ["movement.status"],                   None,    0,     ""),
    ("gsm_signal",              ["gsm.signal.level"],                  20,      0.5,   "ours 0-5, flespi percent: factor 20 assumed"),
    ("gnss_status",             ["gnss.state.enum"],                   1,       0,     "AVL 69 has 7 flespi candidates"),
    ("data_mode",               ["gsm.network.mode.enum"],             1,       0,     "AVL 80 has 3 flespi candidates"),
    ("ext_voltage_mv",          ["external.powersource.voltage"],      0.001,   0.002, "mV to V"),
    ("battery_voltage_mv",      ["battery.voltage"],                   0.001,   0.002, "mV to V"),
    ("gps_speed_kmh",           ["position.speed"],                    1,       1.0,   ""),
    ("odometer_m",              ["vehicle.mileage"],                   0.001,   0.002, "m to km"),
    ("trip_odometer_m",         ["segment.vehicle.mileage"],           0.001,   0.002, "m to km"),
    ("operator_code",           ["gsm.operator.code"],                 "text",  0,     "flespi: MCC joined with MNC, as text"),
    ("pdop",                    ["position.pdop"],                     1,       0.05,  ""),
    ("hdop",                    ["position.hdop"],                     1,       0.05,  ""),
    ("driver_tag",              ["ibutton.code"],                      "hex",   0,     "also tried byte-reversed: the byte-order check"),
    ("overspeed_kmh",           ["overspeeding.speed"],                1,       0.5,   "flespi also has overspeeding.status"),
    ("trip_event",              ["trip.state.enum", "trip.status"],    1,       0,     ""),
    ("unplug",                  ["external.powersource.status"],       None,    0,     "also tried inverted: the polarity check"),
    ("can_speed_kmh",           ["can.vehicle.speed"],                 1,       0.5,   "FMC150"),
    ("can_pedal_pct",           ["can.throttle.pedal.level"],          1,       0.5,   "FMC150"),
    ("can_rpm",                 ["can.engine.rpm"],                    1,       1.0,   "FMC150"),
    ("can_fuel_level_l",        ["can.fuel.volume"],                   1,       0.1,   "FMC150"),
    ("can_fuel_level_pct",      ["can.fuel.level"],                    1,       0.5,   "FMC150"),
    ("can_fuel_used_l",         ["can.fuel.consumed"],                 1,       0.1,   "FMC150"),
    ("can_fuel_used_counted_l", ["can.tracker.counted.fuel.consumed"], 1,       0.1,   "FMC150"),
    ("can_mileage_m",           ["can.vehicle.mileage"],               0.001,   0.01,  "FMC150, m to km"),
    ("can_mileage_counted_m",   ["can.tracker.counted.mileage"],       0.001,   0.01,  "FMC150, m to km"),
    ("can_engine_minutes",      ["can.engine.motorhours"],             1 / 60,  0.02,  "FMC150, minutes to hours"),
    ("can_engine_minutes_counted", ["can.counted.engine.motorhours"],  1 / 60,  0.02,  "FMC150, minutes to hours"),
    ("can_fuel_rate_lph",       ["can.engine.fuel.rate"],              1,       0.1,   "FMC150"),
    ("can_coolant_c",           ["can.engine.temperature"],            1,       0.5,   "FMC150"),
]

# Fields of the record itself (not readings): (label, our field, flespi name, tolerance)
FIELDS = [
    ("latitude",   "lat",        "position.latitude",   0.000002),
    ("longitude",  "lon",        "position.longitude",  0.000002),
    ("altitude",   "altitudeM",  "position.altitude",   1.0),
    ("speed",      "speedKmh",   "position.speed",      1.0),
    ("course",     "course",     "position.direction",  1.0),
    ("satellites", "satellites", "position.satellites", 0),
]

# flespi parameters that are about the message, not a reading: never reported as "not compared".
IGNORED_FLESPI = {"timestamp", "server.timestamp", "channel.id", "device.id", "device.name", "device.type.id",
                  "ident", "peer", "protocol.id", "position.valid", "event.priority.enum", "event.enum",
                  "codec.id", "rest.timestamp"}


def epoch(value):
    """Seconds since 1970 from an ISO time (ours) or a number (flespi)."""
    if isinstance(value, (int, float)):
        return round(float(value))
    return round(datetime.fromisoformat(str(value).replace("Z", "+00:00")).astimezone(timezone.utc).timestamp())


def load(path):
    with open(path, encoding="utf-8") as handle:
        data = json.load(handle)
    if isinstance(data, dict):
        data = data.get("result", data.get("messages", []))
    if not isinstance(data, list):
        sys.exit(f"{path}: expected a JSON array of records")
    return data


def fetch(api, device, start, end):
    """Our stored records for the period, read with a staff sign-in."""
    base = api.rstrip("/") + "/api/v1"

    def call(path, body=None, token=None):
        headers = {"Content-Type": "application/json"}
        if token:
            headers["Authorization"] = "Bearer " + token
        request = urllib.request.Request(base + path, headers=headers,
                                         data=None if body is None else json.dumps(body).encode("utf-8"))
        with urllib.request.urlopen(request, timeout=30) as response:
            return json.load(response)

    email = input("Staff e-mail address: ").strip()
    token = call("/auth/login", {"email": email, "password": getpass.getpass("Password: ")})["accessToken"]
    period = urllib.parse.urlencode({key: value for key, value in (("from", start), ("to", end)) if value})
    records = call(f"/platform/devices/{device}/records?limit=5000&{period}", token=token)
    if len(records) == 5000:
        print("Warning: 5,000 records read, which is the most one call returns; use a shorter period.", file=sys.stderr)
    return records


def reverse_bytes(hex_text):
    return "".join(reversed([hex_text[i:i + 2] for i in range(0, len(hex_text), 2)]))


def verdict(ours, theirs, factor, tolerance):
    """'equal', 'reversed', 'inverted' or 'different'."""
    if factor == "hex":
        a, b = str(ours).upper().lstrip("0"), str(theirs).upper().lstrip("0")
        if a == b:
            return "equal"
        return "reversed" if reverse_bytes(str(ours).upper().zfill(16)).lstrip("0") == b else "different"
    if factor == "text":
        return "equal" if str(ours).strip() == str(theirs).strip() else "different"
    if isinstance(ours, bool) or isinstance(theirs, bool) or factor is None:
        a, b = bool(ours), bool(theirs)
        return "equal" if a == b else "inverted"
    try:
        return "equal" if abs(float(ours) * factor - float(theirs)) <= tolerance + 1e-9 else "different"
    except (TypeError, ValueError):
        return "different"


class Tally:
    def __init__(self, label, flespi_name, note=""):
        self.label, self.flespi_name, self.note = label, flespi_name, note
        self.counts = {"equal": 0, "different": 0, "reversed": 0, "inverted": 0}
        self.only_ours = self.only_flespi = 0
        self.examples = []

    def add(self, when, ours, theirs, result):
        self.counts[result] += 1
        if result != "equal" and len(self.examples) < 3:
            stamp = datetime.fromtimestamp(when, timezone.utc).strftime("%Y-%m-%d %H:%M:%S")
            self.examples.append(f"{stamp}Z ours {ours!r} flespi {theirs!r}")

    @property
    def compared(self):
        return sum(self.counts.values())

    def outcome(self):
        if self.compared == 0:
            if self.only_ours or self.only_flespi:
                return "ONE SIDE ONLY"
            return "not seen"
        for odd in ("reversed", "inverted"):
            if self.counts[odd] == self.compared:
                return odd.upper() + " (consistently)"
        if self.counts["equal"] == self.compared:
            return "agree"
        return "DISAGREE"


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--ours", help="records saved from our API")
    parser.add_argument("--api", help="or: the application's address, to read the records now")
    parser.add_argument("--device", help="with --api: the tracker's id (the number in the Trackers screen's address)")
    parser.add_argument("--from", dest="start", help="with --api: start of the period, e.g. 2026-12-10T08:00:00Z")
    parser.add_argument("--to", dest="end", help="with --api: end of the period")
    parser.add_argument("--flespi", required=True, help="messages saved from flespi")
    parser.add_argument("--markdown", help="also write the table to this file")
    args = parser.parse_args()

    if args.api and args.device:
        our_records = fetch(args.api, args.device, args.start, args.end)
    elif args.ours:
        our_records = load(args.ours)
    else:
        parser.error("give --ours FILE, or --api URL with --device ID")
    ours = {epoch(record["deviceTime"]): record for record in our_records}
    flespi = {}
    for message in load(args.flespi):
        if "timestamp" in message:
            flespi[epoch(message["timestamp"])] = message
    both = sorted(set(ours) & set(flespi))

    field_tallies = [Tally(label, name) for label, _, name, _ in FIELDS]
    reading_tallies = [Tally(key, " / ".join(names), note) for key, names, _, _, note in MAPPING]
    used_flespi = set(IGNORED_FLESPI) | {name for _, _, name, _ in FIELDS}
    mapped_keys = {key for key, *_ in MAPPING}
    unmapped_ours, unmapped_flespi = {}, {}

    for when in both:
        record, message = ours[when], flespi[when]
        for tally, (_, field, name, tolerance) in zip(field_tallies, FIELDS):
            mine, theirs = record.get(field), message.get(name)
            if mine is None and theirs is None:
                continue
            if mine is None or theirs is None:
                # We store no position for a record without a valid fix; flespi may still report the last one.
                tally.only_ours += mine is not None
                tally.only_flespi += theirs is not None
                continue
            tally.add(when, mine, theirs, verdict(mine, theirs, 1, tolerance))
        readings = record.get("readings") or {}
        for tally, (key, names, factor, tolerance, _) in zip(reading_tallies, MAPPING):
            name = next((candidate for candidate in names if candidate in message), None)
            used_flespi.update(names)
            mine = readings.get(key)
            if mine is None and name is None:
                continue
            if mine is None or name is None:
                tally.only_ours += mine is not None
                tally.only_flespi += name is not None
                continue
            tally.add(when, mine, message[name], verdict(mine, message[name], factor, tolerance))
        for key in readings:
            if key not in mapped_keys:
                unmapped_ours[key] = unmapped_ours.get(key, 0) + 1
        for name in message:
            if name not in used_flespi:
                unmapped_flespi[name] = unmapped_flespi.get(name, 0) + 1

    lines = [
        f"Records: ours {len(ours)}, flespi {len(flespi)}, same time on both sides {len(both)}; "
        f"only ours {len(set(ours) - set(flespi))}, only flespi {len(set(flespi) - set(ours))}.",
        "",
        "| Reading | flespi parameter | Outcome | Compared | Equal | Not equal | Only ours | Only flespi | Examples / note |",
        "|---|---|---|---|---|---|---|---|---|",
    ]
    for tally in field_tallies + reading_tallies:
        if tally.outcome() == "not seen":
            continue
        not_equal = tally.compared - tally.counts["equal"]
        detail = "; ".join(tally.examples) or tally.note
        lines.append(f"| {tally.label} | {tally.flespi_name} | {tally.outcome()} | {tally.compared} | {tally.counts['equal']} "
                     f"| {not_equal} | {tally.only_ours} | {tally.only_flespi} | {detail} |")
    not_seen = [tally.label for tally in reading_tallies if tally.outcome() == "not seen"]
    lines += ["", "Readings in the mapping that neither side sent: " + (", ".join(not_seen) or "none") + "."]
    lines += ["", "Our readings with no flespi counterpart in the mapping (check by hand): "
              + (", ".join(f"{key} ({count})" for key, count in sorted(unmapped_ours.items())) or "none") + "."]
    lines += ["", "flespi parameters nothing was compared with (a reading we do not decode, or a name to add to the mapping): "
              + (", ".join(f"{name} ({count})" for name, count in sorted(unmapped_flespi.items())) or "none") + "."]
    text = "\n".join(lines)
    print(text)
    if args.markdown:
        with open(args.markdown, "w", encoding="utf-8") as handle:
            handle.write(text + "\n")
    if not both:
        sys.exit("No record has the same time on both sides: check that both files cover the same period and tracker.")
    disagreements = [tally.label for tally in field_tallies + reading_tallies if tally.outcome() not in ("agree", "not seen")]
    sys.exit(1 if disagreements else 0)


if __name__ == "__main__":
    main()
