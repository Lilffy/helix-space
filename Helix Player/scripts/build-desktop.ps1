$ErrorActionPreference = 'Stop'
Set-Location (Split-Path -Parent $PSScriptRoot)
$python = '.\.venv\Scripts\python.exe'
if (-not (Test-Path $python)) { throw 'Create .venv first' }
$ffmpeg = 'D:\ffmpeg\bin'
if (-not (Test-Path (Join-Path $ffmpeg 'ffmpeg.exe')) -or -not (Test-Path (Join-Path $ffmpeg 'ffprobe.exe'))) { throw 'FFmpeg tools not found' }
& $python -m PyInstaller --noconfirm --onefile --windowed --name HelixPlayer `
  --add-data 'static;static' `
  --add-binary "$(Join-Path $ffmpeg 'ffmpeg.exe');ffmpeg" `
  --add-binary "$(Join-Path $ffmpeg 'ffprobe.exe');ffmpeg" `
  --hidden-import app.muse_runner `
  --collect-all faster_whisper `
  --collect-all ctranslate2 `
  --collect-all av `
  --exclude-module torch `
  --exclude-module tensorflow `
  desktop.py
if ($LASTEXITCODE -ne 0) { throw 'PyInstaller build failed' }
Copy-Item -LiteralPath 'D:\ffmpeg\LICENSE' -Destination 'dist\FFmpeg-GPLv3-LICENSE.txt' -Force
Copy-Item -LiteralPath 'D:\ffmpeg\README.txt' -Destination 'dist\FFmpeg-build-README.txt' -Force
