#!/usr/bin/env bash
set -euo pipefail

REPO_TARBALL_URL="https://github.com/liuanasd/mika/archive/refs/heads/main.tar.gz"
DAEMON_ADDR="127.0.0.1:18765"
DAEMON_PORT="18765"
TUNNEL_USER="aura-tunnel"
BIN_PATH="/usr/local/bin/aura-sandboxd"
CONF_DIR="/etc/aura-sandbox"
DATA_DIR="/var/lib/aura-sandbox"
IMAGE_NAME="aura-sandbox-py:3.11"
SERVICE_FILE="/etc/systemd/system/aura-sandboxd.service"
SSHD_DROPIN="/etc/ssh/sshd_config.d/99-aura-tunnel.conf"
NET_SCRIPT="/usr/local/bin/aura-sandbox-net.sh"

log() { printf '[aura-sandbox] %s\n' "$*" >&2; }
warn() { printf '[aura-sandbox][WARN] %s\n' "$*" >&2; }
die() { printf '[aura-sandbox][ERR] %s\n' "$*" >&2; exit 1; }

require_root() {
  if [ "${EUID:-$(id -u)}" -ne 0 ]; then
    die "Please run as root (e.g. sudo bash install.sh)"
  fi
}

detect_arch() {
  local raw
  raw="$(uname -m)"
  case "$raw" in
    x86_64|amd64) printf 'amd64' ;;
    aarch64|arm64) printf 'arm64' ;;
    *) die "Unsupported CPU architecture: $raw (requires x86_64 or arm64)" ;;
  esac
}

install_pkg_if_missing() {
  local bin="$1"
  local pkg="${2:-$1}"
  if command -v "$bin" >/dev/null 2>&1; then
    return 0
  fi
  if command -v apt-get >/dev/null 2>&1; then
    DEBIAN_FRONTEND=noninteractive apt-get update -qq
    DEBIAN_FRONTEND=noninteractive apt-get install -y -qq "$pkg" >/dev/null
  elif command -v dnf >/dev/null 2>&1; then
    dnf install -y -q "$pkg" >/dev/null
  elif command -v yum >/dev/null 2>&1; then
    yum install -y -q "$pkg" >/dev/null
  else
    warn "Package manager not recognized; please install $pkg manually if needed."
  fi
}

ensure_docker() {
  if command -v docker >/dev/null 2>&1 && docker info >/dev/null 2>&1; then
    log "Docker already running."
    return 0
  fi
  if ! command -v docker >/dev/null 2>&1; then
    log "Installing Docker Engine..."
    curl -fsSL https://get.docker.com | sh
  fi
  systemctl enable --now docker
  docker info >/dev/null 2>&1 || die "Docker daemon failed to start."
}

try_setup_gvisor() {
  local arch="$1"
  local gvisor_arch="x86_64"
  if [ "$arch" = "arm64" ]; then
    gvisor_arch="aarch64"
  fi
  local runtimes_json
  runtimes_json="$(docker info --format '{{json .Runtimes}}' 2>/dev/null || true)"
  if command -v runsc >/dev/null 2>&1 && grep -q '"runsc"' <<< "$runtimes_json"; then
    log "gVisor (runsc) runtime already enabled."
    return 0
  fi

  log "Checking gVisor (runsc) support for ${gvisor_arch}..."
  local base_url="https://storage.googleapis.com/gvisor/releases/release/latest/${gvisor_arch}"
  local tmp_dir
  tmp_dir="$(mktemp -d /var/tmp/aura-gvisor.XXXXXX)"
  if command -v zstd >/dev/null 2>&1 \
    && curl -fsSL --connect-timeout 8 --max-time 60 "${base_url}/gvisor.tar.zstd" -o "${tmp_dir}/gvisor.tar.zstd" 2>/dev/null \
    && curl -fsSL --connect-timeout 8 --max-time 20 "${base_url}/gvisor.tar.zstd.sha512" -o "${tmp_dir}/gvisor.tar.zstd.sha512" 2>/dev/null \
    && (cd "$tmp_dir" && sha512sum -c gvisor.tar.zstd.sha512 >/dev/null 2>&1) \
    && zstd -dc "${tmp_dir}/gvisor.tar.zstd" | tar -xf - -C /usr/local/bin 2>/dev/null; then
    chmod 755 /usr/local/bin/runsc /usr/local/bin/containerd-shim-runsc-v1 2>/dev/null || true
    chmod -R a+rX /usr/local/bin/gvisor-bin 2>/dev/null || true
    if /usr/local/bin/runsc --version >/dev/null 2>&1; then
      if ! /usr/local/bin/runsc install >/dev/null 2>&1; then
        mkdir -p /etc/docker
        python3 - <<'PY'
import json, os
path = "/etc/docker/daemon.json"
data = {}
if os.path.exists(path):
    try:
        with open(path, "r", encoding="utf-8") as f:
            raw = f.read().strip()
            if raw:
                data = json.loads(raw)
    except Exception:
        data = {}
runtimes = data.setdefault("runtimes", {})
runtimes["runsc"] = {"path": "/usr/local/bin/runsc"}
with open(path, "w", encoding="utf-8") as f:
    json.dump(data, f, indent=2)
    f.write("\n")
PY
      fi
      if systemctl restart docker >/dev/null 2>&1; then
        local restarted_runtimes
        restarted_runtimes="$(docker info --format '{{json .Runtimes}}' 2>/dev/null || true)"
        if grep -q '"runsc"' <<< "$restarted_runtimes"; then
          log "gVisor (runsc) enabled successfully."
          rm -rf "$tmp_dir"
          return 0
        fi
      fi
    fi
  fi
  rm -rf "$tmp_dir"
  warn "gVisor (runsc) not available or blocked on this host; falling back smoothly to hardened Docker."
  return 0
}

