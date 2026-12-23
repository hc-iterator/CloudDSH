# CloudDSH APK 构建（aapt2 → javac → d8 → jar → zipalign → apksigner）
param([string]$Variant = '', [switch]$NoBump, [switch]$Patch, [switch]$Major)
$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$app  = Join-Path $root 'app'
$out  = Join-Path $root 'out'
$sdk  = 'C:\Users\Chen\Desktop\Pico\PicoPhone\DeepSeekCode\tools\android\sdk'

# ── 版本号规则（用户令 2026-12-21）：a.b.c = 大版本-小功能-补丁。
#    默认（功能更新）：minor +1、patch 归 0；-Patch：只给补丁 +1；-Major：大版本 +1。
#    每次非 NoBump 编译 versionCode +1；-NoBump 保持当前版本（同一版本的不同 ABI 变体用）。
#    独立仓库的起点为 0.5.0 / versionCode 107；APK 文件名 CloudDSH-v<versionName>-YYYYMMDD.apk，不再覆盖同名旧包。
#    编译失败则回滚 manifest，不白吃一个版本号。──
$manifestPath = Join-Path $app 'AndroidManifest.xml'
$manifestOriginal = [System.IO.File]::ReadAllText($manifestPath)
$mCode = [regex]::Match($manifestOriginal, 'android:versionCode="(\d+)"')
$mName = [regex]::Match($manifestOriginal, 'android:versionName="([^"]+)"')
if (-not $mCode.Success -or -not $mName.Success) { throw 'AndroidManifest.xml 缺少 versionCode / versionName' }
$oldCode = [int]$mCode.Groups[1].Value
$oldName = $mName.Groups[1].Value
if ($NoBump) {
  # 同一版本的两个变体（普通/notoken）共用 versionCode/versionName 时用；只在同一轮里成对使用。
  $newName = $oldName
  $newCode = $oldCode
  Write-Host ('NoBump: 保持 versionCode ' + $newCode + ' / versionName ' + $newName)
} else {
  if ($Patch -and $Major) { throw '不能同时用 -Patch 和 -Major' }
  $nameParts = @($oldName.Split('.'))
  if ($nameParts.Length -ne 3 -or $nameParts[0] -notmatch '^\d+$' -or $nameParts[1] -notmatch '^\d+$' -or $nameParts[2] -notmatch '^\d+$') {
    throw ('versionName 不是 a.b.c 形式: ' + $oldName)
  }
  # PowerShell 变量名不区分大小写：这里不要复用 $Major / $Patch（会覆盖开关）。
  $vMajor = [int]$nameParts[0]; $vMinor = [int]$nameParts[1]; $vPatch = [int]$nameParts[2]
  if ($Major) { $vMajor += 1; $vMinor = 0; $vPatch = 0 }
  elseif ($Patch) { $vPatch += 1 }
  else { $vMinor += 1; $vPatch = 0 }
  $newName = ($vMajor.ToString() + '.' + $vMinor.ToString() + '.' + $vPatch.ToString())
  $newCode = $oldCode + 1
  $manifestNew = [regex]::Replace($manifestOriginal, 'android:versionCode="\d+"', ('android:versionCode="' + $newCode + '"'))
  $manifestNew = [regex]::Replace($manifestNew, 'android:versionName="[^"]+"', ('android:versionName="' + $newName + '"'))
  [System.IO.File]::WriteAllText($manifestPath, $manifestNew)
}

trap {
  [System.IO.File]::WriteAllText($manifestPath, $manifestOriginal)
  Write-Host ('构建失败，已回滚 AndroidManifest.xml 到 ' + $oldCode + '/' + $oldName)
  throw
}

$buildDate = Get-Date -Format 'yyyyMMdd'
$variantTag = ''
if ($Variant -eq 'notoken') { $variantTag = '-notoken' }
elseif ($Variant -ne '') { throw ('未知 Variant: ' + $Variant) }
$apkName = 'CloudDSH-v' + $newName + $variantTag + '-' + $buildDate + '.apk'
$apk = Join-Path $root $apkName
Write-Host ('版本: versionCode ' + $oldCode + ' -> ' + $newCode + ', versionName ' + $oldName + ' -> ' + $newName + '  Variant=' + $(if ($Variant) { $Variant } else { 'normal' }) + '  输出: ' + $apkName)

