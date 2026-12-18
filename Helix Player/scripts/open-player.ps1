$ErrorActionPreference = 'Stop'
$project = Split-Path -Parent $PSScriptRoot
$url = 'http://127.0.0.1:8765/'
$python = Join-Path $project '.venv\Scripts\python.exe'

function Test-Player {
    try {
        $response = Invoke-WebRequest -Uri $url -UseBasicParsing -TimeoutSec 2
        return $response.StatusCode -eq 200
    } catch {
        return $false
    }
}

if (-not (Test-Player)) {
    if (-not (Test-Path -LiteralPath $python)) {
        throw "Helix Python environment is missing: $python"
    }
    Start-Process -FilePath $python -WorkingDirectory $project -WindowStyle Hidden `
        -ArgumentList '-m', 'uvicorn', 'app.main:app', '--host', '127.0.0.1', '--port', '8765'
    $ready = $false
    for ($attempt = 0; $attempt -lt 60; $attempt++) {
        Start-Sleep -Milliseconds 250
        if (Test-Player) { $ready = $true; break }
    }
    if (-not $ready) { throw 'Helix Player did not start on port 8765' }
}

Start-Process $url
