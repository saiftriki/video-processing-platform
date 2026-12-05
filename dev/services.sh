#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

runtime_dir=runtime/services

credentials() {
    if [[ -z "${JMS_USERNAME:-}" ]]; then read -r -p "Artemis username: " JMS_USERNAME; fi
    if [[ -z "${JMS_PASSWORD:-}" ]]; then read -r -s -p "Artemis password: " JMS_PASSWORD; echo; fi
    export JMS_USERNAME JMS_PASSWORD
    if [[ ! -d data ]] || [[ -z "$(ls -A data)" ]]; then
        if [[ -z "${DEMO_USER1_USERNAME:-}" ]]; then read -r -p "First demo username: " DEMO_USER1_USERNAME; fi
        if [[ -z "${DEMO_USER1_PASSWORD:-}" ]]; then read -r -s -p "First demo password: " DEMO_USER1_PASSWORD; echo; fi
        if [[ -z "${DEMO_USER2_USERNAME:-}" ]]; then read -r -p "Second demo username: " DEMO_USER2_USERNAME; fi
        if [[ -z "${DEMO_USER2_PASSWORD:-}" ]]; then read -r -s -p "Second demo password: " DEMO_USER2_PASSWORD; echo; fi
        export DEMO_USER1_USERNAME DEMO_USER1_PASSWORD DEMO_USER2_USERNAME DEMO_USER2_PASSWORD
    fi
}

stop_service() {
    local name=$1 pid start actual file="$runtime_dir/$1.pid"
    [[ -f "$file" ]] || return 0
    read -r pid start < "$file"
    [[ "$pid" =~ ^[0-9]+$ && "$start" =~ ^[0-9]+$ ]] || { echo "Invalid PID file: $file" >&2; return 1; }
    if [[ ! -r "/proc/$pid/stat" ]]; then rm -f "$file"; return 0; fi
    actual=$(awk '{print $22}' "/proc/$pid/stat")
    [[ "$actual" == "$start" ]] || { echo "PID changed: $name; refusing to stop" >&2; return 1; }
    kill -TERM "$pid"
    for _ in {1..30}; do
        if [[ ! -r "/proc/$pid/stat" ]] || [[ $(awk '{print $3}' "/proc/$pid/stat") == Z ]]; then rm -f "$file"; return 0; fi
        sleep 1
    done
    echo "Timeout stopping $name" >&2
    return 1
}

stop_all() {
    local result=0
    for name in worker main storage broker; do stop_service "$name" || result=1; done
    return "$result"
}

start_service() {
    local name=$1 port=$2 pid start
    bash dev/services.sh "$name" 9>&- > "$runtime_dir/$name.log" 2>&1 &
    pid=$!
    start=$(awk '{print $22}' "/proc/$pid/stat")
    printf '%s %s\n' "$pid" "$start" > "$runtime_dir/$name.pid"
    if [[ "$port" != 0 ]]; then
        for _ in {1..45}; do
            kill -0 "$pid" 2>/dev/null || { echo "$name failed; see $runtime_dir/$name.log" >&2; return 1; }
            if (echo > "/dev/tcp/127.0.0.1/$port") 2>/dev/null; then echo "$name ready"; return 0; fi
            sleep 1
        done
        echo "$name did not become ready" >&2
        return 1
    fi
    sleep 2
    kill -0 "$pid" 2>/dev/null || { echo "$name failed; see $runtime_dir/$name.log" >&2; return 1; }
    echo "$name started"
}

case "${1:-}" in
    all|stop)
        mkdir -p "$runtime_dir"
        exec 9> "$runtime_dir/control.lock"
        flock -n 9 || { echo "Another operation is in progress" >&2; exit 1; }
        if [[ "$1" == stop ]]; then stop_all; exit $?; fi
        for name in broker storage main worker; do
            [[ ! -e "$runtime_dir/$name.pid" ]] || { echo "PID file exists for $name; run stop first" >&2; exit 1; }
        done
        for port in 61616 50052 50051 8080; do
            if (echo > "/dev/tcp/127.0.0.1/$port") 2>/dev/null; then echo "Port $port is already in use" >&2; exit 1; fi
        done
        credentials
        trap 'echo "Startup failed; stopping started services" >&2; stop_all || true' ERR INT TERM
        start_service broker 61616
        start_service storage 50052
        start_service main 8080
        start_service worker 0
        trap - ERR INT TERM
        echo "Open http://localhost:8080 (logs: $runtime_dir)"
        exit 0
        ;;
    broker)
        exec ./runtime/artemis/bin/artemis run
        ;;
    storage)
        exec java -jar storage-server/target/storage-server-0.1.0-SNAPSHOT.jar --config config/storage-server.properties
        ;;
    main|worker)
        if [[ -z "${JMS_USERNAME:-}" ]]; then read -r -p "Artemis username: " JMS_USERNAME; fi
        if [[ -z "${JMS_PASSWORD:-}" ]]; then read -r -s -p "Artemis password: " JMS_PASSWORD; echo; fi
        export JMS_USERNAME JMS_PASSWORD
        if [[ "$1" == main ]]; then
            if [[ ! -d data ]] || [[ -z "$(ls -A data)" ]]; then
                if [[ -z "${DEMO_USER1_USERNAME:-}" ]]; then read -r -p "First demo username: " DEMO_USER1_USERNAME; fi
                if [[ -z "${DEMO_USER1_PASSWORD:-}" ]]; then read -r -s -p "First demo password: " DEMO_USER1_PASSWORD; echo; fi
                if [[ -z "${DEMO_USER2_USERNAME:-}" ]]; then read -r -p "Second demo username: " DEMO_USER2_USERNAME; fi
                if [[ -z "${DEMO_USER2_PASSWORD:-}" ]]; then read -r -s -p "Second demo password: " DEMO_USER2_PASSWORD; echo; fi
                export DEMO_USER1_USERNAME DEMO_USER1_PASSWORD DEMO_USER2_USERNAME DEMO_USER2_PASSWORD
            fi
            exec java -jar main-server/target/main-server-0.1.0-SNAPSHOT.jar --config config/main-server.properties
        fi
        exec java -jar video-worker/target/video-worker-0.1.0-SNAPSHOT.jar --config config/worker-01.properties
        ;;
    *)
        echo "Usage: bash dev/services.sh {all|stop|broker|storage|main|worker}" >&2
        exit 1
        ;;
esac