prepare_source_dir() {
  local script_dir=""
  if [ -n "${BASH_SOURCE[0]:-}" ] && [ -f "${BASH_SOURCE[0]}" ]; then
    script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
  fi
  if [ -n "$script_dir" ] && [ -f "${script_dir}/go.mod" ]; then
    printf '%s' "$script_dir"
    return 0
  fi

  local tmp_src
  tmp_src="$(mktemp -d /var/tmp/aura-sandbox-src.XXXXXX)"
  log "Downloading sandbox-server sources..."
  if grep -q -- '--wildcards' < <(tar --help 2>&1 || true); then
    curl -fsSL "$REPO_TARBALL_URL" | tar -xz -C "$tmp_src" --strip-components=1 --wildcards '*/sandbox-server/*'
  else
    curl -fsSL "$REPO_TARBALL_URL" | tar -xz -C "$tmp_src" --strip-components=1
  fi
  if [ ! -f "${tmp_src}/sandbox-server/go.mod" ]; then
    rm -rf "$tmp_src"
    die "Failed to locate sandbox-server/go.mod in downloaded archive."
  fi
  printf '%s' "${tmp_src}/sandbox-server"
}

build_daemon() {
  local src_dir="$1"
  local arch="$2"
  log "Building aura-sandboxd static Go binary..."
  if command -v go >/dev/null 2>&1 && (
    cd "$src_dir" &&
    CGO_ENABLED=0 GOOS=linux GOARCH="$arch" go build -trimpath -ldflags="-s -w" -o "${BIN_PATH}.tmp" ./cmd/aura-sandboxd
  ); then
    :
  else
    docker run --rm \
      -v "${src_dir}:/src:ro" \
      -v /usr/local/bin:/out \
      -w /src \
      golang:1.26-alpine \
      sh -c "CGO_ENABLED=0 GOOS=linux GOARCH=${arch} go build -trimpath -ldflags='-s -w' -o /out/aura-sandboxd.tmp ./cmd/aura-sandboxd"
  fi
  chmod 755 "${BIN_PATH}.tmp"
  mv "${BIN_PATH}.tmp" "$BIN_PATH"
}

build_runtime_image() {
  local src_dir="$1"
  log "Building slim sandbox container image (${IMAGE_NAME})..."
  docker build -t "$IMAGE_NAME" -f "${src_dir}/Dockerfile.runtime" "$src_dir"
}

