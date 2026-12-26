param([switch]$NoZip)
$ErrorActionPreference = 'Stop'
$root = $PSScriptRoot
$jdk = if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME 'bin\javac.exe'))) {
    $env:JAVA_HOME
} else {
    'C:\Users\Chen\Desktop\Pico\PicoPhone\DeepSeekCode\tools\android\jdk\jdk-17.0.13+11'
}
$javac = Join-Path $jdk 'bin\javac.exe'
$jar = Join-Path $jdk 'bin\jar.exe'
$jpackage = Join-Path $jdk 'bin\jpackage.exe'
$jlink = Join-Path $jdk 'bin\jlink.exe'
if (!(Test-Path $javac) -or !(Test-Path $jpackage)) { throw "JDK17 not found: $jdk" }
$stamp = Get-Date -Format 'yyyyMMdd-HHmmss-fff'
$build = Join-Path $root ("out\build-$stamp")
$dist = Join-Path $root 'dist'
$jpOut = Join-Path $root ("out\jpackage-$stamp")
foreach ($p in @($build, $jpOut)) {
    $full = [IO.Path]::GetFullPath($p)
    if ($full.StartsWith([IO.Path]::GetFullPath($root) + [IO.Path]::DirectorySeparatorChar)) {
        if (Test-Path $full) { Remove-Item $full -Recurse -Force }
    }
}
New-Item -ItemType Directory -Path (Join-Path $build 'classes'), (Join-Path $build 'jpackage-input'), $dist, $jpOut -Force | Out-Null

$files = Get-ChildItem (Join-Path $root 'src\main\java') -Recurse -Filter '*.java' | ForEach-Object { $_.FullName }
$outLog = Join-Path $build 'javac.out.txt'; $errLog = Join-Path $build 'javac.err.txt'
$argList = @('-encoding', 'UTF-8', '-cp', (Join-Path $root 'lib\*'), '-d', (Join-Path $build 'classes')) + $files
Start-Process -FilePath $javac -ArgumentList $argList -Wait -NoNewWindow -RedirectStandardOutput $outLog -RedirectStandardError $errLog
if (!(Test-Path (Join-Path $build 'classes\com\claws\dsh\desktop\DesktopMain.class'))) { Get-Content $errLog -Encoding UTF8 | Write-Host; throw 'javac failed' }
Write-Host '1/4 javac OK'

Add-Type -AssemblyName System.IO.Compression.FileSystem
foreach ($j in Get-ChildItem (Join-Path $root 'lib\*.jar')) {
    [System.IO.Compression.ZipFile]::ExtractToDirectory($j.FullName, (Join-Path $build 'classes'), $true)
}
$fat = Join-Path $build 'CloudDSH-Desktop.jar'
$jarArgs = @('--create', '--file', $fat, '--main-class', 'com.claws.dsh.desktop.DesktopMain', '-C', (Join-Path $build 'classes'), '.')
Start-Process -FilePath $jar -ArgumentList $jarArgs -Wait -NoNewWindow -RedirectStandardOutput (Join-Path $build 'jar.out.txt') -RedirectStandardError (Join-Path $build 'jar.err.txt')
if (!(Test-Path $fat)) { Get-Content (Join-Path $build 'jar.err.txt') -Encoding UTF8 | Write-Host; throw 'jar failed' }
Copy-Item $fat (Join-Path $build 'jpackage-input\CloudDSH-Desktop.jar') -Force
Write-Host '2/4 fat jar OK'

