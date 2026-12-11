# Bench session: one FMC150 and one FMC920

What to do at the bench, in order, and where each result goes (progress.md Phase 5). Everything here needs the
physical trackers, a SIM in each, and the development or production stack reachable from the mobile network on the
tracker port (5027).

Tools used: Teltonika Configurator; a flespi account (free tier, 10 devices) for the comparison; the **Trackers**
screen (staff sign-in), which has three panels for each tracker: what it has been sending, **Commands**, and
**Bench report**; and `deploy/bench/compare-flespi.py`.

Write results into `progress.md`: the checkboxes of P5-2, the verification list in section 8, and the measurements in
section 9. A result that changes a unit, a scale or a byte order is a dictionary correction (P5-3): change
`ingest/AvlDictionary` and its tests, do not adjust the number downstream.

## 1. Before the tracker is powered

1. Trackers screen: add each tracker by the IMEI on its label (a wrong check digit is refused), then **Activate**.
   Until it is activated the gateway refuses its connection.
2. Assign it to a test client and vehicle, so its records are stored with an owner.
3. Build the profile from `docs/device-profiles/README.md` and load it. For the bench only, set the second server to
   **Duplicate**, pointing at your flespi channel.

## 2. It connects and records arrive (P5-2, first box)

- Trackers screen, the tracker's page: "Newest record" moves, "Records refused" stays 0.
- Commands: send `getinfo` and `getver`. The answer appears in the table within seconds while the tracker is
  connected; "Waiting" means it is not connected and the command goes out when it next connects. Note the firmware
  version from `getver` in the bench notes.
- Commands: `getparam 2004;2005;2006` must answer with the endpoint's domain, 5027 and 0.

If a command stays "Sent" and then turns to "No reply", record that as a finding: the pinned gateway version sends
the command text exactly as typed, with nothing added (tested against a simulated tracker, not yet a real one).

## 3. Every reading, value by value (P5-2, boxes 2 and 3)

1. Let the tracker run for an hour with the ignition switched, the unit moved, and (FMC150) a tag presented.
2. Save the tracker's messages for that hour from flespi as JSON.
3. Run, with the hour you used:

   ```
   python deploy/bench/compare-flespi.py --api http://localhost:8080 --device <id> --from <start> --to <end> --flespi messages.json --markdown bench-fmc150.md
   ```

4. Read the table. "agree" needs nothing. For every other outcome decide which side is right, by a third source
   (the Configurator status tab shows live values):
   - **DISAGREE**: a unit or scale. The examples show both values.
   - **REVERSED** on `driver_tag`: our byte order is the reverse of flespi's. Compare both with the number printed on
     the tag: the printed one decides (section 8, V-6).
   - **INVERTED** on `unplug`: polarity (section 3.2).
   - **ONE SIDE ONLY**: a reading one decoder has and the other does not; often a flespi parameter name to add to the
     script's mapping, sometimes a reading the gateway drops.
   - The last two lines list what was not compared at all. Nothing is silently skipped.
5. Open **Bench report** for the same hour. A highlighted row is a reading the dictionary has no name for; add it or
   switch it off in the profile.
6. Tick each AVL ID in section 3.2 of `progress.md` per model, and update section 8.

The flespi names in the script come from flespi's public Teltonika pages, which give one table for all models. Where
an AVL ID has several candidates the script takes the likeliest; a consistent "ONE SIDE ONLY" there means the other
candidate applies.

## 4. The driver tag (P5-2, box 4)

Bench report, row "Driver tags": the stored value and on how many records it is. Present the tag, remove it, present
it again. Record: the value against the printed number, and whether the tag is on every record while present or
only on the record where it changed. Trip attribution works either way (the platform keeps the tag until the
ignition goes off), but the answer belongs in section 8 (V-6): it decides how a tag swap during a trip is seen.

## 5. Two hours offline (P5-2, box 5)

1. Note the time. Remove the SIM or the GSM antenna. Keep the unit powered and "driving" (ignition on, moved) for
   two hours. Restore.
2. Wait until "Newest record" is current again, then open Bench report for a period covering the outage.
3. Complete means: "Longest stretches without a record" shows no gap longer than the profile's recording interval;
   "Arrived late" is 0 if the tracker sent oldest first (the profile says it should); "Delay from record to arrival"
   has a longest value of about two hours; "Refused records" is None.
4. Trips screen for the test vehicle: the trip that spans the outage is one continuous trip, not two.

## 6. Overspeed (P5-2, box 6)

Set the overspeeding limit in the profile low enough to cross on the bench (or drive). Bench report, "Event
records": `overspeed_kmh` must appear twice per episode, once at the start and once at the end; the values show what
the tracker puts in the reading at each. Events screen: one overspeed event per episode.

## 7. Engine data on a truck (P5-4)

For each pilot make and model: fit an FMC150, load the vehicle file, enable the engine readings, drive. Bench report
lists which of the `can_...` readings arrive and their range. Fill one row of `docs/vehicle-support.md`.

## 8. The 72-hour measurement (P5-6)

Leave both units reporting for 72 hours at the chosen profile, the offline test included. Then, per unit:

- Bench report, "Last 72 hours": **records a day**, and **stored size** (bytes a record, before compression and on
  disk).
- SIM data: megabytes a day from the SIM provider's portal or bill for the same 72 hours. The platform cannot see
  this; it only sees decoded records. Subtract nothing for Duplicate mode if it was already switched off; if it was
  on, the tracker sent everything twice.
- Write the three figures into section 9 of `progress.md` and correct the estimates table in the research report.

## 9. Afterwards

- Second server back to **Disabled** on both trackers (`getparam` to confirm once its number is known).
- Remove the trackers from flespi.
- Replace the golden capture with a real one (P5-3): the forwarded record of a real tracker is in the database table
  `ingest_raw`.
