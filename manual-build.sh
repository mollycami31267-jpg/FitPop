#!/usr/bin/env bash
# Manual APK build without Gradle (Gradle daemon loopback is
# broken on this VM). v2.1.0: Jetpack Compose 1.13 +
# Kyant0 Backdrop 2.0.2 liquid glass. Dependencies are listed
# in compose-deps.txt (resolved from Gradle module metadata,
# Android variants only) and cached in
# ~/workspace/tools/fitpop-compose-deps (curl from
# dl.google.com / Maven Central when missing).
# Pipeline: aapt2 compile app+AAR resources -> aapt2 link
# (extra packages for library R classes) -> kotlinc 2.4.21
# with Compose compiler plugin -> d8 multidex -> zipalign ->
# apksigner with the fixed shared keystore.
# Requirements: JDK 17 (JAVA_HOME), Android SDK platform 37 +
# build-tools 37.0.0 (ANDROID_HOME), curl, zip, python3.
# Output: build/manual/EarbudPopup-debug.apk
set -euo pipefail

cd "$(dirname "$0")"
: "${JAVA_HOME:?set JAVA_HOME to a JDK 17}"
: "${ANDROID_HOME:?set ANDROID_HOME to the Android SDK}"
export PATH="$JAVA_HOME/bin:$PATH"

BT="$ANDROID_HOME/build-tools/37.0.0"
ANDROID_JAR="$ANDROID_HOME/platforms/android-37/android.jar"
WORK="build/manual"
DEPS="$WORK/deps"
AARS="${FITPOP_DEPS_DIR:-$HOME/workspace/tools/fitpop-compose-deps}"
mkdir -p "$WORK" "$DEPS" "$AARS"

MAVEN="https://repo.maven.apache.org/maven2"
GOOGLE="https://dl.google.com/dl/android/maven2"
dl() { # url dest
  if [ ! -s "$2" ]; then
    echo "Downloading $(basename "$2")"
    curl -fsSL --retry 3 -o "$2" "$1"
  fi
}
dl "$MAVEN/org/jetbrains/kotlin/kotlin-compiler-embeddable/2.4.21/kotlin-compiler-embeddable-2.4.21.jar" "$DEPS/kotlin-compiler-2.4.21.jar"
dl "$MAVEN/org/jetbrains/kotlin/kotlin-compose-compiler-plugin-embeddable/2.4.21/kotlin-compose-compiler-plugin-embeddable-2.4.21.jar" "$DEPS/compose-compiler-2.4.21.jar"
dl "$MAVEN/org/jetbrains/intellij/deps/trove4j/1.0.20200330/trove4j-1.0.20200330.jar" "$DEPS/trove4j.jar"
dl "$MAVEN/org/jetbrains/annotations/24.0.1/annotations-24.0.1.jar" "$DEPS/annotations.jar"

# Fetch Compose/Backdrop AARs+JARs per compose-deps.txt
while read -r gav file; do
  [ -z "${gav:-}" ] && continue
  if [ ! -s "$AARS/$file" ]; then
    g="${gav%%:*}"; rest="${gav#*:}"; a="${rest%%:*}"; v="${rest##*:}"
    path="$(echo "$g" | tr . /)/$a/$v/$file"
    echo "Downloading $file"
    curl -fsSL --retry 3 -o "$AARS/$file" "$GOOGLE/$path" || \
      curl -fsSL --retry 3 -o "$AARS/$file" "$MAVEN/$path"
  fi
done < compose-deps.txt

rm -rf "$WORK/compiled" "$WORK/gen" "$WORK/classes" "$WORK/dex" \
  "$WORK/staging" "$WORK/aarx"
mkdir -p "$WORK/compiled" "$WORK/gen" "$WORK/classes" "$WORK/dex" \
  "$WORK/staging" "$WORK/aarx"

# Extract AARs: classes.jar, res/, jni/, package name
python3 - "$AARS" "$WORK/aarx" compose-deps.txt <<'PYEOF'
import glob, os, re, sys, zipfile
aars, out, depsfile = sys.argv[1], sys.argv[2], sys.argv[3]
wanted = [l.split()[1] for l in open(depsfile) if l.strip()]
pkgs = []
for f in sorted(os.path.join(aars, w) for w in wanted if w.endswith(".aar")):
    z = zipfile.ZipFile(f)
    name = os.path.basename(f)[:-4]
    dest = os.path.join(out, name)
    os.makedirs(dest, exist_ok=True)
    for n in z.namelist():
        if n == "classes.jar" or n.startswith(("res/", "jni/", "assets/")):
            z.extract(n, dest)
    man = z.read("AndroidManifest.xml").decode("utf-8", "ignore")
    m = re.search(r'package="([^"]+)"', man)
    if m:
        pkgs.append(m.group(1))
