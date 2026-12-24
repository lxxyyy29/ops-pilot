# ops-heal-agent (OpsPilot Remote Remediation Webhook)

Minimal Python 3 stdlib systemd service for allowlisted remote container restarts triggered ONLY after OpsPilot HITL approval.

- Copy `agent.py`, `apply-firewall.sh`, `config.example.json` (as `config.json` with your OpsPilot egress IP) to `/opt/ops-heal-agent/`.
- Generate a 64-hex token into `/opt/ops-heal-agent/token.env` (`chmod 600`):
  `printf 'HEAL_TOKEN=%s\n' "$(python3 -c 'import secrets; print(secrets.token_hex(32))')" > /opt/ops-heal-agent/token.env && chmod 600 /opt/ops-heal-agent/token.env`
- Install `ops-heal-agent.service` to `/etc/systemd/system/`, then `systemctl daemon-reload && systemctl enable --now ops-heal-agent`.
- Sync the token silently to OpsPilot `.env` as `OPS_HEAL_AGENT_TOKEN` and configure the project's `remediationWebhooks` entry with `authHeaderEnv = "X-Heal-Token:OPS_HEAL_AGENT_TOKEN"` and `bodyTemplate = '{"action":"restart","container":"<allowlisted-container>"}'`.
- Security note: if running on a bare IP without a domain/CA cert, HTTP traffic is unencrypted in transit; pair with firewall source-IP allowlisting and consider TLS (domain + Let's Encrypt) or SSH/WireGuard tunneling for production.
