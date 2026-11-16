#!/usr/bin/env bash
set -Eeuo pipefail

cd "$(dirname "${BASH_SOURCE[0]}")"

if [[ -f .env ]]; then
    set -a
    source .env
    set +a
fi

: "${CLOUDFLARE_TUNNEL_TOKEN:?CLOUDFLARE_TUNNEL_TOKEN must be set in .env}"

command -v cargo >/dev/null || {
    echo "cargo is required but was not found in PATH" >&2
    exit 1
}
command -v docker >/dev/null || {
    echo "docker is required but was not found in PATH" >&2
    exit 1
}

app_pid=
tunnel_container=szelfibox-cloudflared

cleanup() {
    trap - EXIT INT TERM
    [[ -n "$app_pid" ]] && kill "$app_pid" 2>/dev/null || true
    docker stop "$tunnel_container" >/dev/null 2>&1 || true
    wait "$app_pid" 2>/dev/null || true
}
trap cleanup EXIT INT TERM

cargo run &
app_pid=$!

docker run --rm \
    --name "$tunnel_container" \
    --network host \
    cloudflare/cloudflared:latest \
    tunnel --no-autoupdate run \
    --url "${TUNNEL_ORIGIN_URL:-http://localhost:8000}" \
    --token "$CLOUDFLARE_TUNNEL_TOKEN" &
tunnel_pid=$!

echo "Szelfibox is running at ${PHOTO_SERVER_URL:-http://localhost:8000}"
echo "Press Ctrl-C to stop the application and tunnel."

set +e
wait -n "$app_pid" "$tunnel_pid"
status=$?
set -e
echo "A managed process exited; stopping the other process." >&2
exit "$status"
