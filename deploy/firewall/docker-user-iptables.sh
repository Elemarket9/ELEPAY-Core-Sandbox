#!/usr/bin/env bash
# Drop direct inbound traffic to Docker-published container ports except HTTPS (audit finding 6.2).
#
# Docker publishes ports by DNAT in its own iptables chains, which run before ufw/firewalld rules, so a
# mapping like "8080:8080" is reachable from the internet even when the host firewall "denies" 8080. The
# DOCKER-USER chain is the supported place for host policy: Docker evaluates it before its own forwarding
# rules and never rewrites it.
#
# This keeps a dedicated ELEPAY-EDGE chain, rebuilt on every run (idempotent), and makes DOCKER-USER jump to
# it for traffic arriving on the public interface:
#   - replies to connections the containers opened (RELATED,ESTABLISHED) are allowed;
#   - new connections whose ORIGINAL destination port was 443 are allowed (an nginx edge container);
#   - every other new inbound connection to any container is dropped.
# Loopback-published ports such as 127.0.0.1:8080 never cross this chain and stay reachable from the host.
#
# Usage (as root):  EXT_IF=eth0 deploy/firewall/docker-user-iptables.sh
# Persist with iptables-persistent (netfilter-persistent save) or a systemd unit that runs after docker.service.
set -euo pipefail

EXT_IF="${EXT_IF:-$(ip -o route get 1.1.1.1 2>/dev/null | awk '{for (i = 1; i < NF; i++) if ($i == "dev") print $(i + 1)}')}"
ALLOW_PORTS="${ALLOW_PORTS:-443}"   # space-separated; add 80 only if an ACME HTTP-01 challenge needs it

if [ -z "$EXT_IF" ]; then
  echo "Could not detect the public interface; set EXT_IF" >&2
  exit 1
fi

apply() {
  local ipt="$1"
  command -v "$ipt" >/dev/null 2>&1 || return 0
  "$ipt" -N DOCKER-USER 2>/dev/null || true
  "$ipt" -N ELEPAY-EDGE 2>/dev/null || true
  "$ipt" -F ELEPAY-EDGE

  "$ipt" -A ELEPAY-EDGE -m conntrack --ctstate RELATED,ESTABLISHED -j RETURN
  for port in $ALLOW_PORTS; do
    # DNAT has already rewritten --dport to the container port; match the host port the client dialled.
    "$ipt" -A ELEPAY-EDGE -p tcp -m conntrack --ctorigdstport "$port" --ctdir ORIGINAL -j RETURN
  done
  "$ipt" -A ELEPAY-EDGE -j DROP

  if ! "$ipt" -C DOCKER-USER -i "$EXT_IF" -j ELEPAY-EDGE 2>/dev/null; then
    "$ipt" -I DOCKER-USER 1 -i "$EXT_IF" -j ELEPAY-EDGE
  fi
}

# Backup egress: the postgres container's backup network may reach only the backup object store over HTTPS.
# BACKUP_EGRESS_CIDRS lists the store's address ranges (space-separated). Fails closed when unset unless
# ALLOW_UNRESTRICTED_BACKUP_EGRESS=true is explicitly passed.
BACKUP_SUBNET="${ELEPAY_BACKUP_SUBNET:-${BACKUP_SUBNET:-172.30.241.0/24}}"
BACKUP_SUBNET6="${ELEPAY_BACKUP_SUBNET6:-${BACKUP_SUBNET6:-}}"
BACKUP_EGRESS_CIDRS="${BACKUP_EGRESS_CIDRS:-}"
ALLOW_UNRESTRICTED_BACKUP_EGRESS="${ALLOW_UNRESTRICTED_BACKUP_EGRESS:-false}"

if [ -z "${BACKUP_EGRESS_CIDRS//[[:space:]]/}" ] && [ "$ALLOW_UNRESTRICTED_BACKUP_EGRESS" != "true" ]; then
  echo "ERROR: BACKUP_EGRESS_CIDRS is not set; refusing to leave backup egress unrestricted (set ALLOW_UNRESTRICTED_BACKUP_EGRESS=true to override)" >&2
  exit 1
fi

backup_egress() {
  local ipt="$1"
  local subnet="$2"
  local is_v6="$3"
  command -v "$ipt" >/dev/null 2>&1 || return 0
  [ -n "$subnet" ] || return 0
  "$ipt" -N ELEPAY-BACKUP 2>/dev/null || true
  "$ipt" -F ELEPAY-BACKUP
  "$ipt" -A ELEPAY-BACKUP -m conntrack --ctstate RELATED,ESTABLISHED -j RETURN
  "$ipt" -A ELEPAY-BACKUP -p udp --dport 53 -j RETURN
  "$ipt" -A ELEPAY-BACKUP -p tcp --dport 53 -j RETURN
  for cidr in $BACKUP_EGRESS_CIDRS; do
    if [ "$is_v6" -eq 1 ]; then
      [[ "$cidr" == *:* ]] || continue
    else
      [[ "$cidr" != *:* ]] || continue
    fi
    "$ipt" -A ELEPAY-BACKUP -d "$cidr" -p tcp --dport 443 -j RETURN
  done
  "$ipt" -A ELEPAY-BACKUP -j DROP
  if ! "$ipt" -C DOCKER-USER -s "$subnet" -o "$EXT_IF" -j ELEPAY-BACKUP 2>/dev/null; then
    "$ipt" -I DOCKER-USER 1 -s "$subnet" -o "$EXT_IF" -j ELEPAY-BACKUP
  fi
}

apply iptables
apply ip6tables
if [ -n "${BACKUP_EGRESS_CIDRS//[[:space:]]/}" ]; then
  if [[ "$BACKUP_SUBNET" == *:* ]]; then
    backup_egress ip6tables "$BACKUP_SUBNET" 1
  else
    backup_egress iptables "$BACKUP_SUBNET" 0
    if [ -n "$BACKUP_SUBNET6" ]; then
      backup_egress ip6tables "$BACKUP_SUBNET6" 1
    fi
  fi
  echo "DOCKER-USER: backups may reach only ${BACKUP_EGRESS_CIDRS} on tcp/443"
else
  echo "WARNING: ALLOW_UNRESTRICTED_BACKUP_EGRESS=true and BACKUP_EGRESS_CIDRS is not set; the backup network can reach any address" >&2
fi
echo "DOCKER-USER: only tcp/${ALLOW_PORTS// /,} may reach containers from ${EXT_IF}"
