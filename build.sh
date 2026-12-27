#!/bin/bash
set -e
ROOT="$(pwd)"
mkdir -p app/src/main/java/com/aura/ai app/src/main/assets
mkdir -p app/src/main/res/drawable app/src/main/res/mipmap-anydpi app/src/main/res/mipmap-anydpi-v26

OWNER="${GITHUB_REPOSITORY_OWNER:-roxy69-bot}"

if [ ! -f model.tflite ]; then
curl -fL --retry 6 --retry-delay 3 --retry-all-errors -A "Mozilla/5.0" \
-o model.tflite "https://raw.githubusercontent.com/${OWNER}/my-ai-app/main/model.tflite" || \
curl -fL --retry 6 --retry-delay 3 --retry-all-errors -A "Mozilla/5.0" \
-o model.tflite "https://github.com/${OWNER}/my-ai-app/raw/main/model.tflite"
fi

# 1) Auto-fix MainActivity.java
python3 - << 'PYEOF'
import re
p = 'MainActivity.java'
s = open(p, encoding='utf-8').read()

s = re.sub(r'(?:android\.provider\.)?Settings\.ACTION_TTS_SETTINGS', '"com.android.settings.TTS_SETTINGS"', s)
s = re.sub(r'\bACTION_TTS_SETTINGS\b', '"com.android.settings.TTS_SETTINGS"', s)

pat = re.compile(r'(@JavascriptInterface\s*)?public void openTtsSettings\(\).*?private void downloadModelInternal\(\)\s*\{', re.DOTALL)
rep = '''@JavascriptInterface
public void openTtsSettings() {
runOnUiThread(() -> {
try { startActivity(new Intent("com.android.settings.TTS_SETTINGS")); }
catch (Exception ignored) {}
});
}
}

private void downloadModelInternal() {'''
s, n = pat.subn(rep, s)
s = s.replace('setReadTimeout(90000)', 'setReadTimeout(15000)')
s = s.replace('setConnectTimeout(30000)', 'setConnectTimeout(6000)')
print('MainActivity patches:', n, 'braces:', s.count('{') - s.count('}'))
open(p, 'w', encoding='utf-8').write(s)
PYEOF

# 2) Auto-fix index.html (Wllama pathConfig + search fallback)
python3 - << 'PYEOF'
import re
p = 'index.html'
s = open(p, encoding='utf-8').read()

s = re.sub(
r"new Wllama\(\s*\{.*?\}\s*\)",
"new Wllama({ default: './wllama/wllama.wasm' })",
s, flags=re.DOTALL
)

s = s.replace(
"let rag = getRag(text), src = '', finalText = '';",
"let rag = getRag(text), src = '', finalText = '', searchSnippets = '';"
)
s = s.replace("let searchSnippets = '';", "")
s = s.replace(
"} else finalText = 'Ошибка: ' + (e.message || e);",
"} else if (searchSnippets) { finalText = 'Результаты поиска:\\n' + searchSnippets; src = 'Поиск'; } else { finalText = 'Ошибка: ' + (e.message || e); }"
)
open(p, 'w', encoding='utf-8').write(s)
print('index.html patched, Wllama default:', "default: './wllama/wllama.wasm'" in s)
PYEOF

cp model.tflite app/src/main/assets/model.tflite
cp MainActivity.java app/src/main/java/com/aura/ai/MainActivity.java
cp index.html app/src/main/assets/index.html