open(os.path.join(out, "packages.txt"), "w").write(":".join(pkgs))
print("AAR packages:", len(pkgs))
PYEOF

# Compile resources: app + each AAR with res/
"$BT/aapt2" compile --dir app/src/main/res -o "$WORK/compiled/app.zip"
RES_ZIPS=("$WORK/compiled/app.zip")
for d in "$WORK"/aarx/*/; do
  if [ -d "$d/res" ] && [ -n "$(ls -A "$d/res")" ]; then
    n="$(basename "$d")"
    "$BT/aapt2" compile --dir "$d/res" -o "$WORK/compiled/$n.zip"
    RES_ZIPS+=("$WORK/compiled/$n.zip")
  fi
done

sed 's|<manifest |<manifest package="com.dayue.earbudpopup" |' \
  app/src/main/AndroidManifest.xml > "$WORK/AndroidManifest.xml"

EXTRA_PKGS="$(cat "$WORK/aarx/packages.txt")"
"$BT/aapt2" link \
  -o "$WORK/unsigned.apk" \
  -I "$ANDROID_JAR" \
  --manifest "$WORK/AndroidManifest.xml" \
  --java "$WORK/gen" \
  --extra-packages "$EXTRA_PKGS" \
  --min-sdk-version 26 \
  --target-sdk-version 35 \
  --version-code 71 \
  --version-name 2.3.0 \
  "${RES_ZIPS[@]}"

find "$WORK/gen" -name '*.java' > "$WORK/r-sources.txt"
javac -cp "$ANDROID_JAR" -d "$WORK/classes" @"$WORK/r-sources.txt"

# Classpath: android.jar + R classes + every dep jar/classes.jar
CP="$ANDROID_JAR:$WORK/classes"
while read -r gav file; do
  case "$file" in *.jar) CP="$CP:$AARS/$file";; esac
done < compose-deps.txt
for f in "$WORK"/aarx/*/classes.jar; do CP="$CP:$f"; done

java -Xmx1400m \
  -cp "$DEPS/kotlin-compiler-2.4.21.jar:$DEPS/trove4j.jar:$DEPS/annotations.jar:$AARS/kotlin-stdlib-2.4.21.jar:$AARS/kotlinx-coroutines-core-jvm-1.9.0.jar" \
  org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -classpath "$CP" \
  -jvm-target 17 \
  -no-stdlib \
  -Xplugin="$DEPS/compose-compiler-2.4.21.jar" \
  -d "$WORK/classes" \
  app/src/main/java/com/dayue/earbudpopup/*.kt

jar cf "$WORK/app-classes.jar" -C "$WORK/classes" .
DEX_INPUTS=("$WORK/app-classes.jar")
while read -r gav file; do
  case "$file" in *.jar) DEX_INPUTS+=("$AARS/$file");; esac
done < compose-deps.txt
for f in "$WORK"/aarx/*/classes.jar; do DEX_INPUTS+=("$f"); done
"$BT/d8" --lib "$ANDROID_JAR" --min-api 26 --output "$WORK/dex" \
  "${DEX_INPUTS[@]}"

cp "$WORK"/dex/*.dex "$WORK/staging/"
# native libs (graphics-path) + assets if any
for d in "$WORK"/aarx/*/jni; do
  [ -d "$d" ] && cp -r "$d" "$WORK/staging/lib-tmp" && \
    mkdir -p "$WORK/staging/lib" && \
    cp -r "$WORK/staging/lib-tmp"/* "$WORK/staging/lib/" && \
    rm -rf "$WORK/staging/lib-tmp"
done
cp "$WORK/unsigned.apk" "$WORK/packaged.apk"
(cd "$WORK/staging" && zip -q -r ../packaged.apk .)
"$BT/zipalign" -p -f 4 "$WORK/packaged.apk" "$WORK/aligned.apk"

# Fixed keystore shared across versions so builds upgrade in place.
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
  --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true \
  --out "$WORK/EarbudPopup-debug.apk" \
  "$WORK/aligned.apk"
"$BT/apksigner" verify --verbose "$WORK/EarbudPopup-debug.apk"
echo "Built: $WORK/EarbudPopup-debug.apk"
ls -lh "$WORK/EarbudPopup-debug.apk"