setup_credentials_and_tunnel_user() {
  mkdir -p "$CONF_DIR" "${DATA_DIR}/workspaces"
  chmod 700 "$CONF_DIR"
  chmod 755 "$DATA_DIR" "${DATA_DIR}/workspaces"

  local token_file="${CONF_DIR}/token"
  if [ ! -s "$token_file" ]; then
    openssl rand -hex 32 > "$token_file"
  fi
  chmod 600 "$token_file"

  local key_file="${CONF_DIR}/tunnel_ed25519"
  if [ ! -s "$key_file" ]; then
    ssh-keygen -t ed25519 -N "" -C "aura-sandbox-tunnel" -f "$key_file" >/dev/null
  fi
  chmod 600 "$key_file"
  chmod 644 "${key_file}.pub"

  local nologin_shell="/sbin/nologin"
  if [ ! -x "$nologin_shell" ] && [ -x /usr/sbin/nologin ]; then
    nologin_shell="/usr/sbin/nologin"
  fi

  if id -u "$TUNNEL_USER" >/dev/null 2>&1; then
    usermod -s "$nologin_shell" "$TUNNEL_USER" >/dev/null 2>&1 || true
  else
    useradd -m -s "$nologin_shell" "$TUNNEL_USER"
  fi
  passwd -l "$TUNNEL_USER" >/dev/null 2>&1 || true

  local home_dir
  home_dir="$(getent passwd "$TUNNEL_USER" | cut -d: -f6)"
  [ -n "$home_dir" ] || die "Could not determine home directory for ${TUNNEL_USER}"
  mkdir -p "${home_dir}/.ssh"
  chmod 700 "${home_dir}/.ssh"

  local pub_key
  pub_key="$(cat "${key_file}.pub")"
  printf 'restrict,port-forwarding,permitopen="%s" %s\n' "$DAEMON_ADDR" "$pub_key" > "${home_dir}/.ssh/authorized_keys"
  chmod 600 "${home_dir}/.ssh/authorized_keys"
  chown -R "${TUNNEL_USER}:${TUNNEL_USER}" "${home_dir}/.ssh"
}

configure_sshd() {
  mkdir -p /etc/ssh/sshd_config.d
  if [ -f /etc/ssh/sshd_config ] && ! grep -Eq '^[[:space:]]*Include[[:space:]]+/etc/ssh/sshd_config\.d/\*\.conf' /etc/ssh/sshd_config; then
    printf '\nInclude /etc/ssh/sshd_config.d/*.conf\n' >> /etc/ssh/sshd_config
  fi

  cat > "$SSHD_DROPIN" <<EOF
Match User ${TUNNEL_USER}
    AllowTcpForwarding local
    PermitOpen ${DAEMON_ADDR}
    X11Forwarding no
    AllowAgentForwarding no
    PermitTTY no
    ForceCommand /bin/false
    PasswordAuthentication no
    PubkeyAuthentication yes
EOF
  chmod 644 "$SSHD_DROPIN"

  sshd -t || die "sshd configuration validation failed; inspect ${SSHD_DROPIN}"
  if systemctl is-active --quiet ssh; then
    systemctl reload ssh
  elif systemctl is-active --quiet sshd; then
    systemctl reload sshd
  else
    systemctl restart ssh 2>/dev/null || systemctl restart sshd
  fi
}

