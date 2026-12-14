#!/bin/sh
# One-time setup of a fresh Debian 12 VM: Docker, 1 GB swap (for 1 GB machines),
# nightly backup. Run as root from the backend folder after copying it to /opt/vwatch/backend.
set -eu
if ! command -v docker >/dev/null; then
  apt-get update -q
  apt-get install -y -q ca-certificates curl
  curl -fsSL https://get.docker.com | sh
fi
if ! swapon --show | grep -q /swapfile; then
  fallocate -l 1G /swapfile && chmod 600 /swapfile && mkswap /swapfile && swapon /swapfile
  echo '/swapfile none swap sw 0 0' >> /etc/fstab
fi
echo '15 3 * * * root cd /opt/vwatch/backend && sh deploy/backup.sh >/var/log/vwatch-backup.log 2>&1' > /etc/cron.d/vwatch-backup
