#!/bin/sh
# Backs up and restores the two databases (progress.md P6-3). Runs inside the "backup" container.
#
#   backup schedule                      wait for BACKUP_AT (UTC) every day and run (the container's default)
#   backup now                           run one backup now
#   backup list                          show the backups that exist, locally and off the server
#   backup restore <name|latest> <key>   restore into EMPTY databases; <key> is the age private key file
#
# A backup is a folder named by its UTC time holding, for each database, a pg_dump in custom format encrypted
# with age for BACKUP_AGE_RECIPIENT, and a manifest (versions, sizes, checksums, row counts; no personal data).
# Only the holder of the private key can read a dump: this server cannot decrypt its own backups.
set -eu
set -o pipefail

DATABASES="ift traccar"
LOCAL=/backups
# Tables whose row counts go into the manifest and are compared after a restore.
COUNTED_ift="tenant app_user vehicle driver device position trip event"
COUNTED_traccar="tc_devices tc_positions tc_users"

log() { echo "backup: $*"; }
die() { echo "backup: $*" >&2; exit 1; }

sql() { # sql <database> <statement>: one value, unaligned
    psql -X -q -A -t -v ON_ERROR_STOP=1 -d "$1" -c "$2"
}

count() { # count <database> <table>: rows, or "-" if the table does not exist
    if [ "$(sql "$1" "SELECT to_regclass('public.$2') IS NOT NULL")" = "t" ]; then
        sql "$1" "SELECT count(*) FROM public.\"$2\""
    else
        echo "-"
    fi
}

counted() { eval "echo \$COUNTED_$1"; }

record() { # record <t|f> <bytes or empty> <detail>: one row for the application's backup alert
    psql -X -q -v ON_ERROR_STOP=1 -d ift -v started="$STARTED" -v ok="$1" -v bytes="$2" -v detail="$3" <<'SQL' \
        || log "could not record this run in the database (is the application's schema there yet?)"
INSERT INTO backup_run (started_at, ok, bytes, detail)
VALUES (:'started', :'ok', NULLIF(:'bytes', '')::bigint, left(:'detail', 500));
SQL
}

make_backup() {
    [ -n "${BACKUP_AGE_RECIPIENT:-}" ] || die "BACKUP_AGE_RECIPIENT is not set: refusing to write an unencrypted dump"
    stamp=$(date -u +%Y%m%dT%H%M%SZ)
    dir="$LOCAL/$stamp"
    mkdir -p "$dir.partial"
    manifest="$dir.partial/manifest.txt"
    total=0
    {
        echo "backup $stamp"
        echo "postgres $(sql postgres 'SHOW server_version')"
    } > "$manifest"
    for db in $DATABASES; do
        log "dumping $db"
        echo "timescaledb $db $(sql "$db" "SELECT COALESCE((SELECT extversion FROM pg_extension WHERE extname = 'timescaledb'), '-')")" >> "$manifest"
        for table in $(counted "$db"); do
            echo "rows $db $table $(count "$db" "$table")" >> "$manifest"
        done
        pg_dump -Fc -Z 6 -d "$db" | age -r "$BACKUP_AGE_RECIPIENT" -o "$dir.partial/$db.dump.age"
        size=$(stat -c %s "$dir.partial/$db.dump.age")
        [ "$size" -gt 1000 ] || die "the dump of $db is only $size bytes"
        echo "file $db.dump.age $size $(sha256sum "$dir.partial/$db.dump.age" | cut -d' ' -f1)" >> "$manifest"
        total=$((total + size))
    done
    mv "$dir.partial" "$dir"

    if [ -n "${BACKUP_REMOTE:-}" ]; then
        log "uploading to $BACKUP_REMOTE/$stamp"
        rclone copy "$dir" "$BACKUP_REMOTE/$stamp"
        # Read back what arrived: sizes and checksums must match what was written here.
        rclone check "$dir" "$BACKUP_REMOTE/$stamp" --one-way
        rclone delete "$BACKUP_REMOTE" --min-age "${BACKUP_KEEP_DAYS:-30}d"
        rclone rmdirs "$BACKUP_REMOTE" --leave-root
    fi
    # Local copies are a convenience for a quick restore; the off-server copy is the backup.
    find "$LOCAL" -mindepth 1 -maxdepth 1 -type d -mtime +"${BACKUP_KEEP_LOCAL_DAYS:-3}" -exec rm -rf {} +

    echo "$total" > "$LOCAL/.last-size"
    [ -n "${BACKUP_REMOTE:-}" ] || die "written to $dir, but BACKUP_REMOTE is not set: nothing left this server"
    log "done: $stamp, $total bytes"
}

run_once() { # one backup, recorded whether it worked or not; returns its outcome
    STARTED=$(date -u +%Y-%m-%dT%H:%M:%SZ)
    rm -f "$LOCAL/.last-size"
    # In a shell of its own: inside an "if", the shell would otherwise carry on past a failed step.
    if out=$("$0" _make 2>&1); then
        echo "$out"
        record t "$(cat "$LOCAL/.last-size")" "$(echo "$out" | tail -n 1)"
        return 0
    fi
    echo "$out" >&2
    # pg_dump's standing warnings about TimescaleDB's own tables are not the reason.
    record f "$(cat "$LOCAL/.last-size" 2>/dev/null || true)" \
        "$(echo "$out" | grep -v '^pg_dump: \(warning\|detail\|hint\):' | tail -n 2 | tr '\n' ' ')"
    return 1
}

