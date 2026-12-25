#Рекомендуем приложение Gmail
Надежно, быстро и удобно
Открыть
(без темы)
A
Artem Ahmetov
кому: я
4 часа назадПодробнее...
#!/bin/bash
set -e
mkdir -p app/src/main/java/com/aura/ai app/src/main/assets
if [ ! -f model.tflite ]; then
curl -fL -o model.tflite https://raw.githubusercontent.com/roxy69-bot/my-ai-app/main/model.tflite
fi
cp model.tflite app/src/main/assets/model.tflite
cp MainActivity.java app/src/main/java/com/aura/ai/MainActivity.java
cp index.html app/src/main/assets/index.html
mkdir -p /tmp/wll
cd /tmp/wll
npm pack @wllama/wllama
tar -xzf wllama-*.tgz
cd "$OLDPWD"
mkdir -p app/src/main/assets/wllama
if [ -d /tmp/wll/package/esm ]; then
cp -r /tmp/wll/package/esm app/src/main/assets/wllama/esm
else
cp -r /tmp/wll/package/dist app/src/main/assets/wllama/esm
fi
gradle :app:assembleDebug
