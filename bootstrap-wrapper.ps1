$ErrorActionPreference = "Stop"
$url = "https://raw.githubusercontent.com/gradle/gradle/v9.9.4/gradle/wrapper/gradle-wrapper.jar"
$expected = "621008afc4f5d59357fcf06ffa644dd5aade5e091bdc363742710445f73cdaf8"
$destination = Join-Path $PSScriptRoot "gradle\wrapper\gradle-wrapper.jar"
$temporary = "$destination.$([Guid]::NewGuid().ToString('N')).tmp"
try {
    Invoke-WebRequest -Uri $url -OutFile $temporary
    $actual = (Get-FileHash -Algorithm SHA256 -LiteralPath $temporary).Hash.ToLowerInvariant()
    if ($actual -ne $expected) {
        throw "Gradle wrapper checksum mismatch: expected $expected, got $actual"
    }
    # Keep any working wrapper intact until its replacement has been verified.
    # [NullString] because a plain $null reaches .NET as "", which Replace
    # rejects as a backup path.
    if (Test-Path -LiteralPath $destination) {
        [System.IO.File]::Replace($temporary, $destination, [NullString]::Value)
    } else {
        [System.IO.File]::Move($temporary, $destination)
    }
} finally {
    if (Test-Path -LiteralPath $temporary) {
        Remove-Item -LiteralPath $temporary -Force
    }
}
Write-Host "Installed verified Gradle 9.9.4 wrapper JAR."
