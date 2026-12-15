#!/usr/bin/env bash
# Compilación manual del APK debug sin daemon de Gradle.
#
# Motivo: en la VM de Muse los procesos Java no tienen salida TCP, así que el
# daemon de Gradle (socket loopback) y sus descargas quedan bloqueados. Este
# script descarga dependencias con curl (tools/resolve_deps.py) y ensambla el
# APK con las herramientas oficiales del Android SDK: aapt2, kotlinc, d8,
# zipalign y apksigner. El proyecto sigue siendo un proyecto Gradle estándar:
# en Android Studio basta con abrirlo y ejecutar assembleDebug.
#
# Requisitos (bajo ~/workspace/tools por defecto):
#   jdk/ (Temurin 17), android-sdk/ (platform 35 + build-tools 35.0.0),
#   kotlinc/ (Kotlin 2.0.21)
set -euo pipefail
cd "$(dirname "$0")/.."
PROJECT="$PWD"
TOOLS="${TOOLS_DIR:-$HOME/workspace/tools}"
export JAVA_HOME="${JAVA_HOME:-$TOOLS/jdk}"
export ANDROID_HOME="${ANDROID_HOME:-$TOOLS/android-sdk}"
export PATH="$JAVA_HOME/bin:$PATH"
# I18n.kt es grande; sin heap extra kotlinc puede morir por OOM.
export JAVA_OPTS="${JAVA_OPTS:--Xmx4g}"
KOTLINC="${KOTLINC:-$TOOLS/kotlinc/bin/kotlinc}"
BUILD_TOOLS="$ANDROID_HOME/build-tools/35.0.0"
ANDROID_JAR="$ANDROID_HOME/platforms/android-35/android.jar"
BUILD="$PROJECT/build/manual"
DEPS="$PROJECT/build/deps"

rm -rf "$BUILD"
mkdir -p "$BUILD/res" "$BUILD/gen" "$BUILD/r-classes" "$BUILD/app-classes" \
  "$BUILD/test-classes" "$BUILD/dex" "$PROJECT/build/aars"

python3 tools/resolve_deps.py "$DEPS" > "$BUILD/dependencies.log"
tail -n 1 "$BUILD/dependencies.log"

# Extraer AARs
for aar in "$DEPS"/*.aar; do
  name="$(basename "$aar" .aar)"
  mkdir -p "$PROJECT/build/aars/$name"
  unzip -q -o "$aar" -d "$PROJECT/build/aars/$name"
done

# Manifest fusionado (app + librerías)
python3 tools/merge_manifest.py \
  app/src/main/AndroidManifest.xml \
  "$BUILD/AndroidManifest.xml" \
  "$PROJECT"/build/aars/*/AndroidManifest.xml

# Compilar recursos de la app y de las librerías
"$BUILD_TOOLS/aapt2" compile --dir app/src/main/res -o "$BUILD/res/app.zip"
for aar_dir in "$PROJECT"/build/aars/*/; do
  if [ -d "$aar_dir/res" ]; then
    name="$(basename "$aar_dir")"
    "$BUILD_TOOLS/aapt2" compile --dir "$aar_dir/res" -o "$BUILD/res/$name.zip" || true
  fi
done

EXTRA_PACKAGES="$(grep -ho 'package="[^"]*"' "$PROJECT"/build/aars/*/AndroidManifest.xml \
  | sed 's/package="//; s/"//' | sort -u | paste -sd: -)"
echo "Paquetes de librería: $EXTRA_PACKAGES"

# Assets fusionados: app (tokens Aurora) + AARs (modelos ML Kit
# on-device de OCR/etiquetado, v1.25.0). Sin esto el APK compila
# pero ML Kit no encuentra su modelo en el realme.
mkdir -p "$BUILD/assets"
if [ -d app/src/main/assets ]; then
  cp -r app/src/main/assets/. "$BUILD/assets/"
fi
for aar_dir in "$PROJECT"/build/aars/*/; do
  if [ -d "$aar_dir/assets" ]; then
    cp -r "$aar_dir/assets/." "$BUILD/assets/"
  fi
done
ASSETS_ARGS=(-A "$BUILD/assets")
"$BUILD_TOOLS/aapt2" link \
  -o "$BUILD/apk-unsigned.apk" \
  "${ASSETS_ARGS[@]}" \
  --manifest "$BUILD/AndroidManifest.xml" \
  -I "$ANDROID_JAR" \
  --java "$BUILD/gen" \
  --extra-packages "$EXTRA_PACKAGES" \
  --min-sdk-version 29 \
  --target-sdk-version 35 \
  --version-code "$(grep -oE 'versionCode = [0-9]+' app/build.gradle.kts | grep -oE '[0-9]+')" \
  --version-name "$(grep -oE 'versionName = "[^"]+"' app/build.gradle.kts | cut -d'"' -f2)" \
  --auto-add-overlay \
  "$BUILD"/res/*.zip

# Classpath de dependencias (sin duplicados multiplataforma ni tests)
EXCLUDE='junit|hamcrest|kotlin-stdlib-common|kotlin-stdlib-jdk|kotlinx-coroutines-core-1|okio-3|collection-1|annotation-1'
DEP_JARS=""
for jar in "$DEPS"/*.jar; do
  base="$(basename "$jar")"
  if echo "$base" | grep -Eq "$EXCLUDE"; then continue; fi
  DEP_JARS="$DEP_JARS:$jar"
done
for classes in "$PROJECT"/build/aars/*/classes.jar; do
  DEP_JARS="$DEP_JARS:$classes"
