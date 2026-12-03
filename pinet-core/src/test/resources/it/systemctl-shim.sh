#!/bin/sh
# Stand-in for systemctl in the integration sandbox, where systemd is not
# running. It understands just enough to run the ExecStartPre, ExecStart and
# ExecStopPost lines of a unit in /etc/systemd/system, so the real unit file
# the app installs is what gets exercised.
state=/run/systemctl-shim
mkdir -p $state
now=
args=
for a in "$@"; do
    case "$a" in
        --now) now=1 ;;
        -*) ;;
        *) args="$args $a" ;;
    esac
done
set -- $args
verb=${1:-}
unit=${2:-}
file=/etc/systemd/system/$unit

lines() { # lines KEY: the unit's values for KEY, without systemd's +/-/! prefixes
    sed -n "s/^$1=[-+!@:]*//p" "$file"
}
stop() {
    if [ -e "$state/$unit.pid" ]; then
        kill "$(cat "$state/$unit.pid")" 2>/dev/null
        rm -f "$state/$unit.pid"
        if [ -e "$file" ]; then lines ExecStopPost | while read -r c; do sh -c "$c" >/dev/null 2>&1; done; fi
    fi
    return 0
}
start() {
    [ -e "$file" ] || { echo "Unit $unit not found." >&2; return 5; }
    lines ExecStartPre > "$state/pre"
    while read -r c; do
        sh -c "$c" || { echo "Job for $unit failed: $c" >&2; return 1; }
    done < "$state/pre"
    setsid sh -c "exec $(lines ExecStart)" > "$state/$unit.log" 2>&1 < /dev/null &
    echo $! > "$state/$unit.pid"
    sleep 1
    kill -0 "$(cat "$state/$unit.pid")" 2>/dev/null || { echo "Job for $unit failed." >&2; cat "$state/$unit.log" >&2; return 1; }
}
case "$verb" in
    daemon-reload) ;;
    enable) [ -e "$file" ] || { echo "Unit $unit not found." >&2; exit 1; }
        touch "$state/$unit.enabled"; [ -z "$now" ] || { stop; start; } ;;
    disable) rm -f "$state/$unit.enabled"; [ -z "$now" ] || stop ;;
    start) [ -e "$state/$unit.pid" ] && kill -0 "$(cat "$state/$unit.pid")" 2>/dev/null || start ;;
    restart) stop; start ;;
    stop) stop ;;
    is-active) [ -e "$state/$unit.pid" ] && kill -0 "$(cat "$state/$unit.pid")" 2>/dev/null && echo active || { echo inactive; exit 3; } ;;
    is-enabled) [ -e "$state/$unit.enabled" ] && echo enabled || { echo disabled; exit 1; } ;;
    *) echo "systemctl shim: unsupported: $*" >&2; exit 1 ;;
esac
