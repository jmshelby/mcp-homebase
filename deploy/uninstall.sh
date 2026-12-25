#!/bin/bash
# Removes mcp-homebase. Settings, secrets and sign-ins stay unless you add --all.
set -euo pipefail
[ "$(id -u)" = 0 ] || { echo "Run this with sudo." >&2; exit 1; }
systemctl disable -q --now mcp-homebase-health.timer mcp-homebase.service 2>/dev/null || true
rm -f /etc/systemd/system/mcp-homebase{.service,-health.service,-health.timer} /usr/local/bin/homebase
rm -rf /etc/systemd/system/mcp-homebase.service.d /opt/mcp-homebase
systemctl daemon-reload
if [ "${1:-}" = --all ]; then
  rm -rf /etc/mcp-homebase /var/lib/mcp-homebase
  if id mcp-homebase >/dev/null 2>&1; then userdel mcp-homebase; fi
  echo "Removed, including settings, secrets and sign-ins."
else
  echo "Removed. Settings are still in /etc/mcp-homebase, and sign-ins in /var/lib/mcp-homebase."
fi
