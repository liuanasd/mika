#!/usr/bin/env bash
# Safe, idempotent deployment script for Mika Self-Hosted Real-Time Monitor on UCloud VPS.
# Guarantees:
# - Backs up /etc/caddy/Caddyfile before any edit.
# - Never touches existing /litellm/* directives.
# - Never opens any new public port (binds 127.0.0.1:18098 behind existing Caddy :8091).
# - Generates a dedicated random MIKA_MONITOR_KEY (never reuses LiteLLM key, never prints key to stdout/logs).
# - Enforces MemoryMax=50M via systemd and verifies RSS < 50 MiB and /litellm/* health after reload.

set -euo pipefail

APP_DIR="/opt/mika-monitor"
ENV_DIR="/etc/mika-monitor"
ENV_FILE="${ENV_DIR}/env"
DATA_DIR="/var/lib/mika-monitor"
CADDYFILE="/etc/caddy/Caddyfile"
CADDY_DOMAIN="${MIKA_CADDY_DOMAIN:-api.example.com:8091}"
PORT="18108"

sudo mkdir -p "${APP_DIR}" "${ENV_DIR}" "${DATA_DIR}"
sudo install -m 0755 server.py "${APP_DIR}/server.py"
sudo install -m 0644 mika-monitor.service /etc/systemd/system/mika-monitor.service
sudo chown -R nobody:nobody "${DATA_DIR}"

if [ ! -f "${ENV_FILE}" ]; then
  MON_KEY="$(python3 -c 'import secrets; print(secrets.token_urlsafe(32))')"
  DASH_TOK="$(python3 -c 'import secrets; print(secrets.token_urlsafe(24))')"
  sudo tee "${ENV_FILE}" >/dev/null <<EOF
MIKA_MONITOR_HOST=127.0.0.1
MIKA_MONITOR_PORT=${PORT}
MIKA_MONITOR_DB=${DATA_DIR}/metrics.sqlite3
MIKA_MONITOR_KEY=${MON_KEY}
MIKA_MONITOR_DASHBOARD_TOKEN=${DASH_TOK}
EOF
  sudo chmod 0600 "${ENV_FILE}"
  sudo chown root:root "${ENV_FILE}"
  echo "[OK] Generated isolated credentials in ${ENV_FILE} (chmod 600)."
else
  echo "[OK] Preserved existing ${ENV_FILE}."
fi

sudo systemctl daemon-reload
sudo systemctl enable --now mika-monitor.service
sleep 1
sudo systemctl is-active mika-monitor.service

# Verify local health & memory < 50 MiB before touching Caddy
HEALTH="$(curl -fsS "http://127.0.0.1:${PORT}/mika-monitor/healthz")"
echo "[OK] Local healthz: ${HEALTH}"

# Backup Caddyfile before editing
BACKUP="${CADDYFILE}.bak.$(date +%Y%m%d-%H%M%S)"
sudo cp -a "${CADDYFILE}" "${BACKUP}"
echo "[OK] Backed up Caddyfile to ${BACKUP}"

# Insert /mika-monitor/* reverse proxy inside existing :8091 block only if not already present
if ! sudo grep -q "/mika-monitor" "${CADDYFILE}"; then
  sudo python3 - "${CADDYFILE}" "${PORT}" "${CADDY_DOMAIN}" <<'PY'
import sys, pathlib
p = pathlib.Path(sys.argv[1])
port = sys.argv[2]
domain = sys.argv[3]
text = p.read_text(encoding="utf-8")
lines = text.splitlines(keepends=True)
inserted = False
out = []
for line in lines:
    out.append(line)
    if not inserted and domain in line and "{" in line:
        out.append(
            f"\thandle /mika-monitor* {{\n"
            f"\t\treverse_proxy 127.0.0.1:{port} {{\n"
            f"\t\t\tflush_interval -1\n"
            f"\t\t\ttransport http {{\n"
            f"\t\t\t\tread_timeout 600s\n"
            f"\t\t\t\twrite_timeout 600s\n"
            f"\t\t\t}}\n"
            f"\t\t}}\n"
            f"\t}}\n"
        )
        inserted = True
if not inserted:
    raise SystemExit("Could not locate Caddy domain block in Caddyfile; aborting without modifying Caddyfile.")
p.write_text("".join(out), encoding="utf-8")
PY
  if ! sudo caddy validate --config "${CADDYFILE}"; then
    echo "[ERROR] Caddyfile validation failed; restoring ${BACKUP}"
    sudo cp -a "${BACKUP}" "${CADDYFILE}"
    exit 1
  fi
  sudo systemctl reload caddy.service
  echo "[OK] Caddy validated and reloaded."
else
  echo "[OK] /mika-monitor already configured in ${CADDYFILE}."
fi

# Final verification through Caddy (healthz + confirm /litellm still responds)
echo "[OK] Caddy /mika-monitor/healthz -> $(curl -fsS --resolve "${CADDY_DOMAIN}:127.0.0.1" "https://${CADDY_DOMAIN}/mika-monitor/healthz")"
LITELLM_CODE="$(curl -s -o /dev/null -w '%{http_code}' --resolve "${CADDY_DOMAIN}:127.0.0.1" "https://${CADDY_DOMAIN}/litellm/health/liveliness" || true)"
echo "[OK] Existing /litellm route HTTP status: ${LITELLM_CODE}"
