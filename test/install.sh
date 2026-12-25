#!/bin/bash
# Installs on this machine, checks it, and removes it again. Meant for CI.
set -euo pipefail
[ "${CI:-}" = true ] || { echo "This changes the machine it runs on. Set CI=true if that is fine."; exit 1; }
cd "$(dirname "$0")/.."

sudo deploy/install.sh
sudo sed -e 's/:preset :icloud .*/:host "127.0.0.1"/' /etc/mcp-homebase/config.example.edn \
  | sudo tee /etc/mcp-homebase/config.edn >/dev/null
echo "not a real password" | sudo homebase set-secret mail-password
echo "five random words for testing" | sudo homebase set-passphrase
sudo homebase start

echo "== answers, and asks for sign-in"
[ "$(curl -s -o /dev/null -w '%{http_code}' -X POST http://127.0.0.1:8420/mail/mcp)" = 401 ]

echo "== installing again changes nothing"
before=$(systemctl show -p MainPID --value mcp-homebase)
sudo deploy/install.sh
[ "$before" = "$(systemctl show -p MainPID --value mcp-homebase)" ]

echo "== comes back after a crash"
sudo kill -9 "$before"
sleep 7
sudo homebase wait-ready

echo "== the example proxy config is valid"
docker run --rm -v "$PWD/deploy/proxy/Caddyfile.example:/etc/caddy/Caddyfile:ro" caddy:2 \
  caddy validate --config /etc/caddy/Caddyfile

echo "== removes cleanly"
sudo deploy/uninstall.sh --all
[ ! -e /opt/mcp-homebase ] && [ ! -e /etc/mcp-homebase ] && [ ! -e /var/lib/mcp-homebase ]
echo "All good."
