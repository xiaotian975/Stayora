#!/bin/sh
(
    set -eu

    # Keep locally configured passwords safe to insert as SQL literals.
    case "$STAYORA_DB_PASSWORD" in
        ''|*[!A-Za-z0-9_.-]*)
            echo 'STAYORA_DB_PASSWORD must use letters, digits, dots, underscores or hyphens.' >&2
            exit 1
            ;;
    esac

    for service in user hotel reserve pay marketing task; do
        schema="${service}_db"
        MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql --protocol=socket --user=root <<SQL
CREATE DATABASE IF NOT EXISTS \`$schema\` CHARACTER SET utf8mb4;
CREATE USER IF NOT EXISTS '$schema'@'%' IDENTIFIED BY '$STAYORA_DB_PASSWORD';
GRANT ALL PRIVILEGES ON \`$schema\`.* TO '$schema'@'%';
SQL
    done
)
