# Deploying on a small VM (1–2 GB)

Tested target: Ubuntu 22.04/24.04. The backend talks to the host Docker daemon, so it runs directly on the VM (not in a container).

## 1. Build locally
```bash
bash deploy/build-native.sh
cd backend && sh mvnw -DskipTests package
scp target/engine target/engine-0.0.1-SNAPSHOT.jar ../deploy/* <user>@<vm>:/tmp/
```
`build-native.sh` compiles a GraalVM native executable (`backend/target/engine`) inside the `ghcr.io/graalvm/native-image-community:25` container. It needs Docker and about 9 GB of RAM, so build on your own machine, not on the VM. The native binary includes only the `bwrap` executor; the jar is needed for `docker` and works as a fallback.

| Backend process (after a benchmark) | JVM jar | Native |
|---|---|---|
| Startup | 2–6 s | 0.7 s |
| Anonymous memory | 320 MB | 81 MB |
| Total RSS (includes the mapped binary) | 344 MB | 218 MB |

## 2. Set up the VM
```bash
sudo API_DOMAIN=api.example.com FRONTEND_URL=https://www.example.com bash /tmp/setup-vm.sh
```
Before running certbot, add a DNS `A` record for the API domain pointing at the VM's static public IP.
Add `LOCAL_POSTGRES=1` to run Postgres on the VM; otherwise point the datasource at a hosted Postgres (e.g. Neon).

The script installs Docker, Java 21, Redis, Nginx, zram and bubblewrap, adds swap, caps Redis memory, pulls the runner images, and installs the `runtime` systemd service.

## Execution backends
| `executor.backend` | How each run is isolated |
|---|---|
| `docker` (code default) | One Docker container per run |
| `bwrap` (setup default) | bubblewrap sandbox: user/PID/mount/network namespaces, read-only root, cgroup v2 limits (128 MB, 0.5 CPU, 50 PIDs), seccomp filter, 10 MB file-size cap |

Both run the same commands in the same toolchains: `export-rootfs.sh` unpacks the runner Docker images into `/opt/runtime/rootfs`. The Java rootfs also gets a class-data sharing archive (`/opt/cds/app.jsa`) built during export, which roughly halves Java startup. With `bwrap`, setup stops the Docker daemon afterwards to save memory. Requires Ubuntu 24.04 or newer (bubblewrap ≥ 0.8). Ubuntu 24.04 blocks unprivileged user namespaces through AppArmor, so setup installs a small profile (`/etc/apparmor.d/runtime-bwrap`) that allows them for `/usr/bin/bwrap` only. If the sandbox self-test still fails, setup switches to `docker` and keeps the Docker daemon running.

Switch back to Docker at any time:
```bash
sudo systemctl enable --now docker
sudo sed -i 's/^executor.backend=.*/executor.backend=docker/' /opt/runtime/application.properties
sudo systemctl restart runtime
```

Changing a `runner.image.*` value with `bwrap` needs a re-export:
```bash
sudo systemctl start docker
sudo bash /tmp/export-rootfs.sh /opt/runtime/rootfs /opt/runtime/application.properties
sudo systemctl stop docker docker.socket containerd && sudo systemctl restart runtime
```

## 3. Configure and start
```bash
sudo nano /opt/runtime/application.properties
sudo install -o runtime -m 755 /tmp/engine /opt/runtime/engine
sudo -u runtime java -Djarmode=tools -jar /tmp/engine-0.0.1-SNAPSHOT.jar extract --force --destination /opt/runtime/app
sudo systemctl start runtime
journalctl -u runtime -f
sudo certbot --nginx -d api.example.com
```

Open ports 80 and 443 in the cloud firewall. Point the frontend's `VITE_API_BASE_URL` at `https://api.example.com`, and set the Google OAuth redirect URI to `https://api.example.com/login/oauth2/code/google`.

`start.sh` runs `/opt/runtime/engine` when it exists and `executor.backend=bwrap`; otherwise it runs the jar with the JVM. Delete `/opt/runtime/engine` to force the jar.

## Updating
Copy the new binary and jar, re-run the `install` and `extract` commands, then `sudo systemctl restart runtime`.

## Tuning knobs (`application.properties`)
| Property | Default in code | Small-VM value |
|---|---|---|
| `executor.backend` | docker | bwrap |
| `executor.workers` | 1 | 2 |
| `executor.min-free-mb` | 0 (off) | 200 |
| `executor.max-memory-pressure` | 0 (off) | 10 (PSI `some avg10`, %) |
| `ws.max-sessions` | 50 | 6 |
| `runner.image.python` | `python:3.11` | `python:3.11-slim` |
| `runner.image.node` | `node:18` | `node:18-alpine` |

## Job scheduling
Worker 0 always takes jobs. Additional workers (`executor.workers`) only take jobs while free memory is above `executor.min-free-mb` and memory pressure is below `executor.max-memory-pressure`, so the VM runs jobs in parallel when it has room and one at a time when it does not.

## Benchmark
```bash
python3 deploy/bench.py --url https://api.example.com --runs 5 --concurrency 4
```
