#!/bin/sh
# Starts Swarm as an ordinary user, who can only write to /data.
set -eu
set -- java -Xmx"${SWARM_MEMORY:-512m}" -XX:+UseSerialGC -XX:+ExitOnOutOfMemoryError \
    -Dfile.encoding=UTF-8 -Djna.library.path=/app/native -cp '/app/lib/*' app.swarm.server.MainKt
[ "$(id -u)" = 0 ] || exec "$@"
find "$SWARM_DATA" \( ! -user "$UID" -o ! -group "$GID" \) -exec chown -h "$UID:$GID" {} +
HOME=/tmp exec setpriv --reuid "$UID" --regid "$GID" --clear-groups --no-new-privs "$@"
