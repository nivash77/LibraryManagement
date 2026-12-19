# venv — Docker inside WSL2 (no Docker Desktop on Windows)

This folder is the backend's **virtual-environment Docker setup**: Docker does
**not** get installed on Windows. Instead, Docker Engine runs inside the
**WSL2 Ubuntu virtual machine** that Windows 11 already provides — that Ubuntu
environment is the "venv" here.

```
Windows 11 (host, nothing Docker installed)
└── WSL2 virtual machine
    └── Ubuntu
        ├── Docker Engine (docker.io) + Compose v2   <- installed by install-docker-wsl.ps1
        ├── mongo container   (docker-compose.yml, service "mongo")
        └── backend container (Dockerfile, service "backend")
```

Project files are shared with Windows at `/mnt/m/Project/LibraryManagement`.

## One-time setup

From PowerShell (normal user, no Administrator needed):

```powershell
cd M:\Project\LibraryManagement\venv
powershell -ExecutionPolicy Bypass -File .\install-docker-wsl.ps1
```

The script is idempotent — re-running it just verifies/starts things:

1. Checks the `Ubuntu` WSL2 distro exists (installs it with `wsl --install -d Ubuntu` if missing — first time may ask for a reboot).
2. `apt-get install docker.io docker-compose-v2` inside Ubuntu (skipped if present — on this machine already installed: Docker 29.1.3 / Compose 2.40.3).
3. Starts the Docker daemon (`systemctl enable --now docker`; Ubuntu WSL ships `systemd=true`).
4. Adds your Ubuntu user to the `docker` group (usable without `sudo` in new shells).
5. Verifies `docker --version`, `docker compose version`, and daemon reachability from a normal (non-root) shell.

## Run the backend (single command)

```powershell
wsl -d Ubuntu
```

then inside Ubuntu:

```bash
cd /mnt/m/Project/LibraryManagement
docker compose up --build
```

This builds the backend image from `../Dockerfile`, starts MongoDB + the Java
console app from `../docker-compose.yml`, and attaches the console menus to
your terminal. Stop with Ctrl+C; `docker compose down` cleans up
(`-v` also wipes the MongoDB data volume).

Notes:

- Keep the Ubuntu terminal open while using the backend — WSL powers down
  when no sessions remain, which stops the containers with it.
- To run fully detached instead: `docker compose up --build -d`, view with
  `docker compose logs -f backend`, and interact via `docker attach library-backend`
  (the app is a console program, so attached mode is the natural fit).
- The backend container reaches MongoDB at `mongodb://mongo:27017`
  (compose env vars override the `.env` file — see `DbConfig.java`).
- The React frontend (`../../Library_application`) runs separately on
  Windows with `npm run dev`; it talks to a future HTTP API, not to Docker.
