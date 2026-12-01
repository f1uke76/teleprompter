# 提词器安卓版一键打包脚本
# 产物：仓库根目录的 提词器-android-v<版本>.apk（自签名，可直接安装）
#
# 工具路径来自本机工具注册表（registry.py），换机时用 `resolve <name>` 重新登记即可。
# 签名：android-app/teleprompter.keystore  storepass/keypass = teleprompter  alias = teleprompter
param(
    [string]$Ver = "0.18",
    [int]$VerCode = 1
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $root

# ---- 工具链（本机登记过的绝对路径） ----
$SDK       = 'E:\Workbuddy AI\tools\android\android-build\sdk'
$BT        = Join-Path $SDK 'build-tools\34.0.0'
$AAPT2     = Join-Path $BT  'aapt2.exe'
$D8        = Join-Path $BT  'd8.bat'
$env:JAVA_HOME = 'E://Workbuddy AI\tools\android\android-build\jdk'
$env:PATH = "$env:JAVA_HOME\bin;$env:PATH"
$ZIPALIGN  = Join-Path $BT  'zipalign.exe'
$APKSIGNER = Join-Path $BT  'apksigner.bat'
$JDK       = 'E:\Workbuddy AI\tools\android\android-build\jdk\bin'
$JAVAC     = Join-Path $JDK 'javac.exe'
$KEYTOOL   = Join-Path $JDK 'keytool.exe'
$JAR       = Join-Path $SDK 'platforms\android-34\android.jar'

$PY        = 'C://Users//haowen//.workbuddy//binaries//python//versions//3.13.12//python.exe'
$KS        = Join-Path $root 'teleprompter.keystore'
$KS_PASS   = 'teleprompter'
$ALIAS     = 'teleprompter'

$Build     = Join-Path $root 'build'
$OutApk    = Join-Path (Split-Path -Parent $root) ("提词器-android-v{0}.apk" -f $Ver)

# ---- 0. 清理 ----
if (Test-Path $Build) { Remove-Item $Build -Recurse -Force -Confirm:$false }
New-Item -ItemType Directory -Path "$Build\gen","$Build\classes","$Build\dex" -Force | Out-Null

# ---- 1. 资源编译 + 链接（assets 一并打入） ----
& $AAPT2 compile --dir (Join-Path $root 'res') -o "$Build\res.zip"
if ($LASTEXITCODE -ne 0) { throw "aapt2 compile 失败" }
& $AAPT2 link -o "$Build\base.apk" -I $JAR `
    --manifest (Join-Path $root 'AndroidManifest.xml') `
    -A (Join-Path $root 'assets') `
    -R "$Build\res.zip" `
    --java "$Build\gen" `
    --min-sdk-version 24 --target-sdk-version 34 `
    --auto-add-overlay
if ($LASTEXITCODE -ne 0) { throw "aapt2 link 失败" }

# ---- 2. 编译 Java ----
& $JAVAC -encoding UTF-8 -Xlint:-options -source 8 -target 8 `
    -classpath $JAR `
    -d "$Build\classes" `
    "$Build\gen\com\f1uke76\teleprompter\R.java" `
    (Join-Path $root 'src\com\f1uke76\teleprompter\MainActivity.java')
if ($LASTEXITCODE -ne 0) { throw "javac 失败" }

# ---- 3. 转 dex ----
$classFiles = Get-ChildItem "$Build\classes" -Recurse -Filter *.class | ForEach-Object { $_.FullName }
& $D8 --release --lib $JAR --min-api 24 --output "$Build\dex" @classFiles
if ($LASTEXITCODE -ne 0) { throw "d8 失败" }

# ---- 4. 把 classes.dex 塞进 APK ----
& $PY -c "
import zipfile, shutil
src = r'$Build\base.apk'; dst = r'$Build\base-dex.apk'
shutil.copyfile(src, dst)
with zipfile.ZipFile(dst, 'a', zipfile.ZIP_DEFLATED) as z:
    z.write(r'$Build\dex\classes.dex', 'classes.dex')
print('dex added')"
if ($LASTEXITCODE -ne 0) { throw "塞 dex 失败" }

# ---- 5. 对齐 ----
& $ZIPALIGN -f 4 "$Build\base-dex.apk" "$Build\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "zipalign 失败" }

# ---- 6. 签名（keystore 不存在则生成一把） ----
if (-not (Test-Path $KS)) {
    & $KEYTOOL -genkeypair -keystore $KS -alias $ALIAS -keyalg RSA -keysize 2048 `
        -validity 10950 -storepass $KS_PASS -keypass $KS_PASS `
        -dname "CN=teleprompter, OU=f1uke76, O=f1uke76, C=CN"
    if ($LASTEXITCODE -ne 0) { throw "生成 keystore 失败" }
    Write-Host "已生成新签名密钥 teleprompter.keystore"
}
& $APKSIGNER sign --ks $KS --ks-key-alias $ALIAS `
    --ks-pass "pass:$KS_PASS" --key-pass "pass:$KS_PASS" `
    --out $OutApk "$Build\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw "apksigner 失败" }

# ---- 7. 校验 ----
& $APKSIGNER verify --print-certs $OutApk
& $AAPT2 dump badging $OutApk | Select-Object -First 6

$size = (Get-Item $OutApk).Length
Write-Host ("`n[OK] {0}  ({1:N0} KB)" -f $OutApk, ($size/1KB))
