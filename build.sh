#!/bin/bash
set -e
SDK=$HOME/workspace/android-sdk
export JAVA_HOME=$SDK/jdk-17.0.21.1+2
export PATH="$JAVA_HOME/bin:$PATH"
rm -rf build && mkdir -p build/classes build/dex build/res-compiled
$JAVA_HOME/bin/javac -encoding UTF-8 -source 8 -target 8 -cp $SDK/platforms/android-34/android.jar:libs/rhino.jar:libs/avif-classes.jar -d build/classes $(find src -name '*.java')
$SDK/build-tools/android-14/d8 --lib $SDK/platforms/android-34/android.jar --output build/dex $(find build/classes -name '*.class') libs/rhino.jar libs/avif-classes.jar
$SDK/build-tools/android-14/aapt2 compile --dir res -o build/res-compiled/res.zip
$SDK/build-tools/android-14/aapt2 link -o build/app-unsigned.apk -I $SDK/platforms/android-34/android.jar --manifest AndroidManifest.xml --min-sdk-version 26 --target-sdk-version 34 -A assets build/res-compiled/res.zip
python3 - <<'PY'
import zipfile
dex=open('build/dex/classes.dex','rb').read()
with zipfile.ZipFile('build/app-unsigned.apk','a',zipfile.ZIP_DEFLATED) as z:
    z.writestr('classes.dex',dex)
    z.write('libs/avif-extract/jni/arm64-v8a/libavif_android.so',
            'lib/arm64-v8a/libavif_android.so')
    with zipfile.ZipFile('libs/rhino.jar') as r:
        for name in r.namelist():
            if name.endswith('.properties'):
                z.writestr(name, r.read(name))
PY
$JAVA_HOME/bin/java -jar ~/workspace/apk-analysis/tools/uber-apk-signer.jar -a build/app-unsigned.apk --allowResign 2>&1 | tail -n 3
cp build/app-aligned-debugSigned.apk guoapp-image.apk
ls -lh guoapp-image.apk
