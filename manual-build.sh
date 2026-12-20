#!/usr/bin/env bash
# Manual APK build without Gradle network access (same approach as the
# Bilibili downloader project): curl deps + aapt2 + kotlinc + d8 +
# zipalign + apksigner. Normal path: ./gradlew assembleDebug.
# Requirements: JDK 17 (JAVA_HOME), Android SDK platform 35 +
# build-tools 35.0.0 (ANDROID_HOME), curl, zip.
# Output: build/manual/EarbudPopup-debug.apk
set -euo pipefail

cd "$(dirname "$0")"
: "${JAVA_HOME:?set JAVA_HOME to a JDK 17}"
: "${ANDROID_HOME:?set ANDROID_HOME to the Android SDK}"
export PATH="$JAVA_HOME/bin:$PATH"

BT="$ANDROID_HOME/build-tools/35.0.0"
ANDROID_JAR="$ANDROID_HOME/platforms/android-35/android.jar"
WORK="build/manual"
DEPS="$WORK/deps"
mkdir -p "$WORK" "$DEPS"

MAVEN="https://repo.maven.apache.org/maven2"
dl() {
  if [ ! -s "$DEPS/$2" ]; then
    echo "Downloading $2"
    curl -fsSL --retry 3 -o "$DEPS/$2" "$1"
  fi
}
dl "$MAVEN/org/jetbrains/kotlin/kotlin-stdlib/1.9.23/kotlin-stdlib-1.9.23.jar" kotlin-stdlib.jar
dl "$MAVEN/org/jetbrains/kotlin/kotlin-compiler-embeddable/1.9.23/kotlin-compiler-embeddable-1.9.23.jar" kotlin-compiler.jar
dl "$MAVEN/org/jetbrains/intellij/deps/trove4j/1.0.20200330/trove4j-1.0.20200330.jar" trove4j.jar
dl "$MAVEN/org/jetbrains/annotations/24.0.1/annotations-24.0.1.jar" annotations.jar

rm -rf "$WORK/compiled" "$WORK/gen" "$WORK/classes" "$WORK/dex" "$WORK/staging"
mkdir -p "$WORK/compiled" "$WORK/gen" "$WORK/classes" "$WORK/dex" "$WORK/staging"

"$BT/aapt2" compile --dir app/src/main/res -o "$WORK/compiled/app.zip"

sed 's|<manifest |<manifest package="com.dayue.earbudpopup" |' \
  app/src/main/AndroidManifest.xml > "$WORK/AndroidManifest.xml"

"$BT/aapt2" link \
  -o "$WORK/unsigned.apk" \
  -I "$ANDROID_JAR" \
  --manifest "$WORK/AndroidManifest.xml" \
  --java "$WORK/gen" \
  --min-sdk-version 26 \
  --target-sdk-version 35 \
  --version-code 22 \
  --version-name 2.0.2 \
  "$WORK/compiled/app.zip"

find "$WORK/gen" -name 'R.java' > "$WORK/r-sources.txt"
javac -cp "$ANDROID_JAR" -d "$WORK/classes" @"$WORK/r-sources.txt"

java -Xmx1024m \
  -cp "$DEPS/kotlin-compiler.jar:$DEPS/trove4j.jar:$DEPS/annotations.jar:$DEPS/kotlin-stdlib.jar" \
  org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -classpath "$ANDROID_JAR:$DEPS/kotlin-stdlib.jar:$WORK/classes" \
  -jvm-target 17 \
  -no-stdlib \
  -d "$WORK/classes" \
  app/src/main/java/com/dayue/earbudpopup/*.kt

jar cf "$WORK/app-classes.jar" -C "$WORK/classes" .
"$BT/d8" --lib "$ANDROID_JAR" --min-api 26 --output "$WORK/dex" \
  "$WORK/app-classes.jar" \
  "$DEPS/kotlin-stdlib.jar"

cp "$WORK/dex/classes.dex" "$WORK/staging/classes.dex"
cp "$WORK/unsigned.apk" "$WORK/packaged.apk"
(cd "$WORK/staging" && zip -q -r ../packaged.apk classes.dex)
"$BT/zipalign" -p -f 4 "$WORK/packaged.apk" "$WORK/aligned.apk"

# Fixed keystore shared with the Bilibili downloader so builds upgrade in place.
KEYSTORE="${BILI_KEYSTORE:-$HOME/workspace/tools/bili-debug.keystore}"
if [ ! -s "$KEYSTORE" ]; then
  KEYSTORE="$WORK/debug.keystore"
  if [ ! -s "$KEYSTORE" ]; then
    keytool -genkeypair -keystore "$KEYSTORE" \
      -storepass android -keypass android \
      -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
      -dname "CN=Android Debug,O=Android,C=US" > /dev/null 2>&1
  fi
fi
echo "Signing with: $KEYSTORE"
"$BT/apksigner" sign \
  --ks "$KEYSTORE" \
  --ks-pass pass:android --key-pass pass:android \
  --out "$WORK/EarbudPopup-debug.apk" \
  "$WORK/aligned.apk"
"$BT/apksigner" verify --verbose "$WORK/EarbudPopup-debug.apk"
echo "Built: $WORK/EarbudPopup-debug.apk"
ls -lh "$WORK/EarbudPopup-debug.apk"