schedule() {
    log "a backup runs every day at ${BACKUP_AT:-01:30} UTC"
    while true; do
        now=$(date -u +%s)
        next=$(date -u -d "$(date -u +%Y-%m-%d) ${BACKUP_AT:-01:30}:00" +%s)
        [ "$next" -gt "$now" ] || next=$((next + 86400))
        sleep $((next - now))
        run_once || log "the backup FAILED; the application raises the alert"
    done
}

list() {
    echo "On this server ($LOCAL):"
    ls -1 "$LOCAL" 2>/dev/null | grep -v '\.partial$' || true
    if [ -n "${BACKUP_REMOTE:-}" ]; then
        echo "Off the server ($BACKUP_REMOTE):"
        rclone lsf "$BACKUP_REMOTE" --dirs-only | sed 's|/$||'
    fi
}

restore() {
    name=${1:-}
    key=${2:-}
    [ -n "$name" ] && [ -n "$key" ] || die "usage: backup restore <name|latest> <age private key file>"
    [ -r "$key" ] || die "cannot read the key file $key (mount it into the container)"

    if [ "$name" = latest ]; then
        if [ -n "${BACKUP_REMOTE:-}" ]; then
            name=$(rclone lsf "$BACKUP_REMOTE" --dirs-only | sed 's|/$||' | sort | tail -n 1)
        else
            name=$(ls -1 "$LOCAL" | grep -v '\.partial$' | sort | tail -n 1)
        fi
        [ -n "$name" ] || die "no backup found"
    fi
    dir="$LOCAL/$name"
    if [ ! -f "$dir/manifest.txt" ]; then
        [ -n "${BACKUP_REMOTE:-}" ] || die "$dir does not exist and BACKUP_REMOTE is not set"
        log "fetching $name from $BACKUP_REMOTE"
        rclone copy "$BACKUP_REMOTE/$name" "$dir"
    fi
    [ -f "$dir/manifest.txt" ] || die "$name has no manifest: not a complete backup"

    # Everything is checked before anything is changed.
    for db in $DATABASES; do
        file="$dir/$db.dump.age"
        [ -f "$file" ] || die "$file is missing"
        wanted=$(grep "^file $db.dump.age " "$dir/manifest.txt" | cut -d' ' -f4)
        [ "$(sha256sum "$file" | cut -d' ' -f1)" = "$wanted" ] || die "$file does not match its checksum in the manifest"
        # The key must open the dump: a pg_dump in custom format starts with the letters PGDMP.
        magic=$(age -d -i "$key" "$file" 2>/dev/null | head -c 5 || true)
        [ "$magic" = PGDMP ] || die "the key file does not open $file: is it the private key these backups were made for?"
        tables=$(sql "$db" "SELECT count(*) FROM pg_tables WHERE schemaname = 'public'")
        [ "$tables" = 0 ] || die "database $db already has $tables tables. A restore goes into empty databases: start PostgreSQL on an empty data volume, and do not start the application or Traccar before the restore."
        made=$(grep "^timescaledb $db " "$dir/manifest.txt" | cut -d' ' -f3)
        here=$(sql "$db" "SELECT default_version FROM pg_available_extensions WHERE name = 'timescaledb'")
        [ "$made" = "-" ] || [ "$made" = "$here" ] || die "the backup of $db was made with TimescaleDB $made, this server has $here: use the database image the backup was made with"
    done

    for db in $DATABASES; do
        log "restoring $db"
        made=$(grep "^timescaledb $db " "$dir/manifest.txt" | cut -d' ' -f3)
        if [ "$made" != "-" ]; then
            sql "$db" "CREATE EXTENSION IF NOT EXISTS timescaledb" > /dev/null
            sql "$db" "SELECT timescaledb_pre_restore()" > /dev/null
        fi
        # pg_restore reports objects that already exist (the extension, the public schema) and carries on; whether
        # the data arrived is judged by the row counts below, not by its exit status.
        age -d -i "$key" "$dir/$db.dump.age" | pg_restore -d "$db" --no-password 2> "$LOCAL/.restore-$db.log" \
            || log "pg_restore reported problems for $db (see below)"
        if [ "$made" != "-" ]; then
            sql "$db" "SELECT timescaledb_post_restore()" > /dev/null
        fi
        sql "$db" "ANALYZE" > /dev/null
        grep -v "already exists" "$LOCAL/.restore-$db.log" | grep -i "error" | head -n 20 || true
    done

    failed=0
    echo "Rows, as backed up and as restored:"
    for db in $DATABASES; do
        for table in $(counted "$db"); do
            was=$(grep "^rows $db $table " "$dir/manifest.txt" | cut -d' ' -f4)
            is=$(count "$db" "$table")
            if [ "$was" = "$is" ]; then mark=ok; else mark=DIFFERENT; failed=1; fi
            printf '  %-8s %-14s %10s %10s  %s\n' "$db" "$table" "$was" "$is" "$mark"
        done
    done
    [ "$failed" = 0 ] || die "the restore is NOT complete: row counts differ"
    log "restore complete from $name. Now start the rest of the stack."
}

case "${1:-schedule}" in
    schedule) schedule ;;
    now) run_once ;;
    _make) make_backup ;;
    list) list ;;
    restore) shift; restore "$@" ;;
    *) die "unknown command: $1 (schedule, now, list, restore)" ;;
esac
