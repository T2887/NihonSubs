<#
  把模型包切成 GitHub Release 能上传的分卷（单文件上限 2 GB）。
  用法：
    powershell -ExecutionPolicy Bypass -File 发布模型分卷.ps1 -Zip "H:\_asmr\_models\asmr-models-1.3.1.zip" -OutDir "H:\_asmr\_models\parts131" -PartSizeMB 1536
  产出：
    <OutDir>\<原名>.zip      第 1 卷（主卷，文件名不变，方便 latest.txt 直接指它）
    <OutDir>\<原名>-1.bin    第 2 卷
    <OutDir>\<原名>-2.bin    第 3 卷 …
  注意：绝不写回原目录覆盖原包（历史上同名覆盖导致主卷被截断、sha 永远对不上）。
#>
param(
  [Parameter(Mandatory=$true)][string]$Zip,
  [Parameter(Mandatory=$true)][string]$OutDir,
  [int]$PartSizeMB = 1536
)

$ErrorActionPreference = "Stop"

if (-not (Test-Path -LiteralPath $Zip)) { throw "找不到模型包：$Zip" }
$src = (Resolve-Path -LiteralPath $Zip).Path
$srcDir = Split-Path -Parent $src
$name = [IO.Path]::GetFileNameWithoutExtension($src)
$ext  = [IO.Path]::GetExtension($src)

$fullOut = [IO.Path]::GetFullPath($OutDir)
if ((Split-Path -Parent $fullOut) -eq $srcDir -and (Test-Path -LiteralPath $fullOut)) {
  # 允许，但下面检查会不会覆盖原包
}
New-Item -ItemType Directory -Force -Path $fullOut | Out-Null

$partSize = [int64]$PartSizeMB * 1MB
$total = (Get-Item -LiteralPath $src).Length
$sha = (Get-FileHash -LiteralPath $src -Algorithm SHA256).Hash

Write-Output ("源包  : " + $src)
Write-Output ("大小  : " + $total + " 字节 (" + [math]::Round($total/1GB,3) + " GiB)")
Write-Output ("sha256: " + $sha)
Write-Output ("分卷  : 每卷 " + $PartSizeMB + " MB -> 预计 " + [math]::Ceiling($total / $partSize) + " 卷")
Write-Output ""

$in = [IO.File]::OpenRead($src)
try {
  $idx = 0
  $written = [int64]0
  $buf = New-Object byte[] (4MB)
  while ($written -lt $total) {
    if ($idx -eq 0) { $outName = "$name$ext" } else { $outName = "$name-$idx.bin" }
    $outPath = Join-Path $fullOut $outName

    # 保护：输出路径不得等于源包
    if ([IO.Path]::GetFullPath($outPath) -eq $src) {
      throw "输出路径与源包相同（$outPath），拒绝覆盖。请换一个 -OutDir。"
    }

    $remain = $total - $written
    $thisPart = [Math]::Min($partSize, $remain)
    $out = [IO.File]::Create($outPath)
    try {
      $left = $thisPart
      while ($left -gt 0) {
        $want = [Math]::Min([int64]$buf.Length, $left)
        $n = $in.Read($buf, 0, [int]$want)
        if ($n -le 0) { throw "读取提前结束（期望还有 $left 字节）" }
        $out.Write($buf, 0, $n)
        $left -= $n
        $written += $n
      }
    } finally { $out.Dispose() }

    $sz = (Get-Item -LiteralPath $outPath).Length
    Write-Output ("  第 " + ($idx+1) + " 卷: " + $outName + "  " + $sz + " 字节")
    $idx++
  }
} finally { $in.Dispose() }

# 回读校验：把所有卷拼起来的长度必须等于原包
$sum = 0
Get-ChildItem -LiteralPath $fullOut -File | Where-Object { $_.Name -eq "$name$ext" -or $_.Name -match ("^" + [regex]::Escape($name) + "-\d+\.bin$") } |
  ForEach-Object { $sum += $_.Length }
Write-Output ""
Write-Output ("分卷合计: " + $sum + " 字节   " + $(if ($sum -eq $total) { "OK（与源包一致）" } else { "不一致！差 " + ($total - $sum) }))
if ($sum -ne $total) { throw "分卷合计与源包不符，不要上传。" }

Write-Output ""
Write-Output "把下面几行贴进 latest.txt（大小/哈希按实际填）："
Write-Output ("MODEL_ZIP=https://github.com/T2887/NihonSubs/releases/download/<tag>/$name$ext")
Write-Output ("MODEL_ZIP_VER=<新版本号，必须比线上大>")
Write-Output ("MODEL_ZIP_SIZE=" + $total)
Write-Output ("MODEL_ZIP_SHA256=" + $sha)
Write-Output ("MODEL_ZIP_PARTS=" + $idx)