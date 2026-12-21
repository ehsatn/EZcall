#!/bin/sh
# WAL-safe SQLite backup and offline restore helper for EZcall Hetzner state.
# Requires the sqlite3 CLI on PATH. The backup mode uses SQLite's online
# .backup API, so committed WAL pages are included without stopping the service.
set -eu
umask 077

usage() {
  cat <<'EOF'
Usage:
  backup-sqlite.sh backup <source.sqlite> <backup.sqlite>
  backup-sqlite.sh restore <backup.sqlite> <target.sqlite> [--force]

backup   Takes a consistent copy with sqlite3 '.backup' and verifies it.
restore  Requires the service to be stopped. Refuses to replace an existing
         target without --force, and refuses while WAL/SHM sidecars exist
         unless --force is also supplied.
EOF
}

die() {
  printf 'error: %s\n' "$1" >&2
  exit 1
}

command -v sqlite3 >/dev/null 2>&1 || die "sqlite3 CLI is required (install the sqlite3 package)"
[ "$#" -ge 1 ] || { usage >&2; exit 2; }

mode=$1
case "$mode" in
  backup)
    [ "$#" -eq 3 ] || { usage >&2; exit 2; }
    source=$2
    target=$3
    force=0
    ;;
  restore)
    [ "$#" -eq 3 ] || [ "$#" -eq 4 ] || { usage >&2; exit 2; }
    source=$2
    target=$3
    force=0
    if [ "$#" -eq 4 ]; then
      [ "$4" = "--force" ] || { usage >&2; exit 2; }
      force=1
    fi
    ;;
  *)
    usage >&2
    exit 2
    ;;
esac

[ -f "$source" ] || die "input database not found: $source"
case "$source$target" in
  *"'"*|*"
"*) die "paths containing single quotes or newlines are not supported" ;;
esac

backup() {
  [ ! -e "$target" ] || die "refusing to overwrite existing backup: $target"
  directory=$(dirname -- "$target")
  [ -d "$directory" ] || die "backup directory does not exist: $directory"
  tmp="$target.tmp.$$"
  cleanup() { rm -f -- "$tmp"; }
  trap cleanup EXIT HUP INT TERM
  sqlite3 "$source" <<EOF
.timeout 5000
.backup '$tmp'
EOF
  [ "$(sqlite3 "$tmp" 'PRAGMA integrity_check;')" = "ok" ] || die "backup failed integrity check"
  mv -- "$tmp" "$target"
  printf 'backup written: %s\n' "$target"
}

restore() {
  directory=$(dirname -- "$target")
  [ -d "$directory" ] || die "target directory does not exist: $directory"
  if [ -e "$target-wal" ] || [ -e "$target-shm" ]; then
    [ "$force" -eq 1 ] || die "refusing restore while WAL/SHM files exist; stop the service cleanly first"
  fi
  if [ -e "$target" ] && [ "$force" -ne 1 ]; then
    die "refusing to replace existing target without --force: $target"
  fi
  [ "$(sqlite3 "$source" 'PRAGMA integrity_check;')" = "ok" ] || die "backup failed integrity check"
  tmp="$target.tmp.$$"
  cleanup() { rm -f -- "$tmp"; }
  trap cleanup EXIT HUP INT TERM
  old_owner=""
  old_mode=""
  if [ -e "$target" ]; then
    old_owner=$(stat -c '%u:%g' -- "$target" 2>/dev/null || true)
    old_mode=$(stat -c '%a' -- "$target" 2>/dev/null || true)
  fi
  sqlite3 "$source" <<EOF
.timeout 5000
.backup '$tmp'
EOF
  [ "$(sqlite3 "$tmp" 'PRAGMA integrity_check;')" = "ok" ] || die "restored copy failed integrity check"
  if [ -n "$old_owner" ]; then
    chown "$old_owner" "$tmp" 2>/dev/null || true
  fi
  if [ -n "$old_mode" ]; then
    chmod "$old_mode" "$tmp"
  fi
  rm -f -- "$target-wal" "$target-shm"
  mv -- "$tmp" "$target"
  printf 'restore written: %s\n' "$target"
}

if [ "$mode" = "backup" ]; then
  backup
else
  restore
fi
