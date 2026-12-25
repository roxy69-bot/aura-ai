#!/bin/bash
set -e
ROOT="$(pwd)"
mkdir -p app/src/main/java/com/aura/ai app/src/main/res/layout app/src/main/assets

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
cd "$ROOT"
mkdir -p app/src/main/assets/wllama
if [ -d /tmp/wll/package/esm ]; then
cp -r /tmp/wll/package/esm app/src/main/assets/wllama/esm
else
cp -r /tmp/wll/package/dist app/src/main/assets/wllama/esm
fi

cat > settings.gradle << 'EOF'
pluginManagement {
repositories {
google()
mavenCentral()
gradlePluginPortal()
}
}
dependencyResolutionManagement {
repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
repositories {
google()
mavenCentral()
}
}
rootProject.name = "AuraAI"
include ':app'
EOF

cat > build.gradle << 'EOF'
plugins {
id 'com.android.application' version '8.5.2' apply false
}
EOF

cat > gradle.properties << 'EOF'
org.gradle.jvmargs=-Xmx2048m
android.useAndroidX=true
EOF

cat > app/build.gradle << 'EOF'
plugins {
id 'com.android.application'
}
android {
namespace 'com.aura.ai'
compileSdk 34
defaultConfig {
applicationId "com.aura.ai"
minSdk 24
targetSdk 34
versionCode 1
versionName "1.0"
}
compileOptions {
sourceCompatibility JavaVersion.VERSION_17
targetCompatibility JavaVersion.VERSION_17
}
packaging {
resources {
excludes += ['META-INF/DEPENDENCIES', 'META-INF/LICENSE', 'META-INF/LICENSE.txt', 'META-INF/NOTICE', 'META-INF/NOTICE.txt']
}
jniLibs {
pickFirsts += ['**/libc++_shared.so', '**/libjnidispatch.so']
}
}
}
dependencies {
implementation 'androidx.appcompat:appcompat:1.6.1'
implementation 'androidx.security:security-crypto:1.1.0-alpha06'
implementation 'org.tensorflow:tensorflow-lite:2.14.0'
implementation 'com.alphacephei:vosk-android:0.3.47'
implementation 'net.java.dev.jna:jna:5.13.0@aar'
}
EOF

cat > app/src/main/AndroidManifest.xml << 'EOF'
<?xml version="1.0" encoding="utf-8"?>
<manifest xmlns:android="http://schemas.android.com/apk/res/android">
<uses-permission android:name="android.permission.INTERNET"/>
<uses-permission android:name="android.permission.RECORD_AUDIO"/>
<application
android:allowBackup="false"
android:fullBackupContent="false"
android:usesCleartextTraffic="false"
android:label="Aura AI"
android:theme="@android:style/Theme.Material.NoActionBar"
android:hardwareAccelerated="true">
<activity android:name=".MainActivity" android:exported="true" android:configChanges="orientation|screenSize|keyboardHidden">
<intent-filter>
<action android:name="android.intent.action.MAIN"/>
<category android:name="android.intent.category.LAUNCHER"/>
</intent-filter>
</activity>
</application>
</manifest>
gradle :app:assembleDebug
