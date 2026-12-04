# Deploying on a small VM (1–2 GB)

Tested target: Ubuntu 22.04/24.04. The backend talks to the host Docker daemon, so it runs directly on the VM (not in a container).

## 1. Build the jar locally
```bash
cd backend && sh mvnw -DskipTests package
scp target/engine-0.0.1-SNAPSHOT.jar deploy/* <user>@<vm>:/tmp/
```

## 2. Set up the VM
```bash
sudo API_DOMAIN=api.example.com bash /tmp/setup-vm.sh
```
Add `LOCAL_POSTGRES=1` to run Postgres on the VM; otherwise point the datasource at a hosted Postgres (e.g. Neon).

The script installs Docker, Java 21, Redis, Nginx, zram and bubblewrap, adds swap, caps Redis memory, pulls the runner images, and installs the `runtime` systemd service.

## Execution backends
| `executor.backend` | How each run is isolated |
|---|---|
| `docker` (code default) | One Docker container per run |
| `bwrap` (setup default) | bubblewrap sandbox: user/PID/mount/network namespaces, read-only root, cgroup v2 limits (128 MB, 0.5 CPU, 50 PIDs), seccomp filter, 10 MB file-size cap |

Both run the same commands in the same toolchains: `export-rootfs.sh` unpacks the runner Docker images into `/opt/runtime/rootfs`. The Java rootfs also gets a class-data sharing archive (`/opt/cds/app.jsa`) built during export, which roughly halves Java startup. With `bwrap`, setup stops the Docker daemon afterwards to save memory. Requires Ubuntu 24.04 or newer (bubblewrap ≥ 0.8).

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
sudo -u runtime java -Djarmode=tools -jar /tmp/engine-0.0.1-SNAPSHOT.jar extract --force --destination /opt/runtime/app
sudo systemctl start runtime
journalctl -u runtime -f
sudo certbot --nginx -d api.example.com
```

Open ports 80 and 443 in the cloud firewall. Point the frontend's `VITE_API_BASE_URL` at `https://api.example.com`, and set the Google OAuth redirect URI to `https://api.example.com/login/oauth2/code/google`.

## Updating
Copy the new jar, re-run the `extract` command, then `sudo systemctl restart runtime`.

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
