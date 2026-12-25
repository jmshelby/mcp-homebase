#!/bin/bash
# Installs or upgrades mcp-homebase as a systemd service. Safe to re-run.
#   sudo ./install.sh [path/to/homebase.jar]
# For Debian 12+ and Ubuntu 22.04+ on x86-64. Java comes along: the system's own
# Java is neither used nor changed.
set -euo pipefail

JDK_VERSION=27.0.1.1
JDK_URL=https://download.java.net/java/GA/jdk27.0.1.1/c3a705caf5044be8aa0b09e62be69b20/4/GPL/openjdk-27.0.1.1_linux-x64_bin.tar.gz
JDK_SHA256=82172b79a4e4a8546e2538c525b63e020f419922a5d30f9873bbb832ce95637b

ROOT=/opt/mcp-homebase
CONF=/etc/mcp-homebase
UNITS=/etc/systemd/system

fail() { echo "Error: $*" >&2; exit 1; }
[ "$(id -u)" = 0 ] || fail "run this with sudo"
[ "$(uname -m)" = x86_64 ] || fail "only x86-64 is supported"
command -v systemctl >/dev/null || fail "systemd is required"
command -v curl >/dev/null || fail "curl is required (apt install curl)"
cd "$(dirname "$0")"

jar=${1:-}
if [ -z "$jar" ]; then
  for candidate in ../homebase.jar ../target/homebase.jar; do
    if [ -f "$candidate" ]; then jar=$candidate; break; fi
  done
fi
[ -f "$jar" ] || fail "homebase.jar not found. Pass its path, or build it first"

tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

install -d -m 755 "$ROOT" "$ROOT/releases"
if [ ! -x "$ROOT/jdk-$JDK_VERSION/bin/java" ]; then
  echo "Downloading Java $JDK_VERSION"
  curl -fsSL --retry 3 -o "$tmp/jdk.tgz" "$JDK_URL"
  echo "$JDK_SHA256  $tmp/jdk.tgz" | sha256sum -c --quiet || fail "the Java download is not what was expected"
  mkdir "$tmp/jdk"
  tar xzf "$tmp/jdk.tgz" -C "$tmp/jdk" --strip-components=1 --no-same-owner
  mv "$tmp/jdk" "$ROOT/jdk-$JDK_VERSION"
  chmod 755 "$ROOT/jdk-$JDK_VERSION"
fi

id mcp-homebase >/dev/null 2>&1 || useradd --system --no-create-home --home-dir /nonexistent --shell /usr/sbin/nologin mcp-homebase

# A release is named after what is in it, so installing the same one is a no-op.
version=$("$ROOT/jdk-$JDK_VERSION/bin/java" -jar "$jar" version)
release="$version-$(sha256sum "$jar" | cut -c1-12)"
changed=no
if [ ! -f "$ROOT/releases/$release/homebase.jar" ]; then
  install -d -m 755 "$ROOT/releases/$release"
  install -m 644 "$jar" "$ROOT/releases/$release/homebase.jar"
fi

put() { # source, destination, mode: copy only when different
  if ! cmp -s "$1" "$2"; then install -D -m "$3" "$1" "$2"; changed=yes; fi
}
put homebase /usr/local/bin/homebase 755
for unit in mcp-homebase.service mcp-homebase-health.service mcp-homebase-health.timer; do
  put "systemd/$unit" "$UNITS/$unit" 644
done
install -d -m 750 -o root -g mcp-homebase "$CONF"
install -d -m 700 "$CONF/secrets"

point() { ln -sfn "$2" "$ROOT/$1.new"; mv -T "$ROOT/$1.new" "$ROOT/$1"; }
previous=$(readlink "$ROOT/current" 2>/dev/null || true)
if [ "$(readlink "$ROOT/jdk" 2>/dev/null || true)" != "jdk-$JDK_VERSION" ]; then point jdk "jdk-$JDK_VERSION"; changed=yes; fi
if [ "$previous" != "releases/$release" ]; then
  if [ -n "$previous" ]; then point previous "$previous"; fi
  point current "releases/$release"
  changed=yes
fi
homebase sync-secrets
systemctl daemon-reload

if [ ! -f "$CONF/config.edn" ]; then
  [ -f ../config.example.edn ] && install -m 640 -g mcp-homebase ../config.example.edn "$CONF/config.example.edn"
  cat <<EOF

Installed $version. To finish:
  1. sudo cp $CONF/config.example.edn $CONF/config.edn    and fill it in
  2. sudo homebase set-passphrase
  3. sudo homebase set-secret mail-password
  4. sudo homebase start
EOF
  exit 0
fi

systemctl enable -q mcp-homebase.service mcp-homebase-health.timer
if [ "$changed" = yes ] || ! systemctl is-active -q mcp-homebase; then
  systemctl restart mcp-homebase
fi
systemctl start mcp-homebase-health.timer
if homebase wait-ready; then
  echo "Running $version"
else
  journalctl -u mcp-homebase -n 15 --no-pager -o cat >&2 || true
  if [ -n "$previous" ] && [ "$previous" != "releases/$release" ]; then
    point current "$previous"
    systemctl restart mcp-homebase
    fail "$version did not start. Went back to ${previous#releases/}"
  fi
  fail "$version did not start"
fi

# Keep the current and previous releases only.
for dir in "$ROOT"/releases/*; do
  name="releases/${dir##*/}"
  case "$name" in
    "$(readlink "$ROOT/current")" | "$(readlink "$ROOT/previous" 2>/dev/null || true)") ;;
    *) rm -rf "$dir" ;;
  esac
done
