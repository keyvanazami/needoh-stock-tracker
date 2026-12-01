#!/bin/bash
# Runs on the VM at first boot. Installs a JRE and prepares /opt/xchg.
# The jar, the roster and the unit file are copied up afterwards by deploy.sh.
set -euo pipefail
export DEBIAN_FRONTEND=noninteractive
apt-get update -qq
apt-get install -y -qq openjdk-17-jre-headless
id -u xchg >/dev/null 2>&1 || useradd --system --home /opt/xchg --shell /usr/sbin/nologin xchg
mkdir -p /opt/xchg
chown xchg:xchg /opt/xchg
