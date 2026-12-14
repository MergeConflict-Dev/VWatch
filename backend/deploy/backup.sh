#!/bin/sh
# Nightly database backup, kept 14 days. Run from cron in the backend folder:
#   15 3 * * * cd /opt/vwatch/backend && sh deploy/backup.sh
set -eu
mkdir -p backups
docker compose exec -T db pg_dump -U vwatch -d vwatch | gzip > "backups/vwatch-$(date -u +%Y%m%d).sql.gz"
find backups -name 'vwatch-*.sql.gz' -mtime +14 -delete
