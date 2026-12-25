#!/bin/bash
set -e
ROOT="$(pwd)"
mkdir -p app/src/main/java/com/aura/ai app/src/main/assets

OWNER="${GITHUB_REPOSITORY_OWNER:-roxy69-bot}"
if [ ! -f model.tflite ]; then
curl -fL -o model.tflite "https://raw.githubusercontent.com/${OWNER}/my-ai-app/main/model.tflite"
fi

cp model.tflite app/src/main/assets/model.tflite
cp MainActivity.java app/src/main/java/com/aura/ai/MainActivity.java
cp index.html app/src/main/assets/index.html

mkdir -p /tmp/wll
cd /tmp/wll
npm pack @wllama/wllama
tar -xzf wllama-*.tgz
cd "$ROOT"
mkdir -p app/src/main/assets/wllama
if [ -d /tmp/wll/package/esm ]; then
cp -r /tmp/wll/package/esm app/src/main/assets/wllama/esm
else
cp -r /tmp/wll/package/dist app/src/main/assets/wllama/esm
fi

wc -l MainActivity.java index.html build.sh
tail -n 3 MainActivity.java

set +e
gradle :app:assembleDebug > /tmp/build.log 2>&1
CODE=$?
echo "=== COMPILER ERRORS ==="
grep -n -A 3 -E "error:|MainActivity\.java:[0-9]+" /tmp/build.log | head -n 50
echo "=== GRADLE EXIT=$CODE ==="
exit $CODE
