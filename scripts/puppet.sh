#!/usr/bin/env bash
# Drive the Puppet plugin on the local dev server: run scenario tests and control puppet players.
#
#   puppet.sh scenarios                     list the scenarios
#   puppet.sh run-all                       run every scenario (exit 1 if any fail)
#   puppet.sh run <name> [<name>...]        run some scenarios
#   puppet.sh cancel                        stop the scenarios running now
#   puppet.sh list                          puppets online
#   puppet.sh spawn <name> [world x y z]    connect a puppet, optionally somewhere
#   puppet.sh remove <name>                 disconnect it
#   puppet.sh do <name> <command...>        run a command as the puppet
#   puppet.sh say <name> <text...>          chat as the puppet
#   puppet.sh events <name>                 what the puppet was sent
#   puppet.sh page <name>                   the page it has open: values set and what can be clicked
#   puppet.sh click <name> <selector> [value]  click on its page, filling any captured value
#
# The server listens on 127.0.0.1:${PUPPET_PORT:-7790}. Results of the last run are also in
# run/scenario-results/latest.{json,xml}.
set -euo pipefail

BASE="http://127.0.0.1:${PUPPET_PORT:-7790}"

# Prints the reply; fails unless the server answered 200
call() {
    local method=$1 path=$2
    shift 2
    local body status
    body=$(mktemp)
    trap 'rm -f "$body"' RETURN
    status=$(curl -sS -o "$body" -w '%{http_code}' -X "$method" "$@" "$BASE$path") || {
        echo "The dev server isn't answering on $BASE. Is it running with the Puppet plugin loaded?" >&2
        exit 2
    }
    cat "$body"
    [[ $status == 200 ]]
}

encode() { python3 -c 'import sys, urllib.parse; print(urllib.parse.quote(sys.argv[1]))' "$1"; }

cmd=${1:-}
shift || true
case "$cmd" in
    scenarios) call GET /scenarios ;;
    run-all) call POST /scenarios/run --max-time 900 ;;
    run)
        [[ $# -gt 0 ]] || { echo "Name at least one scenario" >&2; exit 2; }
        query=""
        for name in "$@"; do query+="&name=$(encode "$name")"; done
        call POST "/scenarios/run?${query#&}" --max-time 900
        ;;
    cancel) call POST /scenarios/cancel ;;
    list) call GET /puppets ;;
    spawn)
        name=$1
        shift
        query=""
        if [[ $# -ge 4 ]]; then query="?world=$(encode "$1")&x=$2&y=$3&z=$4"; fi
        call POST "/puppets/$(encode "$name")/spawn$query"
        ;;
    remove) call POST "/puppets/$(encode "$1")/remove" ;;
    do) name=$1; shift; call POST "/puppets/$(encode "$name")/command" --data-binary "$*" ;;
    say) name=$1; shift; call POST "/puppets/$(encode "$name")/say" --data-binary "$*" ;;
    events) call GET "/puppets/$(encode "$1")/events" ;;
    page) call GET "/puppets/$(encode "$1")/page" ;;
    click) call POST "/puppets/$(encode "$1")/click?selector=$(encode "$2")" --data-binary "${3:-}" ;;
    *) sed -n '2,16p' "$0" | sed 's/^# \{0,1\}//'; exit 2 ;;
esac
