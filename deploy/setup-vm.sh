#!/usr/bin/env bash
# One-time setup for a small Ubuntu 22.04/24.04 VM (1-2 GB RAM).
# Usage: sudo API_DOMAIN=api.example.com FRONTEND_URL=https://www.example.com [LOCAL_POSTGRES=1] [EXECUTOR=bwrap|docker] bash setup-vm.sh
set -euo pipefail

[ "$(id -u)" -eq 0 ] || { echo "Run with sudo"; exit 1; }
HERE="$(cd "$(dirname "$0")" && pwd)"
API_DOMAIN="${API_DOMAIN:-}"
FRONTEND_URL="${FRONTEND_URL:-}"
LOCAL_POSTGRES="${LOCAL_POSTGRES:-0}"
EXECUTOR="${EXECUTOR:-bwrap}"
SWAP_GB="${SWAP_GB:-2}"
IMAGES="eclipse-temurin:17 python:3.11-slim gcc:latest node:18-alpine"

echo "==> Packages"
export DEBIAN_FRONTEND=noninteractive
apt-get update -q
apt-get install -y -q docker.io openjdk-21-jre-headless redis-server nginx certbot python3-certbot-nginx zram-tools bubblewrap python3-seccomp
if [ "$LOCAL_POSTGRES" = "1" ]; then
  apt-get install -y -q postgresql
fi

echo "==> Memory: zram (compressed RAM swap) + disk swap fallback"
cat > /etc/default/zramswap <<'EOF'
ALGO=zstd
PERCENT=60
PRIORITY=100
EOF
systemctl restart zramswap
if ! swapon --show=NAME --noheadings | grep -q '^/swapfile$'; then
  [ -f /swapfile ] || { fallocate -l "${SWAP_GB}G" /swapfile; chmod 600 /swapfile; mkswap /swapfile >/dev/null; }
  swapon -p 10 /swapfile
  grep -q '^/swapfile' /etc/fstab || echo '/swapfile none swap sw,pri=10 0 0' >> /etc/fstab
fi
cat > /etc/sysctl.d/90-runtime.conf <<'EOF'
vm.swappiness=100
vm.page-cluster=0
EOF
sysctl --system >/dev/null

echo "==> Freeing memory and closing unused ports: disable snapd and rpcbind"
systemctl disable --now snapd.service snapd.socket snapd.seeded.service >/dev/null 2>&1 || true
systemctl disable --now rpcbind.service rpcbind.socket >/dev/null 2>&1 || true

echo "==> Redis: localhost only, capped memory"
sed -i 's/^#\?\s*maxmemory .*/maxmemory 64mb/' /etc/redis/redis.conf
grep -q '^maxmemory ' /etc/redis/redis.conf || echo 'maxmemory 64mb' >> /etc/redis/redis.conf
sed -i 's/^#\?\s*maxmemory-policy .*/maxmemory-policy volatile-lru/' /etc/redis/redis.conf
grep -q '^maxmemory-policy ' /etc/redis/redis.conf || echo 'maxmemory-policy volatile-lru' >> /etc/redis/redis.conf
systemctl restart redis-server

echo "==> Docker: log rotation"
if [ ! -f /etc/docker/daemon.json ]; then
  echo '{"log-driver":"json-file","log-opts":{"max-size":"10m","max-file":"2"}}' > /etc/docker/daemon.json
  systemctl restart docker
fi

echo "==> Runner images (this takes a while)"
for img in $IMAGES; do docker pull -q "$img"; done

echo "==> Service user and files"
id runtime >/dev/null 2>&1 || useradd --system --create-home --shell /usr/sbin/nologin runtime
usermod -aG docker runtime
mkdir -p /opt/runtime
if [ ! -f /opt/runtime/application.properties ]; then
  cp "$HERE/application.properties.example" /opt/runtime/application.properties
  sed -i "s/CHANGE_ME_64_RANDOM_HEX_CHARS/$(openssl rand -hex 32)/" /opt/runtime/application.properties
fi
chown -R runtime:runtime /opt/runtime
chmod 600 /opt/runtime/application.properties
cp "$HERE/runtime.service" /etc/systemd/system/runtime.service
install -m 755 "$HERE/start.sh" /opt/runtime/start.sh
systemctl daemon-reload
systemctl enable runtime >/dev/null

