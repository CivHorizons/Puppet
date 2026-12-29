#!/usr/bin/env bash
# Drive the Puppet plugin on the local dev server: run scenario tests and control puppet players.
#
#   puppet.sh scenarios                     list the scenarios
#   puppet.sh run-all [options]             run every scenario (exit 1 if any fail)
#   puppet.sh run [<name>...] [options]     run the scenarios named, or picked by the options
#       --suite <suite>      a suite's scenarios, by its name (SentryAlert) or class
#       --match <pattern>    scenarios whose name matches: a glob with * and ?, or else any part of it
#       --failed             the ones that failed in the last run
#       --repeat <n>         run them n times over and report which only sometimes pass
#       --parallel <n>       run up to n at once (1 to 16)
#   puppet.sh reload                        load recompiled scenarios without restarting the server
#   puppet.sh watch [--parallel <n>]        rerun the suites that change each time the scenarios are recompiled
#   puppet.sh cancel                        stop the scenarios running now
#   puppet.sh list                          puppets online
#   puppet.sh spawn <name> [world x y z]    connect a puppet, optionally somewhere
#   puppet.sh remove <name>                 disconnect it
#   puppet.sh do <name> <command...>        run a command as the puppet
#   puppet.sh say <name> <text...>          chat as the puppet
#   puppet.sh events <name>                 what the puppet was sent
#   puppet.sh page <name>                   the page it has open: values set and what can be clicked
#   puppet.sh huds <name>                   the custom HUDs on its screen, and the values set on them
#   puppet.sh map <name>                    the markers on its map, and how much of the map is drawn
#   puppet.sh click <name> <selector> [value]  click on its page, filling any captured value
#
# Needs only bash and curl 7.87 or later. The server listens on 127.0.0.1:${PUPPET_PORT:-7790}. Results of the last
# run are also in run/scenario-results/: latest.{json,xml}, and a file per failure in failures/.
set -euo pipefail

BASE="http://127.0.0.1:${PUPPET_PORT:-7790}"

# Prints the reply as it arrives; fails unless the server answered 200
call() {
    local method=$1 path=$2
    shift 2
    local status
    exec 3>&1
    status=$(curl -sS -N -o >(cat >&3) -w '%{http_code}' -X "$method" "$@" "$BASE$path") || {
        echo "The dev server isn't answering on $BASE. Is it running with the Puppet plugin loaded?" >&2
        exit 2
    }
    exec 3>&-
    [[ $status == 200 ]]
}

# The run options, as curl --url-query arguments; the rest are scenario names
run_query() {
    query=()
    while [[ $# -gt 0 ]]; do
        case "$1" in
            --suite) query+=(--url-query "suite=$2"); shift 2 ;;
            --match) query+=(--url-query "match=$2"); shift 2 ;;
            --failed) query+=(--url-query "failed=true"); shift ;;
            --repeat) query+=(--url-query "repeat=$2"); shift 2 ;;
            --parallel) query+=(--url-query "parallel=$2"); shift 2 ;;
            --*) echo "Unknown option $1" >&2; exit 2 ;;
            *) query+=(--url-query "name=$1"); shift ;;
        esac
    done
}

usage() { sed -n '2,25p' "$0" | sed 's/^# \{0,1\}//'; exit 2; }

cmd=${1:-}
shift || true
case "$cmd" in
    scenarios) call GET /scenarios ;;
    run-all) run_query "$@"; call POST /scenarios/run "${query[@]}" ;;
    run)
        [[ $# -gt 0 ]] || { echo "Name a scenario, or pick some with --suite, --match or --failed" >&2; exit 2; }
        run_query "$@"
        call POST /scenarios/run "${query[@]}"
        ;;
    reload) call POST /scenarios/reload ;;
    watch) run_query "$@"; call GET /scenarios/watch "${query[@]}" ;;
    cancel) call POST /scenarios/cancel ;;
    list) call GET /puppets ;;
    spawn)
        name=$1
        shift
        where=()
        if [[ $# -ge 4 ]]; then
            where=(--url-query "world=$1" --url-query "x=$2" --url-query "y=$3" --url-query "z=$4")
        fi
        call POST "/puppets/$name/spawn" "${where[@]}"
        ;;
    remove) call POST "/puppets/$1/remove" ;;
    do) name=$1; shift; call POST "/puppets/$name/command" --data-binary "$*" ;;
    say) name=$1; shift; call POST "/puppets/$name/say" --data-binary "$*" ;;
    events) call GET "/puppets/$1/events" ;;
    page) call GET "/puppets/$1/page" ;;
    huds) call GET "/puppets/$1/huds" ;;
    map) call GET "/puppets/$1/map" ;;
    click) call POST "/puppets/$1/click" --url-query "selector=$2" --data-binary "${3:-}" ;;
    *) usage ;;
esac
