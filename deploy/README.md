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

The script installs Docker, Java 21, Redis, Nginx and zram, adds swap, caps Redis memory, pulls the runner images, and installs the `runtime` systemd service.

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
| `executor.workers` | 1 | 2 |
| `executor.min-free-mb` | 0 (off) | 200 |
| `ws.max-sessions` | 50 | 6 |
| `runner.image.python` | `python:3.11` | `python:3.11-slim` |
| `runner.image.node` | `node:18` | `node:18-alpine` |

## Benchmark
```bash
python3 deploy/bench.py --url https://api.example.com --runs 5 --concurrency 4
```
