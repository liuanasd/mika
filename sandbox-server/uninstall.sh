#!/usr/bin/env bash
set -euo pipefail

TUNNEL_USER="aura-tunnel"
BIN_PATH="/usr/local/bin/aura-sandboxd"
CONF_DIR="/etc/aura-sandbox"
DATA_DIR="/var/lib/aura-sandbox"
IMAGE_NAME="aura-sandbox-py:3.11"
SERVICE_FILE="/etc/systemd/system/aura-sandboxd.service"
SSHD_DROPIN="/etc/ssh/sshd_config.d/99-aura-tunnel.conf"
NET_SCRIPT="/usr/local/bin/aura-sandbox-net.sh"
NET_NAME="aura-sandbox-net"
BRIDGE_NAME="br-aura-sb"
FWD_CHAIN="AURA-SANDBOX-FWD"
IN_CHAIN="AURA-SANDBOX-IN"

if [ "${EUID:-$(id -u)}" -ne 0 ]; then
  printf '[aura-sandbox][ERR] Please run as root (sudo bash uninstall.sh)\n' >&2
  exit 1
fi

printf '[aura-sandbox] Stopping aura-sandboxd service...\n'
systemctl disable --now aura-sandboxd.service 2>/dev/null || true
rm -f "$SERVICE_FILE"
systemctl daemon-reload || true

if command -v docker >/dev/null 2>&1; then
  printf '[aura-sandbox] Removing sandbox containers and image...\n'
  ids="$(docker ps -aq --filter 'name=^aura-sb-' || true)"
  if [ -n "$ids" ]; then
    # shellcheck disable=SC2086
    docker rm -f $ids >/dev/null 2>&1 || true
  fi
  docker rmi "$IMAGE_NAME" >/dev/null 2>&1 || true
  docker network rm "$NET_NAME" >/dev/null 2>&1 || true
fi

if command -v iptables >/dev/null 2>&1; then
  printf '[aura-sandbox] Cleaning sandbox iptables firewall rules...\n'
  while iptables -D DOCKER-USER -i "$BRIDGE_NAME" -j "$FWD_CHAIN" 2>/dev/null; do :; done
  while iptables -D INPUT -i "$BRIDGE_NAME" -j "$IN_CHAIN" 2>/dev/null; do :; done
  iptables -F "$FWD_CHAIN" 2>/dev/null || true
  iptables -X "$FWD_CHAIN" 2>/dev/null || true
  iptables -F "$IN_CHAIN" 2>/dev/null || true
  iptables -X "$IN_CHAIN" 2>/dev/null || true
fi

printf '[aura-sandbox] Removing SSH tunnel account and sshd drop-in...\n'
rm -f "$SSHD_DROPIN"
if command -v sshd >/dev/null 2>&1 && sshd -t >/dev/null 2>&1; then
  systemctl reload ssh 2>/dev/null || systemctl reload sshd 2>/dev/null || true
fi
if id -u "$TUNNEL_USER" >/dev/null 2>&1; then
  pkill -u "$TUNNEL_USER" 2>/dev/null || true
  userdel -r "$TUNNEL_USER" 2>/dev/null || userdel "$TUNNEL_USER" 2>/dev/null || true
fi

printf '[aura-sandbox] Removing daemon binary, config, and workspaces...\n'
rm -f "$BIN_PATH" "$NET_SCRIPT"
rm -rf "$CONF_DIR" "$DATA_DIR"

printf '[aura-sandbox] Uninstalled cleanly.\n'
