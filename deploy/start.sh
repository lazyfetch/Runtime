#!/bin/sh
# Starts the native binary when available (bwrap executor only), otherwise the JVM jar.
set -e
DIR=/opt/runtime
CONF="--spring.config.additional-location=file:$DIR/application.properties"
BACKEND=$(grep -E '^executor\.backend=' "$DIR/application.properties" | tail -1 | cut -d= -f2 | tr -d ' ')

if [ -x "$DIR/engine" ] && [ "$BACKEND" = "bwrap" ] && [ "$(uname -m)" = "x86_64" ]; then
  exec "$DIR/engine" -Xmx128m "$CONF"
fi

exec /usr/bin/java \
  -Xms64m -Xmx256m -Xss512k \
  -XX:+UseSerialGC \
  -XX:MaxMetaspaceSize=160m \
  -XX:ReservedCodeCacheSize=48m \
  -XX:TieredStopAtLevel=1 \
  -XX:+ExitOnOutOfMemoryError \
  -XX:SharedArchiveFile=$DIR/app.jsa -XX:+AutoCreateSharedArchive \
  -jar $DIR/app/engine-0.0.1-SNAPSHOT.jar \
  "$CONF"
