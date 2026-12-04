#!/bin/sh
# `brb ...` is the server's program (stay-live), run as the unprivileged brb user even when called as root, as
# `docker exec -it fullbars-brb brb pair` is: what it writes in /data must stay the server's to rewrite.
if [ "$(id -u)" = 0 ]; then
  exec setpriv --reuid=brb --regid=brb --init-groups --inh-caps=+net_bind_service --ambient-caps=+net_bind_service -- /usr/local/bin/stay-live "$@"
fi
exec /usr/local/bin/stay-live "$@"
