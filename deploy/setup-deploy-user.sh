#!/usr/bin/env bash
# Usage: sudo bash setup-deploy-user.sh /path/to/deploy_key.pub
set -euo pipefail

[ "$(id -u)" -eq 0 ] || { echo "Run with sudo"; exit 1; }
PUB=${1:?public key file required}
HERE="$(cd "$(dirname "$0")" && pwd)"
grep -qE '^ssh-(ed25519|rsa) ' "$PUB" || { echo "not an SSH public key: $PUB"; exit 1; }

id deploy >/dev/null 2>&1 || useradd --system --create-home --shell /bin/sh deploy
passwd -l deploy >/dev/null

install -m 755 -o root -g root "$HERE/install-jar.sh" /usr/local/sbin/runtime-install-jar
install -m 755 -o root -g root "$HERE/deploy-receive.sh" /usr/local/sbin/runtime-deploy-receive

echo 'deploy ALL=(root) NOPASSWD: /usr/local/sbin/runtime-install-jar' > /etc/sudoers.d/runtime-deploy
chmod 440 /etc/sudoers.d/runtime-deploy
visudo -cf /etc/sudoers.d/runtime-deploy >/dev/null

HOME_DIR=$(getent passwd deploy | cut -d: -f6)
install -d -m 700 -o deploy -g deploy "$HOME_DIR/.ssh"
printf 'restrict,command="/usr/local/sbin/runtime-deploy-receive" %s\n' "$(head -1 "$PUB")" > "$HOME_DIR/.ssh/authorized_keys"
chown deploy:deploy "$HOME_DIR/.ssh/authorized_keys"
chmod 600 "$HOME_DIR/.ssh/authorized_keys"

echo "deploy user ready: the key can only upload a jar to /usr/local/sbin/runtime-deploy-receive"
