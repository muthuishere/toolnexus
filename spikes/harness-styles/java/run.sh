#!/bin/sh
# Runs one spike: ./run.sh freehand|codemode|verify  (needs: java 21+, node, and the java port compiled by gradle)
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$HERE/../../..
CP="$ROOT/java/build/classes/java/main:$ROOT/java/build/resources/main:$(find ~/.gradle/caches/modules-2 -name '*.jar' \( -path '*modelcontextprotocol*' -o -path '*snakeyaml*' -o -path '*jackson*' -o -path '*json-schema-validator*' -o -path '*slf4j-api*' -o -path '*reactor-core*' -o -path '*/itu/*' -o -path '*reactive-streams*' \) | grep -v sources | tr '\n' ':')"
exec java -cp "$CP" "$HERE/Spikes.java" "$@"
