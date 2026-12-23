# PostgreSQL 18 with pgBackRest for continuous, encrypted, off-site backups and point-in-time restore.
ARG BASE_REGISTRY=docker.io/library
FROM ${BASE_REGISTRY}/postgres:18
RUN apt-get update \
 && apt-get install -y --no-install-recommends pgbackrest ca-certificates \
 && rm -rf /var/lib/apt/lists/* \
 && mkdir -p /var/log/pgbackrest /var/lib/pgbackrest /tmp/pgbackrest \
 && chown -R postgres:postgres /var/log/pgbackrest /var/lib/pgbackrest /tmp/pgbackrest
COPY backup/pgbackrest-entrypoint.sh /usr/local/bin/pgbackrest-entrypoint.sh
RUN chmod 0755 /usr/local/bin/pgbackrest-entrypoint.sh
ENTRYPOINT ["/usr/local/bin/pgbackrest-entrypoint.sh"]
CMD ["postgres"]