configure_sandbox_network() {
  log "Configuring isolated sandbox bridge (aura-sandbox-net) & iptables firewall..."
  cat > "$NET_SCRIPT" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail

NET_NAME="aura-sandbox-net"
BRIDGE_NAME="br-aura-sb"
FWD_CHAIN="AURA-SANDBOX-FWD"
IN_CHAIN="AURA-SANDBOX-IN"

if ! docker network inspect "$NET_NAME" >/dev/null 2>&1; then
  docker network create \
    --driver bridge \
    --opt "com.docker.network.bridge.name=${BRIDGE_NAME}" \
    "$NET_NAME" >/dev/null
fi

if command -v iptables >/dev/null 2>&1; then
  iptables -N "$FWD_CHAIN" 2>/dev/null || true
  iptables -F "$FWD_CHAIN"
  iptables -A "$FWD_CHAIN" -m conntrack --ctstate ESTABLISHED,RELATED -j RETURN
  # Block loopback, RFC1918 private networks, CGNAT, link-local, and cloud metadata (169.254.169.254)
  iptables -A "$FWD_CHAIN" -d 127.0.0.0/8 -j DROP
  iptables -A "$FWD_CHAIN" -d 10.0.0.0/8 -j DROP
  iptables -A "$FWD_CHAIN" -d 172.16.0.0/12 -j DROP
  iptables -A "$FWD_CHAIN" -d 192.168.0.0/16 -j DROP
  iptables -A "$FWD_CHAIN" -d 169.254.169.254/32 -j DROP
  iptables -A "$FWD_CHAIN" -d 169.254.0.0/16 -j DROP
  iptables -A "$FWD_CHAIN" -d 100.64.0.0/10 -j DROP
  iptables -A "$FWD_CHAIN" -d 224.0.0.0/4 -j DROP
  # Permit ONLY public outbound DNS (53) and HTTP/HTTPS (80/443)
  iptables -A "$FWD_CHAIN" -p udp --dport 53 -j RETURN
  iptables -A "$FWD_CHAIN" -p tcp --dport 53 -j RETURN
  iptables -A "$FWD_CHAIN" -p tcp --dport 80 -j RETURN
  iptables -A "$FWD_CHAIN" -p tcp --dport 443 -j RETURN
  iptables -A "$FWD_CHAIN" -j DROP

  iptables -N DOCKER-USER 2>/dev/null || true
  while iptables -D DOCKER-USER -i "$BRIDGE_NAME" -j "$FWD_CHAIN" 2>/dev/null; do :; done
  iptables -I DOCKER-USER 1 -i "$BRIDGE_NAME" -j "$FWD_CHAIN"

  # Block direct container-to-host access on the bridge interface
  iptables -N "$IN_CHAIN" 2>/dev/null || true
  iptables -F "$IN_CHAIN"
  iptables -A "$IN_CHAIN" -m conntrack --ctstate ESTABLISHED,RELATED -j ACCEPT
  iptables -A "$IN_CHAIN" -j DROP

  while iptables -D INPUT -i "$BRIDGE_NAME" -j "$IN_CHAIN" 2>/dev/null; do :; done
  iptables -I INPUT 1 -i "$BRIDGE_NAME" -j "$IN_CHAIN"
fi
EOF
  chmod 755 "$NET_SCRIPT"
  "$NET_SCRIPT"
}

install_systemd_service() {
  cat > "$SERVICE_FILE" <<EOF
[Unit]
Description=Aura Compute Sandbox Loopback Daemon
After=network-online.target docker.service
Requires=docker.service

[Service]
Type=simple
ExecStartPre=${NET_SCRIPT}
ExecStart=${BIN_PATH} --listen ${DAEMON_ADDR} --workspace-root ${DATA_DIR}/workspaces --image ${IMAGE_NAME} --token-file ${CONF_DIR}/token
Restart=always
RestartSec=3
NoNewPrivileges=yes
PrivateTmp=yes

[Install]
WantedBy=multi-user.target
EOF
  systemctl daemon-reload
  systemctl enable --now aura-sandboxd.service

  local token
  token="$(tr -d '[:space:]' < "${CONF_DIR}/token")"
  local attempt
  for attempt in $(seq 1 15); do
    if curl -fsS -H "Authorization: Bearer ${token}" "http://${DAEMON_ADDR}/health" >/dev/null 2>&1; then
      log "aura-sandboxd health check passed (attempt ${attempt})."
      return 0
    fi
    sleep 1
  done
  die "aura-sandboxd failed to pass /health check. Inspect: journalctl -u aura-sandboxd -n 50"
}

detect_ssh_port() {
  local p=""
  if [ -n "${SSH_CONNECTION:-}" ]; then
    p="$(awk '{print $4}' <<< "$SSH_CONNECTION" || true)"
  fi
  if ! [[ "$p" =~ ^[0-9]+$ ]] || [ "$p" -lt 1 ] || [ "$p" -gt 65535 ]; then
    local sshd_bin
    sshd_bin="$(command -v sshd || printf '/usr/sbin/sshd')"
    if [ -x "$sshd_bin" ]; then
      p="$("$sshd_bin" -T -C "user=root,host=localhost,addr=127.0.0.1" 2>/dev/null | awk '/^port / {print $2; exit}' || true)"
    fi
  fi
  if ! [[ "$p" =~ ^[0-9]+$ ]] || [ "$p" -lt 1 ] || [ "$p" -gt 65535 ]; then
    p="$(grep -h -E '^[[:space:]]*Port[[:space:]]+[0-9]+' /etc/ssh/sshd_config /etc/ssh/sshd_config.d/*.conf 2>/dev/null | awk '{print $2; exit}' || true)"
  fi
  if ! [[ "$p" =~ ^[0-9]+$ ]] || [ "$p" -lt 1 ] || [ "$p" -gt 65535 ]; then
    p="$(ss -tlnp 2>/dev/null | awk '/"sshd"/ { n = split($4, a, ":"); print a[n]; exit }' || true)"
  fi
  if ! [[ "$p" =~ ^[0-9]+$ ]] || [ "$p" -lt 1 ] || [ "$p" -gt 65535 ]; then
    p="22"
  fi
  printf '%s' "$p"
}

