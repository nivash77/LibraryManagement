<#
.SYNOPSIS
  Installs and starts Docker Engine INSIDE the WSL2 Ubuntu virtual environment.
  Nothing is installed on Windows itself (no Docker Desktop).

  WSL2 is a lightweight Linux virtual machine built into Windows 11 - Ubuntu
  running there IS the "venv" (virtual environment) for Docker. This script:
    1. Checks/installs the Ubuntu WSL2 distro
    2. apt-installs docker.io + docker-compose-v2 inside Ubuntu (if missing)
    3. Enables/starts the Docker daemon (systemd)
    4. Adds your Ubuntu user to the docker group
    5. Verifies: docker --version, docker compose version, daemon reachable

  Run (PowerShell, normal user - no Administrator needed):
    powershell -ExecutionPolicy Bypass -File .\install-docker-wsl.ps1

  Then run the backend (single command, inside Ubuntu):
    wsl -d Ubuntu
    cd /mnt/m/Project/LibraryManagement
    docker compose up --build
#>
$ErrorActionPreference = 'Continue'
$Distro = 'Ubuntu'

Write-Host '=== Docker-in-WSL2 (venv) setup ===' -ForegroundColor Cyan

# --- 1. WSL + Ubuntu present? -------------------------------------------------
if (-not (Get-Command wsl -ErrorAction SilentlyContinue)) {
    Write-Host '[X] WSL is not available. Run:  wsl --install -d Ubuntu  (then reopen this terminal)' -ForegroundColor Red
    exit 1
}
$installed = (wsl -l -q 2>$null) -join "`n"
if ($installed -notmatch $Distro) {
    Write-Host "[*] $Distro not found - installing it (one-time, may need a reboot first time)..."
    wsl --install -d Ubuntu
    Write-Host 'If asked to reboot or launch Ubuntu for first-time setup, do that once, then re-run this script.'
    exit 1
}
Write-Host "[OK] WSL distro found: $Distro"

# --- 2. Install Docker Engine + Compose inside Ubuntu (as root) ----------------
$bash = @'
set -e
export DEBIAN_FRONTEND=noninteractive
if ! command -v docker >/dev/null 2>&1; then
  echo "[*] Installing docker.io + docker-compose-v2 inside Ubuntu..."
  apt-get update -qq
  apt-get install -y docker.io docker-compose-v2
else
  echo "[OK] Docker already installed inside Ubuntu: $(docker --version)"
fi

if ! docker compose version >/dev/null 2>&1; then
  apt-get install -y docker-compose-v2 || true
fi

# Start the daemon: systemd first (Ubuntu WSL images ship systemd=true), dockerd fallback
if command -v systemctl >/dev/null 2>&1 && systemctl --version >/dev/null 2>&1; then
  systemctl enable --now docker 2>/dev/null || service docker start || true
fi
sleep 2
if ! docker info >/dev/null 2>&1; then
  echo "[*] Starting dockerd in background..."
  nohup dockerd >/var/log/dockerd.log 2>&1 &
  sleep 3
fi

# Let the normal Ubuntu user use docker without sudo (takes effect in new shells)
DEFAULT_USER=$(grep -i '^\s*default\s*=' /etc/wsl.conf 2>/dev/null | tail -1 | cut -d= -f2 | tr -d ' \r')
[ -z "$DEFAULT_USER" ] && DEFAULT_USER=$(getent passwd 1000 | cut -d: -f1)
if [ -n "$DEFAULT_USER" ] && [ "$DEFAULT_USER" != "root" ]; then
  usermod -aG docker "$DEFAULT_USER" 2>/dev/null || true
  echo "[OK] User '$DEFAULT_USER' added to docker group (effective in new WSL shells)"
fi

echo "--- versions ---"
docker --version
docker compose version
docker info >/dev/null 2>&1 && echo "[OK] Docker daemon is running inside WSL2"
'@

Write-Host '[*] Running install inside Ubuntu (as root)...'
$bash | wsl -d $Distro -u root bash -s
if ($LASTEXITCODE -ne 0) {
    Write-Host '[X] Install inside Ubuntu reported an error - scroll up for details.' -ForegroundColor Red
    exit $LASTEXITCODE
}

# --- 3. Verify from a normal (non-root) WSL shell ------------------------------
Write-Host "`n[*] Verifying from a normal Ubuntu shell..."
wsl -d $Distro bash -lc 'docker --version; docker compose version; docker info >/dev/null && echo "[OK] docker usable without sudo in a normal shell" || echo "[!] Daemon not reachable yet - open a NEW Ubuntu shell (group membership) and/or check: sudo service docker start"'

Write-Host @'

=== Done. Run the backend with this single command (inside Ubuntu) ===
  wsl -d Ubuntu
  cd /mnt/m/Project/LibraryManagement
  docker compose up --build

(MongoDB + Java backend both run inside the WSL2 virtual environment.
 Nothing Docker-related was installed on Windows itself.)
'@ -ForegroundColor Green
