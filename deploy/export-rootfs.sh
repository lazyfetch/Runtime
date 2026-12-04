#!/usr/bin/env bash
# Export the runner Docker images into plain directories for the bwrap executor.
# Usage: export-rootfs.sh [dest_dir] [application.properties]
set -euo pipefail

DEST="${1:-/opt/runtime/rootfs}"
PROPS="${2:-/opt/runtime/application.properties}"

image_for() {
  local key=$1 default=$2 value=""
  [ -f "$PROPS" ] && value=$(grep -E "^runner\.image\.$key=" "$PROPS" | tail -1 | cut -d= -f2- || true)
  echo "${value:-$default}"
}

mkdir -p "$DEST"
for pair in "java:eclipse-temurin:17" "python:python:3.11-slim" "gcc:gcc:latest" "node:node:18-alpine"; do
  key=${pair%%:*}
  image=$(image_for "$key" "${pair#*:}")
  echo "==> $key <- $image"
  docker image inspect "$image" >/dev/null 2>&1 || docker pull -q "$image"

  tmp="$DEST/.$key.tmp"
  rm -rf "$tmp" && mkdir -p "$tmp"
  cid=$(docker create "$image")
  docker export "$cid" | tar -x -C "$tmp" --exclude='dev/*' 2>/dev/null || true
  docker rm "$cid" >/dev/null
  mkdir -p "$tmp/code" "$tmp/tmp" "$tmp/proc" "$tmp/dev"
  docker image inspect --format '{{range .Config.Env}}{{println .}}{{end}}' "$image" | sed '/^$/d' > "$DEST/$key.env"

  rm -rf "$DEST/$key"
  mv "$tmp" "$DEST/$key"
done
chmod -R a+rX "$DEST"
echo "Rootfs ready in $DEST"