done
for lib_jar in "$PROJECT"/build/aars/*/libs/*.jar; do
  [ -e "$lib_jar" ] && DEP_JARS="$DEP_JARS:$lib_jar"
done
DEP_JARS="${DEP_JARS#:}"

# Clases R generadas
find "$BUILD/gen" -name '*.java' > "$BUILD/r-sources.txt"
"$JAVA_HOME/bin/javac" -encoding UTF-8 -cp "$ANDROID_JAR" -d "$BUILD/r-classes" @"$BUILD/r-sources.txt"

# Compilar la app (Kotlin)
find app/src/main/java -name '*.kt' > "$BUILD/app-sources.txt"
"$KOTLINC" -jvm-target 17 -no-stdlib \
  -cp "$ANDROID_JAR:$DEP_JARS:$BUILD/r-classes" \
  -d "$BUILD/app-classes" @"$BUILD/app-sources.txt"

# Tests unitarios
find app/src/test/java -name '*.kt' > "$BUILD/test-sources.txt"
"$KOTLINC" -jvm-target 17 -no-stdlib \
  -cp "$ANDROID_JAR:$DEP_JARS:$BUILD/app-classes:$DEPS/junit-4.13.2.jar:$DEPS/hamcrest-core-1.3.jar" \
  -d "$BUILD/test-classes" @"$BUILD/test-sources.txt"
"$JAVA_HOME/bin/java" \
  -cp "$BUILD/test-classes:$BUILD/app-classes:$DEP_JARS:$DEPS/junit-4.13.2.jar:$DEPS/hamcrest-core-1.3.jar" \
  org.junit.runner.JUnitCore es.redmidrive.app.ServerUrlTest es.redmidrive.app.DiscoveryLogicTest es.redmidrive.app.GalleryModelsTest es.redmidrive.app.AppUpdateTest es.redmidrive.app.CrashLogTest es.redmidrive.app.DriveClientTest es.redmidrive.app.BackupModelsTest es.redmidrive.app.FileTypeTest es.redmidrive.app.MultimediaTest es.redmidrive.app.UiLogicTest es.redmidrive.app.ResponsiveTest es.redmidrive.app.LimitedCountingOutputStreamTest es.redmidrive.app.DevicePairingTest es.redmidrive.app.ReliabilityTest es.redmidrive.app.BulkActionsTest es.redmidrive.app.UploadFiltersTest es.redmidrive.app.UploadProgressTest es.redmidrive.app.FolderTreeTest es.redmidrive.app.GalleryScrollLogicTest es.redmidrive.app.FolderFilterScaffoldTest es.redmidrive.app.TimelineAlbumsTest es.redmidrive.app.TakenAtReconcileTest es.redmidrive.app.ThemePreferenceTest es.redmidrive.app.FreeSpaceTest es.redmidrive.app.ThemeTokensTest es.redmidrive.app.SharingTest es.redmidrive.app.AlbumThemeTest es.redmidrive.app.MoreDriveTest es.redmidrive.app.MoreDriveBTest es.redmidrive.app.RefactorPerfTest es.redmidrive.app.SelectionAlbumPerfTest es.redmidrive.app.DuplicateCompareTest es.redmidrive.app.PlatformServicesTest es.redmidrive.app.AnalysisTest es.redmidrive.app.C2Test es.redmidrive.app.C3Test es.redmidrive.app.GalleryNavigationScaffoldTest es.redmidrive.app.GalleryChromeDensityTest es.redmidrive.app.GalleryGestureSelectionTest es.redmidrive.app.SettingsScaffoldTest es.redmidrive.app.BrandTest es.redmidrive.app.SetupLogicTest es.redmidrive.app.ReliabilityBlock4Test es.redmidrive.app.ExperienceI18nTest es.redmidrive.app.MotionPhotoTest es.redmidrive.app.GalleryBackNavigationTest es.redmidrive.app.TimelineScrubberTest es.redmidrive.app.ClusterTest es.redmidrive.app.ComputeTest es.redmidrive.app.FamilyTest es.redmidrive.app.BlockDTest es.redmidrive.app.UploadDestinationMemoriesTest es.redmidrive.app.UploadFlowTest es.redmidrive.app.I18nInventoryTest es.redmidrive.app.I18nPerfTest es.redmidrive.app.I18nGalleryDynamicTest es.redmidrive.app.I18nSettingsSensorsTest es.redmidrive.app.I18nDialogsErrorsTest es.redmidrive.app.PolishBlock2Test es.redmidrive.app.PolishBlock3Test es.redmidrive.app.VoiceAssistantTest es.redmidrive.app.PolishSettingsTest es.redmidrive.app.ServiceControlTest es.redmidrive.app.I18nSyncReliabilityLogsTest es.redmidrive.app.DragSelectionTest es.redmidrive.app.SelectionDownloadTest es.redmidrive.app.PhotoViewerTest

# Dex
IFS=':' read -ra JAR_ARRAY <<< "$DEP_JARS"
"$JAVA_HOME/bin/jar" cf "$BUILD/app-classes.jar" -C "$BUILD/app-classes" .
"$JAVA_HOME/bin/jar" cf "$BUILD/r-classes.jar" -C "$BUILD/r-classes" .
"$BUILD_TOOLS/d8" --min-api 29 --lib "$ANDROID_JAR" \
  --output "$BUILD/dex" \
  "$BUILD/app-classes.jar" "$BUILD/r-classes.jar" "${JAR_ARRAY[@]}"

# Añadir dex al APK, alinear y firmar (debug)
cp "$BUILD/apk-unsigned.apk" "$BUILD/apk-with-dex.apk"
(cd "$BUILD/dex" && zip -q "$BUILD/apk-with-dex.apk" classes*.dex)
# Librerías nativas de AARs (ML Kit/TFLite): solo ABIs ARM (el
# cliente es un móvil; x86/x86_64 son emuladores y duplicaban el
# APK: 93 MB -> ~25 MB) y comprimidas con extractNativeLibs=true
# en el manifest (se extraen al instalar).
mkdir -p "$BUILD/lib"
for aar_dir in "$PROJECT"/build/aars/*/; do
  for abi in arm64-v8a armeabi-v7a; do
    if [ -d "$aar_dir/jni/$abi" ]; then
      mkdir -p "$BUILD/lib/$abi"
      cp -r "$aar_dir/jni/$abi/." "$BUILD/lib/$abi/"
    fi
  done
