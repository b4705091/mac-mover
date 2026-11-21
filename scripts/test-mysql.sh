#!/bin/bash
# Rehearse the MySQL move in Docker: 8.0 -> 8.4 LTS, dumped by the read-only mover_dump account
# exactly as the inventory says, loaded as client/agent.md says. Needs Docker; pulls mysql:8.0/8.4.
set -uo pipefail
cd "$(dirname "$0")/.."
PASS=0; FAIL=0
ok() { echo "ok   - $1"; PASS=$((PASS+1)); }
bad() { echo "FAIL - $1"; FAIL=$((FAIL+1)); }
RP=$(openssl rand -hex 12); DP=$(openssl rand -hex 12)
WORK=$(mktemp -d)
cleanup() { docker rm -f mm-test80 mm-test84 >/dev/null 2>&1; rm -rf -- "${WORK:?}"; }
trap cleanup EXIT
cleanup; WORK=$(mktemp -d)
docker run -d --name mm-test80 -e MYSQL_ROOT_PASSWORD="$RP" mysql:8.0 >/dev/null
docker run -d --name mm-test84 -e MYSQL_ROOT_PASSWORD="$RP" mysql:8.4 >/dev/null
for c in mm-test80 mm-test84; do
  for _ in $(seq 1 90); do docker exec "$c" mysql -uroot -p"$RP" -e 'SELECT 1' >/dev/null 2>&1 && break; sleep 2; done
done
root80() { docker exec -i mm-test80 mysql -uroot -p"$RP" "$@" 2>/dev/null; }

root80 <<SQL
CREATE DATABASE app1; USE app1;
CREATE TABLE t (id INT PRIMARY KEY, s VARCHAR(20)); INSERT INTO t VALUES (1,'héllo'),(2,'x');
CREATE PROCEDURE p() SELECT COUNT(*) FROM t;
CREATE EVENT e ON SCHEDULE EVERY 1 DAY DO DELETE FROM t WHERE id < 0;
CREATE USER 'appuser'@'%' IDENTIFIED WITH caching_sha2_password BY 'pw-app-1';
GRANT SELECT, INSERT, EXECUTE ON app1.* TO 'appuser'@'%';
CREATE USER 'broad'@'localhost' IDENTIFIED BY 'pw-broad-2';
GRANT ALL PRIVILEGES ON *.* TO 'broad'@'localhost' WITH GRANT OPTION;
CREATE USER 'legacy'@'%' IDENTIFIED WITH mysql_native_password BY 'pw-leg-3';
GRANT SELECT ON app1.* TO 'legacy'@'%';
CREATE USER 'mover_dump'@'localhost' IDENTIFIED BY '$DP';
GRANT SELECT, SHOW VIEW, TRIGGER, EVENT, LOCK TABLES, PROCESS, RELOAD, SHOW DATABASES ON *.* TO 'mover_dump'@'localhost';
GRANT SELECT ON mysql.* TO 'mover_dump'@'localhost';
SQL

# Old Mac: as mover_dump, never root
DUMP="docker exec mm-test80 mysql -umover_dump -p$DP"
MYSQL="$DUMP" scripts/mysql-users.sh > "$WORK/users.sql" 2> "$WORK/users.err" \
  && ok "users dumped by mover_dump" || { bad "users dump"; cat "$WORK/users.err"; }
grep -q "needs a new password on 8.4: 'legacy'@'%'" "$WORK/users.err" && ok "native-password account named" || bad "native-password account named"
grep -q "AS 0x" "$WORK/users.sql" && ok "hashes written as hex" || bad "hashes as hex"
docker exec mm-test80 sh -c "mysqldump -umover_dump -p$DP --databases app1 --single-transaction --routines --triggers --events 2>/dev/null | gzip" \
  > "$WORK/data.sql.gz" && [ -s "$WORK/data.sql.gz" ] && ok "data dumped by mover_dump" || bad "data dump"

# New Mac: accounts first, then data
root84() { docker exec -i mm-test84 mysql -uroot -p"$RP" "$@" 2>&1 | grep -v 'Using a password'; }
OUT=$(root84 < "$WORK/users.sql"); [ -z "$OUT" ] && ok "accounts load into 8.4 without an error" || { bad "accounts load"; echo "$OUT"; }
OUT=$(gunzip -c "$WORK/data.sql.gz" | root84); [ -z "$OUT" ] && ok "data loads into 8.4" || { bad "data load"; echo "$OUT"; }
[ "$(docker exec mm-test84 mysql -uappuser -ppw-app-1 -h127.0.0.1 -N -e 'SELECT s FROM app1.t WHERE id=1; CALL app1.p()' 2>/dev/null | tr '\n' ' ')" = "héllo 2 " ] \
  && ok "app account logs in with its old password, reads data, runs a routine" || bad "app account on 8.4"
docker exec mm-test84 mysql -ubroad -ppw-broad-2 -N -e 'SELECT 1' >/dev/null 2>&1 && ok "ALL-privileges account logs in" || bad "ALL-privileges account"
root84 -N -e "SHOW GRANTS FOR 'broad'@'localhost'" | grep -q SET_ANY_DEFINER && ok "SET_USER_ID mapped to SET_ANY_DEFINER" || bad "SET_USER_ID mapping"
[ "$(root84 -N -e "SELECT COUNT(*) FROM mysql.user WHERE user='legacy'")" = 0 ] && ok "native-password account left for the user" || bad "legacy account skipped"
[ "$(root84 -N -e "SELECT COUNT(*) FROM information_schema.events WHERE event_schema='app1'")" = 1 ] && ok "event moved" || bad "event moved"

echo "---"
echo "$PASS passed, $FAIL failed"
[ $FAIL -eq 0 ]