detect_public_ip() {
  local ip
  ip="$(curl -fsS -4 --max-time 5 https://api.ipify.org 2>/dev/null || curl -fsS -4 --max-time 5 https://ifconfig.me 2>/dev/null || true)"
  if [ -z "$ip" ]; then
    ip="$(hostname -I 2>/dev/null | awk '{print $1}' || true)"
  fi
  if [ -z "$ip" ]; then
    ip="<YOUR_VPS_IP>"
  fi
  printf '%s' "$ip"
}

print_pairing_output() {
  local public_ip ssh_port host_fp pairing_uri health_json
  public_ip="$(detect_public_ip)"
  ssh_port="$(detect_ssh_port)"
  host_fp=""
  if [ -f /etc/ssh/ssh_host_ed25519_key.pub ]; then
    host_fp="$(ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub -E sha256 | awk '{print $2}' | head -n1)"
  fi

  local token
  token="$(tr -d '[:space:]' < "${CONF_DIR}/token")"
  health_json="$(curl -fsS -H "Authorization: Bearer ${token}" "http://${DAEMON_ADDR}/health")"

  pairing_uri="$(PUBLIC_IP="$public_ip" SSH_PORT="$ssh_port" TUNNEL_USER="$TUNNEL_USER" DAEMON_PORT="$DAEMON_PORT" HOST_FP="$host_fp" CONF_DIR="$CONF_DIR" python3 - <<'PY'
import base64, gzip, os, urllib.parse

conf = os.environ["CONF_DIR"]
with open(os.path.join(conf, "token"), "r", encoding="utf-8") as f:
    token = f.read().strip()
with open(os.path.join(conf, "tunnel_ed25519"), "rb") as f:
    key_bytes = f.read()

kz = base64.urlsafe_b64encode(gzip.compress(key_bytes, compresslevel=9)).decode("ascii").rstrip("=")
params = {
    "h": os.environ["PUBLIC_IP"],
    "p": os.environ["SSH_PORT"],
    "u": os.environ["TUNNEL_USER"],
    "rp": os.environ["DAEMON_PORT"],
    "t": token,
    "kz": kz,
}
fp = os.environ.get("HOST_FP", "").strip()
if fp:
    params["fp"] = fp
print("aura-sandbox://v1?" + urllib.parse.urlencode(params))
PY
)"

  printf '\n========================================================================\n'
  printf '  Aura BYO-VPS Compute Sandbox Installed Successfully\n'
  printf '========================================================================\n'
  printf 'Health   : %s\n' "$health_json"
  printf 'SSH User : %s (nologin, PermitOpen=%s, Ed25519-only)\n' "$TUNNEL_USER" "$DAEMON_ADDR"
  printf '\nPairing URI (paste into Aura Settings -> Compute Sandbox):\n\n%s\n\n' "$pairing_uri"
  if command -v qrencode >/dev/null 2>&1; then
    printf 'Scan QR Code in Aura App:\n'
    qrencode -t ANSIUTF8 "$pairing_uri" || true
  fi
  printf '========================================================================\n'
}

main() {
  require_root
  local arch total_mem_kb src_dir
  arch="$(detect_arch)"
  total_mem_kb="$(awk '/^MemTotal:/ {print $2}' /proc/meminfo 2>/dev/null || echo 0)"
  log "Host arch=${arch}, RAM=$((total_mem_kb / 1024)) MiB"

  install_pkg_if_missing curl curl
  install_pkg_if_missing openssl openssl
  install_pkg_if_missing python3 python3
  install_pkg_if_missing zstd zstd || true
  install_pkg_if_missing qrencode qrencode || true

  ensure_docker
  try_setup_gvisor "$arch"
  src_dir="$(prepare_source_dir)"
  build_daemon "$src_dir" "$arch"
  build_runtime_image "$src_dir"
  configure_sandbox_network
  setup_credentials_and_tunnel_user
  configure_sshd
  install_systemd_service
  print_pairing_output
}

main "$@"
