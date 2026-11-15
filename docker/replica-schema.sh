#!/usr/bin/env bash
# Builds the replica schema in the local replica (docker-compose.replica.yml). The postgres
# image runs this once, when the container first starts on an empty data directory.
#
# The migrations are run as Flyway runs them on the real replica: in version order, one transaction each,
# with cft_task_db as the default schema and the two placeholders filled in.
set -eo pipefail

run_sql() {
  psql --quiet --no-psqlrc -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" "$@"
}

run_sql --command 'create role reader' --command 'create schema cft_task_db'

find /replica-schema -name 'V*.sql' | sort --version-sort | while read -r migration; do
  echo "replica schema: $(basename "$migration")"
  sed -e "s/\${dbReplicaUserName}/$POSTGRES_USER/g" -e 's/${dbReaderUsername}/reader/g' "$migration" \
    | PGOPTIONS='-c search_path=cft_task_db,public' run_sql --single-transaction --file -
done