# Vosk ru model into APK assets
if [ ! -d app/src/main/assets/vosk-ru/am ]; then
mkdir -p app/src/main/assets/vosk-ru
rm -f /tmp/vosk-ru.zip
curl -fL --retry 6 --retry-delay 3 --retry-all-errors -A "Mozilla/5.0" \
-o /tmp/vosk-ru.zip "https://alphacephei.com/vosk/models/vosk-model-small-ru-0.22.zip" || true
if [ -s /tmp/vosk-ru.zip ]; then
rm -rf /tmp/vosk-ru-ext
mkdir -p /tmp/vosk-ru-ext
unzip -q -o /tmp/vosk-ru.zip -d /tmp/vosk-ru-ext || true
if [ -d /tmp/vosk-ru-ext/vosk-model-small-ru-0.22 ]; then
cp -r /tmp/vosk-ru-ext/vosk-model-small-ru-0.22/* app/src/main/assets/vosk-ru/ || true
fi
fi
fi

# Wllama + wasm copy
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
WASM=$(find /tmp/wll/package -name "wllama.wasm" | head -n 1)
if [ -n "$WASM" ]; then
cp "$WASM" app/src/main/assets/wllama/wllama.wasm
fi

# Icons
cat > app/src/main/res/drawable/ic_aura_bg.xml << 'EOF'
<?xml version="1.0" encoding="utf-8"?>
<vector xmlns:android="http://schemas.android.com/apk/res/android"
xmlns:aapt="http://schemas.android.com/aapt"
android:width="108dp" android:height="108dp"
android:viewportWidth="108" android:viewportHeight="108">
<path android:pathData="M0,0 H108 V108 H0 Z">
<aapt:attr name="android:fillColor">
<gradient android:startX="0" android:startY="0" android:endX="108" android:endY="108" android:type="linear">
<item android:color="#FF7B2CBF" android:offset="0.0"/>
<item android:color="#FFA855F7" android:offset="0.55"/>
<item android:color="#FFD946EF" android:offset="1.0"/>
</gradient>
</aapt:attr>
</path>
</vector>
EOF

cat > app/src/main/res/drawable/ic_aura_fg.xml << 'EOF'
<?xml version="1.0" encoding="utf-8"?>
<vector xmlns:android="http://schemas.android.com/apk/res/android"
android:width="108dp" android:height="108dp"
android:viewportWidth="108" android:viewportHeight="108">
<path android:fillColor="#FFFFFFFF"
android:pathData="M54,24 Q56,50 80,54 Q56,58 54,84 Q52,58 28,54 Q52,50 54,24 Z"/>
<path android:fillColor="#CCFFFFFF"
android:pathData="M75,25 Q76,31 82,32 Q76,33 75,39 Q74,33 68,32 Q74,31 75,25 Z"/>
</vector>
EOF

cat > app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml << 'EOF'
<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
<background android:drawable="@drawable/ic_aura_bg"/>
<foreground android:drawable="@drawable/ic_aura_fg"/>
</adaptive-icon>
EOF

cat > app/src/main/res/mipmap-anydpi/ic_launcher.xml << 'EOF'
<?xml version="1.0" encoding="utf-8"?>
<vector xmlns:android="http://schemas.android.com/apk/res/android"
xmlns:aapt="http://schemas.android.com/aapt"
android:width="108dp" android:height="108dp"
android:viewportWidth="108" android:viewportHeight="108">
<path android:pathData="M34,10 H74 A24,24 0 0 1 98,34 V74 A24,24 0 0 1 74,98 H34 A24,24 0 0 1 10,74 V34 A24,24 0 0 1 34,10 Z">
<aapt:attr name="android:fillColor">
<gradient android:startX="10" android:startY="10" android:endX="98" android:endY="98" android:type="linear">
<item android:color="#FF7B2CBF" android:offset="0.0"/>
<item android:color="#FFA855F7" android:offset="0.55"/>
<item android:color="#FFD946EF" android:offset="1.0"/>
</gradient>
</aapt:attr>
</path>
<path android:fillColor="#FFFFFFFF"
android:pathData="M54,26 Q56,48 82,54 Q56,60 54,82 Q52,60 26,54 Q52,48 54,26 Z"/>
<path android:fillColor="#CCFFFFFF"
android:pathData="M76,26 Q77,33 84,34 Q77,35 76,42 Q75,35 68,34 Q75,33 76,26 Z"/>
</vector>
EOF

ls -la app/src/main/assets/wllama || true
ls -la app/src/main/assets/wllama/esm || true
wc -l MainActivity.java index.html build.sh

set +e
gradle :app:assembleDebug > /tmp/build.log 2>&1
CODE=$?
echo "=== COMPILER ERRORS ==="
grep -n -A 3 -E "error:|MainActivity\.java:[0-9]+" /tmp/build.log | head -n 50
echo "=== GRADLE EXIT=$CODE ==="
exit $CODE
