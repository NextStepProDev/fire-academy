#!/usr/bin/env bash
#
# setup-origin-firewall.sh — installs origin-firewall.sh on the server and
# applies it.
#
# Run by the Deploy workflow on every deployment, next to setup-swap.sh, so a
# change to the rules or to the Cloudflare list in nginx.conf reaches the
# server with the next deploy. Safe to run again.
#
# Installs:  /usr/local/sbin/fa-origin-firewall.sh,
#            /etc/systemd/system/fa-origin-firewall.service (enabled),
#            /etc/fa-origin-firewall/cloudflare-v4.txt (from nginx.conf).
# Retires:   fa-cf-firewall, the hand-made predecessor (step 4).
#
# Usage: sudo bash setup-origin-firewall.sh <dir with origin-firewall.*> <nginx.conf>

set -euo pipefail

SRC="${1:?usage: setup-origin-firewall.sh <dir> <nginx.conf>}"
NGINX_CONF="${2:?usage: setup-origin-firewall.sh <dir> <nginx.conf>}"
RANGES_DIR="/etc/fa-origin-firewall"

if [[ "${EUID}" -ne 0 ]]; then
  echo "Needs root: sudo bash setup-origin-firewall.sh <dir> <nginx.conf>" >&2
  exit 1
fi

echo "==> Origin firewall: installing from ${SRC}"

# 1. The Cloudflare IPv4 ranges — the same list nginx trusts for the real
#    visitor address. IPv6 ranges are skipped: the ports are published on
#    IPv4 only (docker-compose.prod.yml).
#    A list too short keeps the previous file: the firewall would refuse it
#    anyway, but at the next boot it would have nothing to apply.
RANGES=$(sed -nE 's/^[[:space:]]*set_real_ip_from[[:space:]]+([0-9.]+\/[0-9]+);.*/\1/p' "${NGINX_CONF}")
COUNT=$(grep -c . <<<"${RANGES}" || true)
if (( COUNT < 10 )); then
  echo "ERROR: only ${COUNT} Cloudflare IPv4 ranges in ${NGINX_CONF} — firewall left as it was." >&2
  exit 1
fi
mkdir -p "${RANGES_DIR}"
printf '%s\n' "${RANGES}" > "${RANGES_DIR}/cloudflare-v4.txt.new"
mv "${RANGES_DIR}/cloudflare-v4.txt.new" "${RANGES_DIR}/cloudflare-v4.txt"

# 2. The script and the unit that re-applies it at every boot.
install -m 0755 "${SRC}/origin-firewall.sh" /usr/local/sbin/fa-origin-firewall.sh
install -m 0644 "${SRC}/origin-firewall.service" /etc/systemd/system/fa-origin-firewall.service
systemctl daemon-reload
systemctl enable fa-origin-firewall.service >/dev/null 2>&1

# 3. Apply now. The script itself refuses a broken list and changes nothing;
#    its reason goes to the journal, so show it here, in the deploy log.
if ! systemctl restart fa-origin-firewall.service; then
  journalctl -u fa-origin-firewall.service -n 5 --no-pager -o cat || true
  exit 1
fi
journalctl -u fa-origin-firewall.service -n 1 --no-pager -o cat || true

# 4. Retire the hand-made firewall of 2026-06-22, only now that the new one is
#    up — the ports are never open in between. The two cannot live together:
#    the old script starts with `iptables -F DOCKER-USER`, which would throw out
#    the jump to our chain after a reboot, and its own frozen Cloudflare list
#    would keep dropping a range added later to nginx.conf. The same old rules
#    are also saved in rules.v4, which netfilter-persistent loads at boot.
#    DOCKER-USER held nothing but that script's rules (checked on the server
#    2026-12-22), so it is replaced whole, in one atomic restore. The files go
#    last: if a step fails, the next deploy tries again. No-op on a new server.
OLD_UNIT="/etc/systemd/system/fa-cf-firewall.service"
OLD_SCRIPT="/usr/local/sbin/fa-cf-firewall.sh"
SAVED_RULES="/etc/iptables/rules.v4"
if [[ -e "${OLD_UNIT}" || -e "${OLD_SCRIPT}" ]]; then
  if [[ -e "${OLD_UNIT}" ]]; then
    systemctl disable --now fa-cf-firewall.service
  fi
  printf '%s\n' '*filter' ':DOCKER-USER - [0:0]' '-A DOCKER-USER -j FA-ORIGIN' 'COMMIT' \
    | iptables-restore --noflush
  if [[ -f "${SAVED_RULES}" ]]; then
    cp -p "${SAVED_RULES}" "${SAVED_RULES}.before-fa-origin"
    sed -i '/^-A DOCKER-USER /d' "${SAVED_RULES}"
  fi
  rm -f "${OLD_UNIT}" "${OLD_SCRIPT}" "${OLD_SCRIPT}".bak-*
  systemctl daemon-reload
  echo "==> Old fa-cf-firewall removed; DOCKER-USER now only jumps to FA-ORIGIN."
fi