$jdkDir = Get-Item 'C:\Users\Chen\Desktop\Pico\PicoPhone\DeepSeekCode\tools\android\jdk\jdk-17.0.13+11'
$env:JAVA_HOME = $jdkDir.FullName
$java    = Join-Path $jdkDir.FullName 'bin\java.exe'
$javac   = Join-Path $jdkDir.FullName 'bin\javac.exe'
$jar     = Join-Path $jdkDir.FullName 'bin\jar.exe'
$keytool = Join-Path $jdkDir.FullName 'bin\keytool.exe'

$bt         = Join-Path $sdk 'build-tools\33.0.2'
$aapt2      = Join-Path $bt 'aapt2.exe'
$zipAlign   = Join-Path $bt 'zipalign.exe'
$apksigner  = Join-Path $bt 'apksigner.bat'
$d8default = Join-Path $root 'tools\r8-9.6.3.jar'
$d8jar      = if ($env:DSH_D8_JAR) { $env:DSH_D8_JAR } elseif (Test-Path $d8default) { $d8default } else { Join-Path $bt 'lib\d8.jar' }
$androidJar = Join-Path $sdk 'platforms\android-33\android.jar'
$libs = @(Get-ChildItem (Join-Path $root 'libs') -Filter '*.jar' | ForEach-Object { $_.FullName })
$cp = (@($androidJar) + $libs) -join ';'

New-Item -ItemType Directory -Force -Path $out | Out-Null
$gen = Join-Path $out 'gen'; New-Item -ItemType Directory -Force -Path $gen | Out-Null
$obj = Join-Path $out 'obj'; New-Item -ItemType Directory -Force -Path $obj | Out-Null

Write-Host "1/6 aapt2 compile"
& $aapt2 compile --dir (Join-Path $app 'res') -o (Join-Path $out 'res.zip')

Write-Host "2/6 aapt2 link"
& $aapt2 link -o (Join-Path $out 'base.apk') -I $androidJar --manifest (Join-Path $app 'AndroidManifest.xml') -A (Join-Path $app 'assets') --java $gen (Join-Path $out 'res.zip') --auto-add-overlay

# 编译期变体开关 Variant.NOTOKEN：普通构建 false；-Variant notoken 时 true（打开用去 token 的裸地址）
$notokenBool = if ($Variant -eq 'notoken') { 'true' } else { 'false' }
$variantDir = Join-Path $gen 'com\claws\term'
New-Item -ItemType Directory -Force -Path $variantDir | Out-Null
$variantSrc = "package com.claws.term;`nfinal class Variant {`n    static final boolean NOTOKEN = " + $notokenBool + ";`n}`n"
[System.IO.File]::WriteAllText((Join-Path $variantDir 'Variant.java'), $variantSrc)

# 修正 aapt2 在 Windows 上写入的反斜杠路径（Android 只认 /）
$pyFix = @'
import sys, zipfile
src, dst = sys.argv[1], sys.argv[2]
with zipfile.ZipFile(src) as zin, zipfile.ZipFile(dst, 'w', zipfile.ZIP_DEFLATED) as zout:
    for item in zin.infolist():
        zout.writestr(item.filename.replace(chr(92), '/'), zin.read(item.filename))
'@
$pyPath = Join-Path $out 'fixpaths.py'
Set-Content -LiteralPath $pyPath -Value $pyFix -Encoding utf8
& python $pyPath (Join-Path $out 'base.apk') (Join-Path $out 'base2.apk')
if (Test-Path (Join-Path $out 'base2.apk')) { Move-Item (Join-Path $out 'base2.apk') (Join-Path $out 'base.apk') -Force }

