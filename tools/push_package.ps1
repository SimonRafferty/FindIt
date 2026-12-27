<#
Copies a data package (made by make_package.py) into the app's own import folder over USB. The app
then offers to install it, and moves it into place, so it never needs double the space.

    .\push_package.ps1 -Package C:\...\FindIt-data -Serial <serial from "adb devices">

Made for a USB connection that drops: large files go over in pieces, every piece and every file is
checked by SHA-256 on the device, and when the connection comes back it carries on. Stopped halfway,
run it again: what is already there and right is not copied again.
#>
param(
    [Parameter(Mandatory)][string]$Package,
    [Parameter(Mandatory)][string]$Serial,
    [int]$PieceMB = 32,
    [string]$Adb = "$env:LOCALAPPDATA\Android\Sdk\platform-tools\adb.exe"
)
$ErrorActionPreference = 'Stop'
$Package = (Resolve-Path $Package).Path.TrimEnd('\')
if (-not (Test-Path "$Package\manifest.json")) { throw "There is no manifest.json in $Package" }
$target = '/sdcard/Android/data/uk.co.findit.satnav/files/import/FindIt-data'
$temp = Join-Path ([IO.Path]::GetTempPath()) "findit-piece-$PID"
$pieceBytes = [long]$PieceMB * 1MB

# Runs one adb command, and again after the connection has dropped. Every command here can safely be repeated.
function Invoke-Adb {
    for ($try = 1; ; $try++) {
        $out = & $Adb -s $Serial @args
        if ($LASTEXITCODE -eq 0) { return $out }
        if ($try -eq 30) { throw "adb failed 30 times: $args" }
        Write-Host "  Connection lost or refused. Waiting for the device..."
        & $Adb -s $Serial wait-for-device
        Start-Sleep -Seconds 2
    }
}

# SHA-256 of files on the device, by path below the package. Missing ones are left out.
function Get-DeviceHashes([string[]]$paths) {
    $found = @{}
    for ($i = 0; $i -lt $paths.Count; $i += 60) {
        $some = $paths[$i..([Math]::Min($i + 59, $paths.Count - 1))]
        foreach ($line in Invoke-Adb shell "cd $target; sha256sum $($some -join ' ') 2>/dev/null; true") {
            if ($line -match '^([0-9a-f]{64})\s+(.+?)\s*$') { $found[$Matches[2]] = $Matches[1] }
        }
    }
    $found
}

# One large file, piece by piece. The unfinished copy is always a whole number of checked pieces.
function Send-Large($file) {
    $part = "$target/$($file.path).part"
    $piece = "$target/piece.tmp"
    $size = [long](Invoke-Adb shell "stat -c %s $part 2>/dev/null || echo 0" | Select-Object -Last 1)
    $at = $size - $size % $pieceBytes
    $source = [IO.File]::OpenRead((Join-Path $Package $file.path))
    try {
        $source.Position = $at
        $buffer = New-Object byte[] $pieceBytes
        while ($at -lt $file.bytes) {
            $n = 0
            while ($n -lt $pieceBytes -and ($got = $source.Read($buffer, $n, $pieceBytes - $n)) -gt 0) { $n += $got }
            $stream = [IO.File]::Create($temp)
            $stream.Write($buffer, 0, $n)
            $stream.Close()
            $hash = (Get-FileHash $temp -Algorithm SHA256).Hash.ToLower()
            do {
                Invoke-Adb push $temp $piece | Out-Null
                $there = Invoke-Adb shell "sha256sum $piece" | Out-String
            } until ($there.StartsWith($hash))
            # Cut back to the last good piece first, so that repeating this never adds it twice.
            Invoke-Adb shell "touch $part && truncate -s $at $part && cat $piece >> $part" | Out-Null
            $at += $n
            Write-Host ("  {0}: {1:N0} of {2:N0} MB" -f $file.path, ($at / 1MB), ($file.bytes / 1MB))
        }
    } finally {
        $source.Close()
        Remove-Item $temp -ErrorAction SilentlyContinue
    }
    $name = "$($file.path).part"
    if ((Get-DeviceHashes @($name))[$name] -ne $file.sha256) {
        Invoke-Adb shell "rm -f $part $piece" | Out-Null
        throw "$($file.path) arrived damaged. Run this again."
    }
    Invoke-Adb shell "mv -f $part $target/$($file.path); rm -f $piece; true" | Out-Null
}

$manifest = Get-Content "$Package\manifest.json" -Raw -Encoding UTF8 | ConvertFrom-Json
$files = foreach ($part in $manifest.parts) {
    foreach ($f in $part.files) { [pscustomobject]@{ path = "$($part.id)/$($f.path)"; bytes = [long]$f.bytes; sha256 = $f.sha256 } }
}
# The folders are made first: adb can't make them itself inside another app's folder on Android 11+.
$folders = @($files | ForEach-Object { "$target/" + ($_.path -replace '/[^/]+$', '') } | Sort-Object -Unique)
for ($i = 0; $i -lt $folders.Count; $i += 40) {
    Invoke-Adb shell "mkdir -p $($folders[$i..([Math]::Min($i + 39, $folders.Count - 1))] -join ' ')" | Out-Null
}
# Until the manifest is there, the app doesn't offer the package.
Invoke-Adb shell "rm -f $target/manifest.json" | Out-Null

for ($round = 1; ; $round++) {
    Write-Host 'Checking what is already on the device...'
    $have = Get-DeviceHashes @($files.path)
    $missing = @($files | Where-Object { $have[$_.path] -ne $_.sha256 })
    if ($missing.Count -eq 0) { break }
    if ($round -eq 5) { throw "$($missing.Count) files still differ, e.g. $($missing[0].path)" }
    Write-Host ("{0} files to copy, {1:N0} MB" -f $missing.Count, (($missing | Measure-Object bytes -Sum).Sum / 1MB))
    foreach ($group in $missing | Where-Object bytes -le $pieceBytes | Group-Object { $_.path -replace '/[^/]+$', '' }) {
        for ($i = 0; $i -lt $group.Count; $i += 40) {
            # @(): a single path must stay a list, or it would be passed on letter by letter.
            $some = @(@($group.Group)[$i..([Math]::Min($i + 39, $group.Count - 1))] | ForEach-Object { Join-Path $Package $_.path })
            Invoke-Adb push @some "$target/$($group.Name)/" | Out-Null
        }
    }
    foreach ($file in $missing | Where-Object bytes -gt $pieceBytes) { Send-Large $file }
}
$want = (Get-FileHash "$Package\manifest.json" -Algorithm SHA256).Hash.ToLower()
do { Invoke-Adb push "$Package\manifest.json" "$target/manifest.json" | Out-Null } until ((Get-DeviceHashes @('manifest.json'))['manifest.json'] -eq $want)
Write-Host "All $($files.Count) files copied and checked. Open FindIt, then Settings, Map data, Install it."
