FROM mysql:8.4
COPY --chmod=0644 infrastructure/demo-data/mysql.sql /docker-entrypoint-initdb.d/10-data.sql
COPY --chmod=0644 infrastructure/demo-data/mysql-readonly.sh /docker-entrypoint-initdb.d/20-readonly.sh