Write-Host "3/6 javac"
# 清掉上次构建的 class，避免已删除/改名的内部类残余混入 dex
Get-ChildItem $obj -Recurse -Include '*.class' -ErrorAction SilentlyContinue | Remove-Item -Force
$files = @()
$files += @(Get-ChildItem (Join-Path $app 'src') -Recurse -Include '*.java' | ForEach-Object { $_.FullName })
$files += @(Get-ChildItem $gen -Recurse -Include '*.java' | ForEach-Object { $_.FullName })
Write-Host ("   源文件 " + $files.Count + " 个")
$args = @('-encoding', 'UTF-8', '-source', '8', '-target', '8', '-classpath', $cp, '-d', $obj) + $files
# 直接继承控制台输出（不要用 2>&1 | 或 > 重定向：受限环境里 PowerShell 给原生子进程建管道会被拒）
& $javac @args
if ($LASTEXITCODE -ne 0) { throw 'javac 失败，停止打包（避免把旧 class 打进包）' }

Write-Host "4/6 d8"
$classes = @(Get-ChildItem $obj -Recurse -Include '*.class' | ForEach-Object { $_.FullName })
if ($classes.Count -eq 0) { throw '没有生成 class，javac 失败了' }
$libInputs = $libs
& $java -cp $d8jar com.android.tools.r8.D8 --min-api 27 --lib $androidJar --output $out @classes @libInputs
if (-not (Test-Path (Join-Path $out 'classes.dex'))) { throw 'classes.dex 未生成' }

Write-Host "5/6 打包 + 对齐"
Copy-Item (Join-Path $out 'base.apk') (Join-Path $out 'unsigned.apk') -Force
Push-Location $out
& $jar uf 'unsigned.apk' 'classes.dex'
Pop-Location

Write-Host "5.5/6 打入 GeckoView native 库（不压缩）"
$abiName = if ($env:GECKO_ABI) { $env:GECKO_ABI } else { 'arm64-v8a' }
$natDir = Join-Path $root ('gecko-libs\' + $abiName)
if ((Test-Path $natDir) -and ($env:SKIP_NATIVE -ne '1')) {
  Add-Type -AssemblyName System.IO.Compression
  Add-Type -AssemblyName System.IO.Compression.FileSystem
  $apkPath = Join-Path $out 'unsigned.apk'
  $zip = [System.IO.Compression.ZipFile]::Open($apkPath, 'Update')
  try {
    Get-ChildItem $natDir -File | ForEach-Object {
      $entryName = 'lib/' + $abiName + '/' + $_.Name
      $old = $zip.GetEntry($entryName)
      if ($old) { $old.Delete() }
      $e = $zip.CreateEntry($entryName, [System.IO.Compression.CompressionLevel]::Optimal)
      $s = $e.Open()
      $fs = [System.IO.File]::OpenRead($_.FullName)
      $fs.CopyTo($s)
      $fs.Close(); $s.Close()
      Write-Host ('   + ' + $entryName + '  ' + [math]::Round($_.Length/1MB,1) + ' MB')
    }
  } finally { $zip.Dispose() }
}
& $zipAlign -f 4 (Join-Path $out 'unsigned.apk') (Join-Path $out 'aligned.apk')

Write-Host "6/6 签名"
$ks = Join-Path $root 'debug.keystore'
if (-not (Test-Path $ks)) {
  & $keytool -genkeypair -keystore $ks -storepass android -keypass android -alias androiddebugkey `
    -dname "CN=Android Debug,O=Android,C=US" -keyalg RSA -keysize 2048 -validity 10000 2>&1 | Out-Null
}
if (Test-Path $apk) { Remove-Item $apk -Force }
& $apksigner sign --ks $ks --ks-pass pass:android --key-pass pass:android `
  --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled false `
  --out $apk (Join-Path $out 'aligned.apk')

if (Test-Path $apk) {
  $i = Get-Item $apk
  Write-Host ('APK OK: ' + $i.FullName + '  ' + $i.Length + ' bytes  versionCode=' + $newCode + '  versionName=' + $newName + '  sha256=' + (Get-FileHash $i.FullName -Algorithm SHA256).Hash)
} else { throw '签名失败' }








