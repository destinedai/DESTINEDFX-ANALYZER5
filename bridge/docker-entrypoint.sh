#!/bin/sh
set -eu

# Render mounts persistent disks after the image is built, so Dockerfile-time
# ownership changes do not necessarily apply to the mounted filesystem.
# Prepare only the Bridge database directory/files, then drop privileges.
mkdir -p /data
chown bridge:bridge /data
chmod 0700 /data

for path in /data/bridge.sqlite3 /data/bridge.sqlite3-wal /data/bridge.sqlite3-shm; do
    if [ -e "$path" ] && [ ! -L "$path" ]; then
        chown bridge:bridge "$path"
        chmod 0600 "$path"
    fi
done

exec gosu bridge:bridge sh -c 'exec uvicorn asgi:app --host 0.0.0.0 --port "${PORT:-8000}" --proxy-headers --forwarded-allow-ips "${TRUSTED_PROXY_IPS:-127.0.0.1}"'
