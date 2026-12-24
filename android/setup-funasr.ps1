$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
$model = 'https://huggingface.co/csukuangfj/sherpa-onnx-streaming-paraformer-bilingual-zh-en/resolve/8e40c43232a1c5c66c82111efc5820d3accca11b'
$runtime = 'https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.4/sherpa-onnx-static-link-onnxruntime-2.0.4.aar'

function Install-VerifiedAsset([string]$source, [string]$path, [string]$sha256) {
    $destination = Join-Path $PSScriptRoot $path
    if ((Test-Path -LiteralPath $destination) -and (Get-FileHash -LiteralPath $destination).Hash -eq $sha256) {
        Write-Host "Verified $path"
        return
    }
    New-Item -ItemType Directory -Force -Path (Split-Path -Parent $destination) | Out-Null
    $download = "$destination.partial"
    Invoke-WebRequest -Uri $source -UseBasicParsing -OutFile $download
    if ((Get-FileHash -LiteralPath $download).Hash -ne $sha256) { throw "Checksum mismatch for $path" }
    Move-Item -LiteralPath $download -Destination $destination -Force
}
Install-VerifiedAsset $runtime 'app/libs/sherpa-onnx-2.0.4.aar' '0a8a733aeec4da28f0a22375606ee1c7d8b9c7125babd707a9a0d4e3a3975087'
Install-VerifiedAsset "$model/encoder.int8.onnx" 'app/src/main/assets/funasr/encoder.int8.onnx' '81a70226a8934e6ed92aa1d4fc486b428b5398e2f2619ed4897b7294cab90e9a'
Install-VerifiedAsset "$model/decoder.int8.onnx" 'app/src/main/assets/funasr/decoder.int8.onnx' 'f3cca9f77bb9d93c8fcbfb63ae617b6b1ee96818df3aa3b151c40658fe38594f'
Install-VerifiedAsset "$model/tokens.txt" 'app/src/main/assets/funasr/tokens.txt' '59aba8873a2ed1e122c25fee421e25f283b63290efbde85c1f01a853d83cb6e6'
