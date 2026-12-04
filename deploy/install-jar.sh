#!/bin/sh
set -eu
JAR=${1:-}
case "$JAR" in /tmp/runtime-deploy.*.jar) ;; *) echo "refusing path: $JAR" >&2; exit 2 ;; esac
[ -f "$JAR" ] && [ ! -L "$JAR" ] || { echo "not a regular file: $JAR" >&2; exit 2; }

DIR=/opt/runtime
NAME=engine-0.0.1-SNAPSHOT.jar

healthy() {
  for _ in $(seq 1 90); do
    if systemctl is-active --quiet runtime && curl -fs -o /dev/null -X POST http://127.0.0.1:8081/api/auth/guest; then
      return 0
    fi
    sleep 1
  done
  return 1
}

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cp "$JAR" "$work/$NAME"
chown -R runtime:runtime "$work"
rm -rf "$DIR/app.new"
install -d -o runtime -g runtime "$DIR/app.new"
sudo -u runtime java -Djarmode=tools -jar "$work/$NAME" extract --force --destination "$DIR/app.new" >/dev/null
[ -f "$DIR/app.new/$NAME" ] || { echo "extract did not produce $NAME" >&2; rm -rf "$DIR/app.new"; exit 1; }

rm -rf "$DIR/app.prev"
[ -d "$DIR/app" ] && mv "$DIR/app" "$DIR/app.prev"
mv "$DIR/app.new" "$DIR/app"
systemctl restart runtime

if healthy; then
  echo "deployed: backend healthy"
  exit 0
fi

echo "new version failed its health check, rolling back" >&2
journalctl -u runtime -n 30 --no-pager >&2 || true
if [ -d "$DIR/app.prev" ]; then
  rm -rf "$DIR/app"
  mv "$DIR/app.prev" "$DIR/app"
  systemctl restart runtime
  healthy && echo "rolled back: previous version healthy" >&2 || echo "rollback also unhealthy" >&2
fi
exit 1
