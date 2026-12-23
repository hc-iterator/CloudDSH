# JVM 单测：不连设备，直接对 out\obj 里编译出来的 MainActivity URL 解析方法做断言。
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$jdk = 'C:\Users\Chen\Desktop\Pico\PicoPhone\DeepSeekCode\tools\android\jdk\jdk-17.0.13+11'
$sdk = 'C:\Users\Chen\Desktop\Pico\PicoPhone\DeepSeekCode\tools\android\sdk'
$javac = Join-Path $jdk 'bin\javac.exe'
$java  = Join-Path $jdk 'bin\java.exe'
$androidJar = Join-Path $sdk 'platforms\android-28\android.jar'
$obj = Join-Path $root 'out\obj'
$out = Join-Path $root 'out\urltest'
New-Item -ItemType Directory -Force -Path $out | Out-Null

& $javac -encoding UTF-8 -d $out (Join-Path $root 'tests\stub\android\net\Uri.java') (Join-Path $root 'tests\UrlParseTest.java')
if ($LASTEXITCODE -ne 0) { throw 'test javac failed' }

$libs = @(Get-ChildItem (Join-Path $root 'libs') -Filter '*.jar' | ForEach-Object { $_.FullName })
# stub Uri 必须在 android.jar 之前，否则会用到 android.jar 里抛 Stub! 的实现
$cp = (@($out, $obj, $androidJar) + $libs) -join ';'
& $java -cp $cp UrlParseTest
if ($LASTEXITCODE -ne 0) { throw 'UrlParseTest failed' }
