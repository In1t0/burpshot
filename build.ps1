# Builds burpshot.jar on Windows. Only needed when changing the source; burpshot.jar is ready to install.
# Usage:  powershell -ExecutionPolicy Bypass -File build.ps1
# Override paths with $env:BURP_JAR and $env:JAVA_HOME (a JDK 17 or newer).
$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot

function Find-BurpDir {
    $candidates = @(
        "$env:LOCALAPPDATA\Programs\BurpSuitePro",
        "$env:LOCALAPPDATA\Programs\BurpSuiteCommunity",
        "$env:ProgramFiles\BurpSuitePro",
        "$env:ProgramFiles\BurpSuiteCommunity"
    )
    foreach ($d in $candidates) {
        if (Test-Path "$d\burpsuite_pro.jar" -PathType Leaf) { return $d }
        if (Test-Path "$d\burpsuite_community.jar" -PathType Leaf) { return $d }
    }
    return $null
}

$burpDir = Find-BurpDir
$burpJar = $env:BURP_JAR
if (-not $burpJar -and $burpDir) {
    $burpJar = Get-ChildItem "$burpDir\burpsuite_*.jar" | Select-Object -First 1 -ExpandProperty FullName
}
if (-not $burpJar -or -not (Test-Path $burpJar)) {
    throw "burpsuite jar not found. Set `$env:BURP_JAR to the path of burpsuite_pro.jar or burpsuite_community.jar."
}

# Prefer JAVA_HOME, then Burp's bundled runtime (it includes javac), then javac on PATH.
$javac = $null
if ($env:JAVA_HOME -and (Test-Path "$env:JAVA_HOME\bin\javac.exe")) { $javac = "$env:JAVA_HOME\bin\javac.exe" }
elseif ($burpDir -and (Test-Path "$burpDir\jre\bin\javac.exe")) { $javac = "$burpDir\jre\bin\javac.exe" }
elseif (Get-Command javac -ErrorAction SilentlyContinue) { $javac = (Get-Command javac).Source }
if (-not $javac) { throw "javac not found. Install a JDK 17+ and set `$env:JAVA_HOME." }

$out = "build\classes"
if (Test-Path build) { Remove-Item build -Recurse -Force }
New-Item -ItemType Directory -Force $out | Out-Null

$sources = Get-ChildItem -Recurse src -Filter *.java | ForEach-Object { $_.FullName }
& $javac --release 17 -Xlint:all -Xlint:-serial -implicit:none -encoding UTF-8 -cp $burpJar -d $out @sources
if ($LASTEXITCODE -ne 0) { throw "javac failed" }

# A jar is a zip file; .NET writes it without needing the JDK's jar tool. Entries are added one by one
# with '/' separators: older .NET versions write '\' in CreateFromDirectory, which Java cannot load.
$jarPath = "$PSScriptRoot\burpshot.jar"
if (Test-Path $jarPath) { Remove-Item $jarPath -Force }
Add-Type -AssemblyName System.IO.Compression
Add-Type -AssemblyName System.IO.Compression.FileSystem
$root = (Resolve-Path $out).Path.TrimEnd('\')
$zip = [System.IO.Compression.ZipFile]::Open($jarPath, [System.IO.Compression.ZipArchiveMode]::Create)
try {
    Get-ChildItem -Recurse $root -File | ForEach-Object {
        $entry = $_.FullName.Substring($root.Length + 1).Replace('\', '/')
        [System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $_.FullName, $entry) | Out-Null
    }
} finally {
    $zip.Dispose()
}
Write-Host "built: $jarPath"
