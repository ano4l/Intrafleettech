# Tracker configuration profiles (draft)

Status: **draft, not yet built or tested on a device** (progress.md P5-1). One profile per model, built in Teltonika
Configurator from the table below, saved here as `fmc150-pilot-v1.cfg` and `fmc920-pilot-v1.cfg`. The name of the
profile a tracker carries goes into its "configuration profile" field in the Trackers screen.

Do not ship a tracker on factory defaults: the default 100 m distance trigger alone produces about 4,800 records a
day from a long-haul truck (estimate, research report).

## What to set

Values are the starting point from progress.md Appendix B. Tune them after the 72-hour measurement (P5-6), then save
the result as `-v2`.

| Area (Configurator screen) | Setting | Value (both models unless stated) |
|---|---|---|
| GPRS | APN | From the SIM provider |
| GPRS, server | Domain | The tracker endpoint's **domain name**, never an IP address, so the server can move |
| GPRS, server | Port, protocol | 5027, TCP |
| GPRS, second server | Mode | **Disabled.** Duplicate only during the bench session (it doubles data use) |
| System | Data protocol | Codec 8 Extended |
| System | Ignition source | The ignition wire where connected; otherwise power voltage or movement, and set the tracker's "Ignition comes from" to match in the Trackers screen |
| Records | Sort order after a gap | Oldest first |
| Records | Records without time sync | Save only after time sync |
| Data acquisition, home network, moving | Recording and sending | Record every 30 s; distance 200 to 500 m; angle 15 to 30 degrees; speed change 10 km/h; send every 30 to 60 s |
| Data acquisition, home network, stopped | Recording and sending | Record every 600 to 3,600 s; send every 120 to 300 s |
| Data acquisition, roaming and unknown network | Recording and sending | A slower profile than home, to limit roaming cost |
| I/O | Enabled readings | 239, 240, 21, 69, 80, 66, 67, 24, 16, 199, 241. **FMC150 only:** add 78 (driver tag) |
| I/O, engine (CAN) | Enabled readings | **FMC150 only:** the ones the vehicle delivers, from 81, 85, 84 or 89, 83, 87, 102, 115 (see `docs/vehicle-support.md`) |
| Features | Overspeeding | On, at the fleet hard limit; buzzer output where fitted |
| SMS / security | SMS login and password | Set, and not the default |
| SMS / security | Authorised numbers | The provider's numbers only |

Two readings must not be enabled together until the bench has shown how the gateway reports them (progress.md
section 3.2): fuel level 84 with 89, and fuel used 83 with 107.

The offline limit in the platform (7,320 s) is twice the stopped recording interval plus the send interval. If the
stopped interval is set below 3,600 s, lower "Offline after silence of" for those trackers to match.

## Parameter numbers known so far

Only these are recorded with a source. The rest must be read from Teltonika's parameter list for the exact model
before any `setparam` is sent; the wiki could not be read from the build environment (it refuses automated readers).

| Setting | Parameter | Source |
|---|---|---|
| APN | 2001 | research report |
| Server domain, port, protocol (0 = TCP) | 2004, 2005, 2006 | research report |
| Home network, stopped: min period, min saved records, send period | 10000, 10004, 10005 | research notes (search result, not read on the page) |
| Home network, moving: min period, min distance, min angle, min speed delta | 10050, 10051, 10052, 10053 | research notes (search result, not read on the page) |

Once a tracker is connected, its real values can be read from the Trackers screen, Commands:
`getparam 2004;2005;2006` and `getparam 10000;10005;10050;10051;10052;10053`. Record the answers in the bench notes;
they are the check that the saved profile is the one the tracker runs.

## Before the trackers leave the bench

- [ ] Both `.cfg` files saved in this folder and loaded on the bench units.
- [ ] `getparam` answers match the table above.
- [ ] The trackers are in the provider's FOTA WEB account (external check X-5), so a profile can be changed without
      visiting the truck.
- [ ] Second server back to Disabled.
