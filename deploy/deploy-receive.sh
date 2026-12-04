#!/bin/sh
set -eu
umask 077
tmp=$(mktemp /tmp/runtime-deploy.XXXXXX.jar)
trap 'rm -f "$tmp"' EXIT
head -c 209715200 > "$tmp"
python3 -c '
import sys, zipfile
z = zipfile.ZipFile(sys.argv[1])
assert "META-INF/MANIFEST.MF" in z.namelist(), "not a jar"
bad = z.testzip()
assert bad is None, "corrupt entry: %s" % bad
' "$tmp"
chmod 644 "$tmp"
sudo -n /usr/local/sbin/runtime-install-jar "$tmp"
