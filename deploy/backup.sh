#!/usr/bin/env bash
set -euo pipefail
umask 077
export LC_ALL=C
cd "$(dirname "$0")/.."
mkdir -p backups
exec 9>backups/.lock
flock -n 9 || { echo "备份任务已在运行" >&2; exit 1; }

tmp=$(mktemp backups/.pending-XXXXXXXX)
trap 'rm -f -- "$tmp"' EXIT
docker compose -f docker-compose.prod.yaml exec -T postgres \
  pg_dump -U health_app -d health_app -Fc --no-owner --no-acl > "$tmp"
test -s "$tmp"
stamp=$EPOCHREALTIME
archive="backups/health-$(date -u -d "@${stamp%.*}" +%Y%m%dT%H%M%SZ)-${stamp#*.}.dump"
mv -- "$tmp" "$archive"
files=(backups/health-*.dump)
if (( ${#files[@]} > 7 )); then
  rm -- "${files[@]:0:${#files[@]}-7}"
fi
echo "$archive"