sed -i "s/^executor.backend=.*/executor.backend=$EXECUTOR/" /opt/runtime/application.properties
if [ -n "$FRONTEND_URL" ]; then
  sed -i "s|^allowed.origins=.*|allowed.origins=$FRONTEND_URL|; s|^frontend.url=.*|frontend.url=$FRONTEND_URL|" /opt/runtime/application.properties
fi

if [ "$EXECUTOR" = "bwrap" ]; then
  echo "==> Sandbox: allow bubblewrap to create user namespaces (Ubuntu 24.04+ AppArmor restriction)"
  if [ -f /etc/apparmor.d/abi/4.0 ]; then
    cat > /etc/apparmor.d/runtime-bwrap <<'PROFILE'
abi <abi/4.0>,
include <tunables/global>

profile runtime-bwrap /usr/bin/bwrap flags=(unconfined) {
  userns,
  include if exists <local/runtime-bwrap>
}
PROFILE
    apparmor_parser -r /etc/apparmor.d/runtime-bwrap
  fi

  echo "==> Sandbox: seccomp filter and runner root filesystems"
  python3 "$HERE/gen-seccomp.py" /opt/runtime/seccomp.bpf
  bash "$HERE/export-rootfs.sh" /opt/runtime/rootfs /opt/runtime/application.properties
  chmod 644 /opt/runtime/seccomp.bpf
  if sudo -u runtime bwrap --unshare-all --unshare-user --ro-bind /opt/runtime/rootfs/python / --proc /proc --dev /dev --tmpfs /tmp python3 -c 'print("ok")' >/dev/null 2>&1; then
    echo "    bwrap sandbox works for the runtime user"
    echo "==> Stopping Docker to free memory (start it again to re-export images)"
    systemctl disable --now docker.service docker.socket containerd.service >/dev/null 2>&1 || true
  else
    echo "    WARNING: bwrap failed for the runtime user; falling back to executor.backend=docker"
    sed -i "s/^executor.backend=.*/executor.backend=docker/" /opt/runtime/application.properties
  fi
fi

if [ "$LOCAL_POSTGRES" = "1" ]; then
  echo "==> Local Postgres (small footprint)"
  PGCONF=$(ls /etc/postgresql/*/main/postgresql.conf | head -1)
  cat >> "$PGCONF" <<'EOF'
shared_buffers = 32MB
max_connections = 20
work_mem = 2MB
EOF
  systemctl restart postgresql
  PGPW=$(openssl rand -hex 16)
  sudo -u postgres psql -qc "CREATE USER runtime WITH PASSWORD '$PGPW';" 2>/dev/null || sudo -u postgres psql -qc "ALTER USER runtime WITH PASSWORD '$PGPW';"
  sudo -u postgres psql -qc "CREATE DATABASE runtimedb OWNER runtime;" 2>/dev/null || true
  sed -i "s/^spring.datasource.username=.*/spring.datasource.username=runtime/; s/^spring.datasource.password=.*/spring.datasource.password=$PGPW/" /opt/runtime/application.properties
fi

if [ -n "$API_DOMAIN" ]; then
  echo "==> Nginx for $API_DOMAIN"
  sed "s/API_DOMAIN/$API_DOMAIN/" "$HERE/nginx-runtime.conf" > /etc/nginx/sites-available/runtime
  ln -sf /etc/nginx/sites-available/runtime /etc/nginx/sites-enabled/runtime
  rm -f /etc/nginx/sites-enabled/default
  nginx -t && systemctl reload nginx
fi

cat <<EOF

Done. Next:
  1. Edit /opt/runtime/application.properties (database, Google OAuth; origins if FRONTEND_URL was not set).
  2. Install the backend (native binary for bwrap, jar for docker or as fallback):
       sudo install -o runtime -m 755 /tmp/engine /opt/runtime/engine
       sudo -u runtime java -Djarmode=tools -jar /tmp/engine-0.0.1-SNAPSHOT.jar extract --force --destination /opt/runtime/app
  3. sudo systemctl start runtime && journalctl -u runtime -f
  4. HTTPS: sudo certbot --nginx -d ${API_DOMAIN:-<your api domain>}
EOF