done
if find "$BUILD/lib" -name '*.so' | grep -q .; then
  (cd "$BUILD" && zip -q -9 -r "$BUILD/apk-with-dex.apk" lib)
  echo "Nativas incluidas (ARM): $(find "$BUILD/lib" -name '*.so' | wc -l) .so"
fi
"$BUILD_TOOLS/zipalign" -f 4 "$BUILD/apk-with-dex.apk" "$BUILD/apk-aligned.apk"

# Gate de firma: nunca generar un keystore nuevo en silencio. Un certificado
# distinto impide actualizar la app instalada (regresión v1.47.0).
KEYSTORE="${NESTSTORE_DEBUG_KEYSTORE:-$PROJECT/build/debug.keystore}"
EXPECTED_SIGNER_SHA256="${EXPECTED_SIGNER_SHA256:-82641535e5a6de874ee69d346be5b09ad608403311bc19d7c795406ab551510f}"
REFERENCE_APK="${REFERENCE_APK:-$HOME/workspace/goals/redmi-10c-personal-drive/files/neststore-v1.46.0.apk}"
if [ ! -f "$KEYSTORE" ]; then
  if [ "${ALLOW_NEW_DEBUG_KEYSTORE:-0}" != "1" ]; then
    echo "ERROR: falta el keystore de firma original: $KEYSTORE" >&2
    echo "No se genera uno nuevo: rompería la actualización in-app." >&2
    exit 1
  fi
  "$JAVA_HOME/bin/keytool" -genkeypair -v \
    -keystore "$KEYSTORE" -storepass android -keypass android \
    -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
fi
APK_OUT="$PROJECT/build/redmi-drive-debug.apk"
"$BUILD_TOOLS/apksigner" sign \
  --ks "$KEYSTORE" --ks-pass pass:android --key-pass pass:android \
  --out "$APK_OUT" "$BUILD/apk-aligned.apk"

echo "APK: $APK_OUT"
"$BUILD_TOOLS/apksigner" verify --print-certs "$APK_OUT" > "$BUILD/apksigner.txt"
head -n 4 "$BUILD/apksigner.txt"
signer_sha256() {
  "$BUILD_TOOLS/apksigner" verify --print-certs "$1" | sed -n 's/.*certificate SHA-256 digest: //p' | head -n1
}
ACTUAL_SIGNER_SHA256="$(signer_sha256 "$APK_OUT")"
if [ "$ACTUAL_SIGNER_SHA256" != "$EXPECTED_SIGNER_SHA256" ]; then
  echo "ERROR: firmante $ACTUAL_SIGNER_SHA256 != esperado $EXPECTED_SIGNER_SHA256" >&2
  exit 1
fi
if [ -f "$REFERENCE_APK" ]; then
  REFERENCE_SIGNER_SHA256="$(signer_sha256 "$REFERENCE_APK")"
  if [ "$ACTUAL_SIGNER_SHA256" != "$REFERENCE_SIGNER_SHA256" ]; then
    echo "ERROR: firmante difiere de la APK anterior conocida $REFERENCE_APK" >&2
    exit 1
  fi
  echo "Gate firma OK: coincide con $REFERENCE_APK"
fi
"$BUILD_TOOLS/aapt2" dump badging "$APK_OUT" > "$BUILD/badging.txt"
head -n 8 "$BUILD/badging.txt"
sha256sum "$APK_OUT"
