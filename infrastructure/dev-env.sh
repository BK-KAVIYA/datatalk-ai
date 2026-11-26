#!/usr/bin/env sh
set -eu
cd "$(dirname "$0")/.."
if [ -e .env ]; then
  printf '%s\n' 'Using the existing .env file.'
  exit 0
fi
umask 077
(
  set -C
  while IFS= read -r line; do
    case "$line" in
      JWT_SECRET=|CREDENTIAL_ENCRYPTION_KEY=)
        printf '%s%s\n' "$line" "$(openssl rand -base64 32)"
        ;;
      MCP_SERVICE_CREDENTIAL=|INITIAL_ADMIN_SETUP_TOKEN=|APP_MONGO_ROOT_PASSWORD=|APP_MONGO_PASSWORD=|DEMO_MYSQL_ROOT_PASSWORD=|DEMO_DB_READ_PASSWORD=|DEMO_MONGO_ROOT_PASSWORD=|GRAFANA_ADMIN_PASSWORD=)
        printf '%s%s\n' "$line" "$(openssl rand -hex 32)"
        ;;
      *) printf '%s\n' "$line" ;;
    esac
  done < .env.example > .env
)
printf '%s\n' 'Created .env. Read INITIAL_ADMIN_SETUP_TOKEN from the file during setup.'
