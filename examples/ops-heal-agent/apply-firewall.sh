#!/usr/bin/env bash
set -euo pipefail

CONFIG_FILE="/opt/ops-heal-agent/config.json"
CHAIN="OPS_HEAL_443"

PORT="$(python3 -c 'import json; print(int(json.load(open("/opt/ops-heal-agent/config.json"))["listen_port"]))')"
readarray -t IPS < <(python3 -c 'import json
for ip in json.load(open("/opt/ops-heal-agent/config.json")).get("allowed_source_ips", []):
    ip = str(ip).strip()
    if ip:
        print(ip)
')

# Create or flush dedicated chain without touching SSH(22), HTTP(8080), or Docker chains.
if ! iptables -nL "$CHAIN" >/dev/null 2>&1; then
  iptables -N "$CHAIN"
fi
iptables -F "$CHAIN"

for ip in "${IPS[@]}"; do
  iptables -A "$CHAIN" -s "${ip}/32" -j ACCEPT
done
iptables -A "$CHAIN" -j DROP

if ! iptables -C INPUT -p tcp --dport "$PORT" -j "$CHAIN" >/dev/null 2>&1; then
  iptables -I INPUT 1 -p tcp --dport "$PORT" -j "$CHAIN"
fi

# Agent binds IPv4 only; block IPv6 port exposure defensively.
if command -v ip6tables >/dev/null 2>&1; then
  if ! ip6tables -C INPUT -p tcp --dport "$PORT" -j DROP >/dev/null 2>&1; then
    ip6tables -I INPUT 1 -p tcp --dport "$PORT" -j DROP
  fi
fi
