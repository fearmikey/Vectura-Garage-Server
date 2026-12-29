#!/bin/sh
# Add-on start script. The Supervisor creates /data as root and writes the add-on options to
# /data/options.json; the server runs as 10001:10001 and needs to own the rest of /data.
set -eu

mkdir -p /data/tmp
# Only touch files that aren't ours yet (a large photo library makes a blind chown -R slow).
find /data -xdev ! -name options.json \( ! -uid 10001 -o ! -gid 10001 \) \
    -exec chown -h 10001:10001 {} +

# A string option by name. The Supervisor escapes only \" and \\ in printable text.
string_option() {
    printf '%s' "$opts" | sed -n 's/.*"'"$1"'": *"\(\([^"\\]\|\\.\)*\)".*/\1/p' | sed 's/\\\(["\\]\)/\1/g'
}

# options.json is flat JSON written by the Supervisor, e.g.
# {"base_url": "http://homeassistant.local:8080", "secure_cookies": false}
if [ -f /data/options.json ]; then
    opts=$(tr -d '\n' < /data/options.json)
    base_url=$(printf '%s' "$opts" | sed -n 's/.*"base_url": *"\([^"]*\)".*/\1/p')
    if [ -n "$base_url" ]; then
        export GARAGE_BASE_URL="${base_url%/}"
    fi
    # The first account; the server ignores these once it has one.
    admin_user=$(string_option admin_username)
    admin_pass=$(string_option admin_password)
    if [ -n "$admin_user" ]; then export GARAGE_ADMIN_USER="$admin_user"; fi
    if [ -n "$admin_pass" ]; then export GARAGE_ADMIN_PASSWORD="$admin_pass"; fi
    if printf '%s' "$opts" | grep -q '"secure_cookies": *true'; then
        export GARAGE_SECURE_COOKIES=true
    fi
fi

exec setpriv --reuid=10001 --regid=10001 --clear-groups --inh-caps=-all \
    /app/bin/garage-server
