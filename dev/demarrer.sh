#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

case "${1:-}" in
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
        echo "Usage: bash dev/demarrer.sh {broker|storage|main|worker}" >&2
        exit 1
        ;;
esac
