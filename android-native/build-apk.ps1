# 提词器 · 原生安卓版一键打包
# 产物：仓库根目录 提词器-android-native-v<版本>.apk
# 依赖：android-native/libs 下的 vosk.jar / jna.jar 与各 ABI 的 .so；assets/vosk-cn.zip（中文模型）
#
# 注意：aapt2 是 MSVC 程序，遇到非 ASCII 路径会按 GBK 解析而失败，
# 所以先在纯英文的暂存目录里编译，最后把 APK 拷回仓库（PowerShell 的复制不受影响）。
param(
    [string]$Ver = "1.0.0",
    [string]$Abis = "arm64-v8a,armeabi-v7a,x86_64"
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $MyInvocation.MyCommand.Path

$SDK       = 'E:\Workbuddy AI\tools\android\android-build\sdk'
$BT        = Join-Path $SDK 'build-tools\34.0.0'
$AAPT2     = Join-Path $BT  'aapt2.exe'
$D8        = Join-Path $BT  'd8.bat'
$ZIPALIGN  = Join-Path $BT  'zipalign.exe'
$APKSIGNER = Join-Path $BT  'apksigner.bat'
$JDK       = 'E:\Workbuddy AI\tools\android\android-build\jdk'
$JAVAC     = Join-Path $JDK 'bin\javac.exe'
$JAR       = Join-Path $SDK 'platforms\android-34\android.jar'
$env:JAVA_HOME = $JDK
$env:PATH = "$JDK\bin;$env:PATH"
$PY        = 'C:\Users\haowen\.workbuddy\binaries\python\versions\3.13.12\python.exe'

$KS      = Join-Path (Split-Path -Parent $root) 'android-app\teleprompter.keystore'
$KS_PASS = 'teleprompter'
$ALIAS   = 'teleprompter'

# ---- 0. 拷到纯英文暂存目录 ----
$Stage = 'E:\tpbuild'
if (Test-Path $Stage) { Remove-Item $Stage -Recurse -Force -Confirm:$false }
New-Item -ItemType Directory -Path $Stage -Force | Out-Null
foreach ($d in @('res', 'assets', 'src', 'libs')) {
    Copy-Item (Join-Path $root $d) $Stage -Recurse -Force
}
foreach ($f in @('zip_apk.py', 'AndroidManifest.xml')) {
    Copy-Item (Join-Path $root $f) $Stage -Force
}
Set-Location $Stage

$Build  = Join-Path $Stage 'build'
$OutApk = Join-Path (Split-Path -Parent $root) ("提词器-android-native-v{0}.apk" -f $Ver)
New-Item -ItemType Directory -Path "$Build\gen","$Build\classes","$Build\dex" -Force | Out-Null

# ---- 1. 资源 ----
& $AAPT2 compile --dir (Join-Path $Stage 'res') -o "$Build\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile 失败" }
& $AAPT2 link -o "$Build\base.apk" -I $JAR `
    --manifest (Join-Path $Stage 'AndroidManifest.xml') `
    -A (Join-Path $Stage 'assets') `
    -R "$Build\res.zip" --java "$Build\gen" `
    --min-sdk-version 24 --target-sdk-version 34 --auto-add-overlay
if ($LASTEXITCODE -ne 0) { throw "aapt2 link 失败" }

# ---- 2. 编译 Java（含 vosk / jna） ----
$libs = Join-Path $Stage 'libs'
$srcFiles = Get-ChildItem (Join-Path $Stage 'src') -Recurse -Filter *.java | ForEach-Object { $_.FullName }
$genFile  = "$Build\gen\com\f1uke76\teleprompter\R.java"
& $JAVAC -encoding UTF-8 -source 8 -target 8 -Xlint:-options `
    -classpath "$JAR;$libs\vosk.jar;$libs\jna.jar" `
    -d "$Build\classes" $genFile @srcFiles
if ($LASTEXITCODE -ne 0) { throw "javac 失败" }

# ---- 3. dex（自己的类 + 两个第三方 jar 一起） ----
$classFiles = Get-ChildItem "$Build\classes" -Recurse -Filter *.class | ForEach-Object { $_.FullName }
& $D8 --release --min-api 24 --lib $JAR --output "$Build\dex" `
    @classFiles "$libs\vosk.jar" "$libs\jna.jar"
if ($LASTEXITCODE -ne 0) { throw "d8 失败" }

# ---- 4. 合成 APK：dex + 各 ABI 的 so ----
& $PY (Join-Path $Stage 'zip_apk.py') $Build $libs $Abis
if ($LASTEXITCODE -ne 0) { throw "合成 APK 失败" }

# ---- 5. 对齐 + 签名 ----
& $ZIPALIGN -f 4 "$Build\full.apk" "$Build\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "zipalign 失败" }
& $APKSIGNER sign --ks $KS --ks-key-alias $ALIAS `
    --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" `
    --out "$Build\signed.apk" "$Build\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "apksigner 失败" }
Copy-Item "$Build\signed.apk" $OutApk -Force

& $APKSIGNER verify $OutApk
if ($LASTEXITCODE -ne 0) { throw "签名校验失败" }
$size = (Get-Item $OutApk).Length
Write-Host ("`n[OK] {0}  ({1:N1} MB)" -f $OutApk, ($size/1MB))
