# Engine data by vehicle

Status: **empty; to be filled from the truck fittings** (progress.md P5-4). One row per make, model and year that an
FMC150 has been fitted to. Nothing goes in this table from a datasheet: only what a fitted tracker actually delivered.

How a row is produced: fit the FMC150, load the vehicle's file (Configurator or AutoScan), enable the engine readings
by hand, drive, then open the tracker in the Trackers screen and read "Bench report". A reading counts as delivered
when it is on the records and its smallest and largest values are believable for that truck.

| Make | Model | Year | Vehicle file / programme | Speed (81) | RPM (85) | Fuel level (84 l or 89 %) | Fuel used (83) | Mileage (87) | Engine hours (102) | Coolant (115) | Wiring notes | Checked on | By |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| | | | | | | | | | | | | | |

Write "yes", "no", or "yes, wrong unit: ..." in each reading column. A wrong unit is a dictionary correction (P5-3),
not a reason to leave the reading off.
