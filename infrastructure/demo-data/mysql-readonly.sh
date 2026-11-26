#!/usr/bin/env bash
if [[ ! "${DEMO_DB_READ_PASSWORD:-}" =~ ^[[:xdigit:]]{32,128}$ ]]; then
  echo "Set DEMO_DB_READ_PASSWORD to a generated hexadecimal secret" >&2
  exit 1
fi
docker_process_sql --database=sales <<SQL
CREATE USER 'datatalk_reader'@'%' IDENTIFIED BY '${DEMO_DB_READ_PASSWORD}';
GRANT SELECT, SHOW VIEW ON sales.* TO 'datatalk_reader'@'%';
SQL