$ver = '0.5.3'
$jpArgs = @(
    '--type', 'app-image', '--name', 'CloudDSH', '--app-version', $ver,
    '--input', (Join-Path $build 'jpackage-input'),
    '--main-jar', 'CloudDSH-Desktop.jar',
    '--main-class', 'com.claws.dsh.desktop.DesktopMain',
    '--dest', $jpOut,
    '--java-options', '-Dfile.encoding=UTF-8',
    '--add-modules', 'java.desktop,java.net.http,java.logging,java.naming,jdk.crypto.ec'
)
Start-Process -FilePath $jpackage -ArgumentList $jpArgs -Wait -NoNewWindow -RedirectStandardOutput (Join-Path $build 'jpackage.out.txt') -RedirectStandardError (Join-Path $build 'jpackage.err.txt')
$appDir = Join-Path $jpOut 'CloudDSH'
$exe = Join-Path $appDir 'CloudDSH.exe'
if (Test-Path $exe) {
    Write-Host "3/4 jpackage OK: $exe"
} else {
    Write-Host 'jpackage could not write dest in this sandbox (Files.isWritable=false); fallback jlink + C# launcher'
    $rt = Join-Path $root 'out\runtime'
    if (Test-Path $rt) { Remove-Item $rt -Recurse -Force }
    Start-Process -FilePath $jlink -ArgumentList @('--add-modules', 'java.desktop,java.net.http,java.logging,java.naming,jdk.crypto.ec', '--output', $rt) -Wait -NoNewWindow -RedirectStandardOutput (Join-Path $build 'jlink.out.txt') -RedirectStandardError (Join-Path $build 'jlink.err.txt')
    if (!(Test-Path (Join-Path $rt 'bin\javaw.exe'))) { throw 'jlink runtime failed' }
    $appDir = Join-Path $root 'out\appimage\CloudDSH'
    $exe = Join-Path $appDir 'CloudDSH.exe'
    if (Test-Path $appDir) { Remove-Item $appDir -Recurse -Force }
    New-Item -ItemType Directory -Path (Join-Path $appDir 'app') -Force | Out-Null
    Copy-Item $rt (Join-Path $appDir 'runtime') -Recurse -Force
    Copy-Item $fat (Join-Path $appDir 'app\CloudDSH-Desktop.jar') -Force
    $cs = @'
using System;
using System.Diagnostics;
using System.IO;
using System.Windows.Forms;
internal static class Launcher {
    [STAThread]
    private static void Main(string[] args) {
        try {
            string dir = AppDomain.CurrentDomain.BaseDirectory;
            string javaw = Path.Combine(dir, @"runtime\bin\javaw.exe");
            string jar = Path.Combine(dir, @"app\CloudDSH-Desktop.jar");
            string exe = Path.Combine(dir, "CloudDSH.exe");
            if (!File.Exists(javaw) || !File.Exists(jar)) { MessageBox.Show("CloudDSH runtime files missing.", "CloudDSH"); return; }
            string argList = "-Dfile.encoding=UTF-8 -Djpackage.app-path=\"" + exe + "\" -cp \"" + jar + "\" com.claws.dsh.desktop.DesktopMain";
            ProcessStartInfo psi = new ProcessStartInfo(javaw, argList);
            psi.UseShellExecute = false;
            psi.WorkingDirectory = dir;
            Process.Start(psi);
        } catch (Exception e) { MessageBox.Show(e.ToString(), "CloudDSH"); }
    }
}
'@
    $csrc = Join-Path $root 'out\CloudDSHLauncher.cs'
    [IO.File]::WriteAllText($csrc, $cs, (New-Object Text.UTF8Encoding($false)))
    $csc = 'C:\Windows\Microsoft.NET\Framework64\v4.0.30319\csc.exe'
    if (!(Test-Path $csc)) { throw 'csc.exe not found for fallback launcher' }
    Start-Process -FilePath $csc -ArgumentList @('/nologo', '/target:winexe', ('/out:' + $exe), '/r:System.Windows.Forms.dll', $csrc) -Wait -NoNewWindow -RedirectStandardOutput (Join-Path $build 'csc.out.txt') -RedirectStandardError (Join-Path $build 'csc.err.txt')
    if (!(Test-Path $exe)) { throw 'jpackage and fallback launcher both failed' }
    Write-Host "3/4 fallback launcher OK: $exe"
}

if ($NoZip) { exit 0 }
$stageRoot = Join-Path $root 'out\pkgstage'
if (Test-Path $stageRoot) { Remove-Item $stageRoot -Recurse -Force }
New-Item -ItemType Directory -Path $stageRoot -Force | Out-Null
$folder = "CloudDSH-Desktop-v$ver-20261225"
Copy-Item $appDir (Join-Path $stageRoot $folder) -Recurse -Force
$versionJson = '{"versionCode":110,"versionName":"0.5.3"}'
[IO.File]::WriteAllText((Join-Path $stageRoot 'version.json'), $versionJson, (New-Object Text.UTF8Encoding($false)))
$zip = Join-Path $dist "CloudDSH-Desktop-v$ver-20261225.zip"
if (Test-Path $zip) { Remove-Item $zip -Force }
[System.IO.Compression.ZipFile]::CreateFromDirectory($stageRoot, $zip, [System.IO.Compression.CompressionLevel]::Optimal, $false)
$sha = (Get-FileHash -Algorithm SHA256 $zip).Hash.ToLowerInvariant()
[IO.File]::WriteAllText((Join-Path $dist "CloudDSH-Desktop-v$ver-20261225.zip.sha256"), "$sha  CloudDSH-Desktop-v$ver-20261225.zip`n", (New-Object Text.UTF8Encoding($false)))
Write-Host "4/4 zip OK: $zip ($((Get-Item $zip).Length) bytes) sha256=$sha"
