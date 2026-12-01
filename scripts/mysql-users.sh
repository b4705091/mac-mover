#!/bin/bash
# Print the local MySQL server's accounts as SQL for a newer server (8.4 LTS).
#   scripts/mysql-users.sh [login-path] > ~/mac-mover-dumps/mysql-<date>/accounts.sql
# Connects with `mysql --login-path=<login-path>` (default mover_dump), or with $MYSQL when set.
# Skips root and MySQL's own accounts. Passwords move as hashes (hex), never in plain text.
# Accounts on mysql_native_password, which 8.4 does not load, come out as `-- NEW PASSWORD:`
# comment lines; their names also go to stderr so the user can recreate them.
# SET_USER_ID, gone in 8.4, becomes its replacements SET_ANY_DEFINER, ALLOW_NONEXISTENT_DEFINER.
set -euo pipefail
read -r -a SQL <<< "${MYSQL:-mysql --login-path=${1:-mover_dump}}"
q() { "${SQL[@]}" -N -B "$@" </dev/null; }

echo "-- MySQL accounts from $(q -e 'SELECT VERSION()'), $(date +%F)"
q -e "SELECT CONCAT(QUOTE(user),'@',QUOTE(host)), plugin FROM mysql.user
      WHERE user NOT IN ('root','mover_dump') AND user NOT LIKE 'mysql.%' AND user <> ''
      ORDER BY user, host" |
while IFS=$'\t' read -r acct plugin; do
  if [ "$plugin" = mysql_native_password ]; then
    echo "needs a new password on 8.4: $acct" >&2
    echo "-- NEW PASSWORD: CREATE USER $acct IDENTIFIED BY '<new password>';"
    q -e "SHOW GRANTS FOR $acct" | sed 's/^/-- NEW PASSWORD: /; s/$/;/'
  else
    q -e "SET print_identified_with_as_hex=ON; SHOW CREATE USER $acct" | sed 's/$/;/'
    q -e "SHOW GRANTS FOR $acct" | perl -pe 's/\bSET_USER_ID\b/SET_ANY_DEFINER,ALLOW_NONEXISTENT_DEFINER/; s/$/;/'
  fi
done
