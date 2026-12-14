#!/usr/bin/env python3
"""Sets up the Phase 4 demonstration on a development stack: two clients, each with users, vehicles, trackers,
drivers and driver tags, so that the simulator can drive their trucks and each client's screens can be checked.

    python deploy/seed-demo.py [--api http://localhost:8080] [--env-file deploy/.env] [--out deploy/.env.demo]

Reads the first administrator from deploy/.env, creates everything through the API (nothing is written to the
database directly), and writes the passwords it generated to deploy/.env.demo (ignored by git). It refuses to run
twice against the same stack. For development only: never run it against a production system. The browser tests
seed their own throwaway stack with it, from another secrets file (--env-file, --out).

Then drive the trucks (the script prints these commands with the right IMEIs):

    java -jar backend/simulator/target/simulator-0.1.0-SNAPSHOT-all.jar --imei <imei> --scenario OVERSPEED ...
"""
import argparse
import datetime
import json
import pathlib
import secrets
import sys
import urllib.error
import urllib.request

HERE = pathlib.Path(__file__).resolve().parent
TAG_A, TAG_B = "010000001A2B3C01", "010000001A2B3C02"  # the two tags of the simulator's DRIVER_TAGS scenario

# name, e-mail domain, vehicles: (registration, make, model, tracker model, IMEI, scenario, route), drivers.
# The IMEIs are made up, with a valid check digit (the API refuses others).
CLIENTS = [
    {
        "name": "Zambezi Haulage (demo)",
        "domain": "zambezi-haulage.test",
        "vehicles": [
            ("AFH 4821", "Scania", "R450", "FMC150", "356307040000019", "DRIVER_TAGS", "harare-bulawayo"),
            ("AFH 4822", "Volvo", "FH16", "FMC150", "356307040000027", "OVERSPEED", "harare-mutare"),
            ("AEX 1930", "Toyota", "Hilux", "FMC920", "356307040000035", "IGNITION_CYCLES", "harare-chirundu"),
        ],
        "drivers": [("Tendai Moyo", TAG_A), ("Rudo Chikafu", TAG_B)],
    },
    {
        "name": "Limpopo Freight (demo)",
        "domain": "limpopo-freight.test",
        "vehicles": [
            ("AGB 7705", "Mercedes-Benz", "Actros", "FMC150", "356307040000043", "OVERSPEED", "harare-beitbridge"),
            ("AGB 7706", "MAN", "TGS", "FMC150", "356307040000050", "DRIVER_TAGS", "bulawayo-victoria-falls"),
        ],
        "drivers": [("Sibusiso Ncube", TAG_A), ("Farai Dube", TAG_B)],
    },
]


def read_env(path):
    values = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        if "=" in line and not line.lstrip().startswith("#"):
            key, value = line.split("=", 1)
            values[key.strip()] = value.strip()
    return values


class Api:
    def __init__(self, base):
        self.base = base.rstrip("/") + "/api/v1"
        self.token = None

    def call(self, method, path, body=None):
        request = urllib.request.Request(self.base + path, method=method,
                                         data=None if body is None else json.dumps(body).encode())
        request.add_header("Content-Type", "application/json")
        if self.token:
            request.add_header("Authorization", "Bearer " + self.token)
        try:
            with urllib.request.urlopen(request, timeout=60) as response:
                text = response.read().decode()
                return json.loads(text) if text else None
        except urllib.error.HTTPError as error:
            sys.exit(f"{method} {path} -> {error.code}: {error.read().decode()[:400]}")
        except urllib.error.URLError as error:
            sys.exit(f"Cannot reach the API at {self.base}: {error.reason}")

    def login(self, email, password):
        self.token = None
        self.token = self.call("POST", "/auth/login", {"email": email, "password": password})["accessToken"]


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--api", default="http://localhost:8080", help="where the application listens")
    parser.add_argument("--backdate-days", type=int, default=2,
                        help="trackers belong to their client from this many days ago, so simulated history counts")
    parser.add_argument("--env-file", type=pathlib.Path, default=HERE / ".env",
                        help="the stack's secrets file, for the first administrator's sign-in")
    parser.add_argument("--out", type=pathlib.Path, default=HERE / ".env.demo",
                        help="where the demonstration sign-ins are written (keep the name .env.*: ignored by git)")
    args = parser.parse_args()

    out = args.out
    if out.exists():
        sys.exit(f"{out} exists: this stack is already seeded.")
    env_file = args.env_file
    if not env_file.exists():
        sys.exit(f"{env_file} is missing: create it with deploy/new-env.ps1 (or new-env.sh) first.")
    env = read_env(env_file)

    staff = Api(args.api)
    staff.login(env["IFT_ADMIN_EMAIL"], env["IFT_ADMIN_PASSWORD"])
    since = (datetime.datetime.now(datetime.timezone.utc) - datetime.timedelta(days=args.backdate_days)).isoformat()
    lines, commands = ["# Demo sign-ins written by deploy/seed-demo.py. Development only."], []

    for number, client in enumerate(CLIENTS, start=1):
        tenant = staff.call("POST", "/platform/tenants", {"name": client["name"], "status": "ACTIVE"})
        base = f"/platform/tenants/{tenant['id']}"
        accounts = {}
        for role, who in (("TENANT_ADMIN", "admin"), ("VIEWER", "viewer")):
            email, password = f"{who}@{client['domain']}", secrets.token_urlsafe(15)
            staff.call("POST", base + "/users", {"email": email, "displayName": f"{client['name'].split()[0]} {who}",
                                                "password": password, "role": role})
            accounts[role] = (email, password)
            lines += [f"DEMO_CLIENT{number}_{who.upper()}_EMAIL={email}", f"DEMO_CLIENT{number}_{who.upper()}_PASSWORD={password}"]

        for reg_no, make, model, tracker, imei, scenario, route in client["vehicles"]:
            vehicle = staff.call("POST", base + "/vehicles", {"regNo": reg_no, "make": make, "model": model, "speedLimitKmh": 100})
            device = staff.call("POST", "/platform/devices", {"imei": imei, "model": tracker})
            staff.call("POST", f"/platform/devices/{device['id']}/activate")
            staff.call("POST", f"/platform/devices/{device['id']}/assign",
                       {"tenantId": tenant["id"], "vehicleId": vehicle["id"], "effectiveFrom": since})
            commands.append(f"--imei {imei} --model {tracker} --scenario {scenario} --route {route}")

        own = Api(args.api)
        own.login(*accounts["TENANT_ADMIN"])
        for name, tag in client["drivers"]:
            driver = own.call("POST", "/drivers", {"name": name})
            own.call("POST", "/tags", {"tagId": tag, "driverId": driver["id"]})
        print(f"Created {client['name']}: {len(client['vehicles'])} vehicles, {len(client['drivers'])} drivers")

    out.write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(f"Sign-ins are in {out}.\n\nDrive the trucks (one command each; add --speedup 30 --interval 30 to watch them move):")
    for command in commands:
        print("  java -jar backend/simulator/target/simulator-0.1.0-SNAPSHOT-all.jar " + command)


if __name__ == "__main__":
    main()
