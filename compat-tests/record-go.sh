#!/bin/sh
# Records the golden data from the original Go version (PLAN.md 1.5) under fixed conditions:
# the commit below, Go from its go.mod toolchain line, GOEXPERIMENT unset, TZ=Asia/Tokyo, an empty DB.
# Usage: compat-tests/record-go.sh   (needs git and go; run from anywhere)
set -eu
COMMIT=e3eca2689877273f109b07c59361e1a701e5a85b
PORT=18081
ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$(mktemp -d)
trap 'kill "$PID" 2>/dev/null || true; rm -rf "$WORK"' EXIT
PID=""

git clone -q https://github.com/dhirabayashi/private_diary_go "$WORK/src"
git -C "$WORK/src" checkout -q "$COMMIT"
# The frontend is not part of the API; an empty page satisfies the embed directive.
mkdir -p "$WORK/src/frontend/dist"
echo '<!doctype html><title>stub</title>' > "$WORK/src/frontend/dist/index.html"
unset GOEXPERIMENT
(cd "$WORK/src" && go build -o "$WORK/diary-go" .)
GOVERSION=$(cd "$WORK/src" && go env GOVERSION)

if curl -s -o /dev/null "http://127.0.0.1:$PORT/"; then
  echo "port $PORT is already in use; stop whatever is listening there first" >&2
  exit 1
fi
mkdir -p "$WORK/run"
(cd "$WORK/run" && TZ=Asia/Tokyo DIARY_PORT=$PORT DIARY_DB_PATH=./diary.db DIARY_IMAGE_DIR=./images exec "$WORK/diary-go" > server.log 2>&1) &
PID=$!
for _ in 1 2 3 4 5 6 7 8 9 10; do
  curl -s -o /dev/null "http://127.0.0.1:$PORT/api/entries" && break
  sleep 0.5
done
kill -0 "$PID" || { echo "the Go server did not start:" >&2; cat "$WORK/run/server.log" >&2; exit 1; }

"$ROOT/gradlew" -p "$ROOT" -q :compat-tests:recordGolden \
  -PgoUrl="http://127.0.0.1:$PORT" \
  -PgoConditions="commit=$COMMIT;go=$GOVERSION;goexperiment=;tz=Asia/Tokyo"
