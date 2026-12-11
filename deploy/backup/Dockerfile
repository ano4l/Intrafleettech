# The backup job (progress.md P6-3). Built on the database's own image, so pg_dump and pg_restore always match
# the server; adds age (encryption) and rclone (upload to any object storage).
FROM timescale/timescaledb:2.32.2-pg17
RUN apk add --no-cache age rclone
# The destination comes from environment variables (RCLONE_CONFIG_OFFSITE_...); an empty file keeps rclone quiet.
RUN mkdir -p /etc/rclone && touch /etc/rclone/rclone.conf
ENV RCLONE_CONFIG=/etc/rclone/rclone.conf
COPY backup.sh /usr/local/bin/backup
RUN chmod 0755 /usr/local/bin/backup
VOLUME /backups
ENTRYPOINT ["/usr/local/bin/backup"]
CMD ["schedule"]
