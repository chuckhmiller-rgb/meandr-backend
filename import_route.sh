#!/bin/bash
# Import a route file made by export_route.sh
FILE=${1:-route_1258.sql}
DB=meandr
HOST=${2:-localhost}     # use the server's address if importing remotely

read -s -p "MySQL password for admin_user: " MYSQL_PWD; echo
export MYSQL_PWD

mysql -h "$HOST" -u admin_user "$DB" < "$FILE" && echo "Imported $FILE into $DB on $HOST"
unset MYSQL_PWD
