run_node() {
    local tag="$1"
    shift
    java "$@" 2>&1 | sed -u "s/^/[$tag] /"
}

run_node Node-8080 -jar target/toykv-1.0-SNAPSHOT.jar \
    8080 \
    http://localhost:8081 http://localhost:8082 &

run_node Node-8081 -jar target/toykv-1.0-SNAPSHOT.jar \
    8081 \
    http://localhost:8080 http://localhost:8082 &

run_node Node-8082 -jar target/toykv-1.0-SNAPSHOT.jar \
    8082 \
    http://localhost:8080 http://localhost:8081 &

wait
