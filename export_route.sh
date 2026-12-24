#!/bin/bash
# Export one route (the route row plus its stops) to a SQL file.
ROUTE_ID=${1:-1258}
DB=meandr
OUT="route_${ROUTE_ID}.sql"

read -s -p "MySQL password for admin_user: " MYSQL_PWD; echo
export MYSQL_PWD

DUMP_OPTS="--no-create-info --complete-insert --skip-extended-insert --skip-comments --skip-add-locks --skip-triggers"

{
  echo "-- route ${ROUTE_ID} exported $(date)"
  mysqldump -u admin_user $DUMP_OPTS --replace $DB user_routes --where="id=${ROUTE_ID}"
  echo "DELETE FROM route_stops WHERE route_id=${ROUTE_ID};"
  mysqldump -u admin_user $DUMP_OPTS $DB route_stops --where="route_id=${ROUTE_ID}"
} > "$OUT"

unset MYSQL_PWD
echo "Wrote $OUT ($(grep -c '^INSERT\|^REPLACE' "$OUT") rows)"
