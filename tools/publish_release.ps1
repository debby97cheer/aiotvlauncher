<#
.SYNOPSIS
    一键发布 NextTV 最新版本到公开分发仓（仅含 APK 与 latest.json，不含任何源码）。

.EXAMPLE
    .\tools\publish_release.ps1 -Notes "新增应用内在线更新（国内多镜像加速 + SHA-256 校验）"
    .\tools\publish_release.ps1 -Repo "debby97cheer/pkg-mirror" -Token "ghp_xxx" -Notes "修复若干问题"
#>
param(
    [string]$Repo = "debby97cheer/pkg-mirror",
    [string]$Token = $env:GITHUB_TOKEN,
    [string]$Notes = "",
    [string]$AssetPrefix = "app",
    [switch]$DryRun
)

$ErrorActionPreference = "Stop"
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12

$root = Split-Path -Parent $PSScriptRoot
$gradlePath = Join-Path $root "app\build.gradle.kts"
$distDir = Join-Path $root "dist"

# 未显式传入 -Notes 时，自动从 AppUpdater.kt 提取 CURRENT_VERSION_NOTES 写入 latest.json
if ([string]::IsNullOrWhiteSpace($Notes)) {
    $updaterPath = Join-Path $root "app\src\main\java\com\aiotvlauncher\data\update\AppUpdater.kt"
    if (Test-Path $updaterPath) {
        $uText = Get-Content $updaterPath -Raw -Encoding UTF8
        $mNotes = [regex]::Match($uText, 'const\s+val\s+CURRENT_VERSION_NOTES\s*:\s*String\s*=\s*([\s\S]*?)\r?\n\r?\n\s*data\s+class')
        if ($mNotes.Success) {
            $parts = [regex]::Matches($mNotes.Groups[1].Value, '"((?:[^"\\]|\\.)*)"')
            $sb = New-Object System.Text.StringBuilder
            foreach ($p in $parts) {
                $chunk = $p.Groups[1].Value -replace '\\n', "`n" -replace '\\"', '"'
                [void]$sb.Append($chunk)
            }
            $extracted = $sb.ToString().Trim()
            if (-not [string]::IsNullOrWhiteSpace($extracted)) {
                $Notes = $extracted
            }
        }
    }
    if ([string]::IsNullOrWhiteSpace($Notes)) {
        $Notes = "Routine maintenance and stability improvements."
    }
}

# 1. 读取当前版本名与版本号
$gradleText = Get-Content $gradlePath -Raw -Encoding UTF8
$mName = [regex]::Match($gradleText, 'appVersionName\s*=\s*"([^"]+)"')
$mCode = [regex]::Match($gradleText, 'appVersionCode\s*=\s*(\d+)')
if (-not $mName.Success -or -not $mCode.Success) {
    throw "无法从 $gradlePath 解析 appVersionName / appVersionCode"
}
$verName = $mName.Groups[1].Value
$verCode = [int64]$mCode.Groups[1].Value
$tag = "v$verName"

Write-Host "== 准备发布 NextTV $tag (versionCode=$verCode) -> $Repo ==" -ForegroundColor Cyan

# 2. 收集 3 个架构 APK 并计算体积与 SHA-256
$abis = @("arm64-v8a", "armeabi-v7a", "universal")
$apkEntries = [ordered]@{}
$apkFiles = @()

foreach ($abi in $abis) {
    $localName = "aiotvlauncher_${tag}_${abi}.apk"
    $remoteName = "${AssetPrefix}_${tag}_${abi}.apk"
    $fullPath = Join-Path $distDir $localName
    if (-not (Test-Path $fullPath)) {
        throw "缺少安装包：$fullPath（请先运行 bash ./tools/package.sh 打包）"
    }
    $fi = Get-Item $fullPath
    $sha = (Get-FileHash -Path $fullPath -Algorithm SHA256).Hash.ToLowerInvariant()
    $apkEntries[$abi] = [ordered]@{
        file   = $remoteName
        url    = "https://github.com/$Repo/releases/download/$tag/$remoteName"
        size   = $fi.Length
        sha256 = $sha
    }
    $apkFiles += [pscustomobject]@{ File = $fi; RemoteName = $remoteName }
    Write-Host ("  [{0}] {1} -> {2} ({3:N2} MB) sha256={4}..." -f $abi, $localName, $remoteName, ($fi.Length / 1MB), $sha.Substring(0, 12))
}

$manifestObj = [ordered]@{
    versionName = $verName
    versionCode = $verCode
    tag         = $tag
    publishedAt = (Get-Date).ToString("yyyy-MM-ddTHH:mm:sszzz")
    changelog   = $Notes
    apks        = $apkEntries
}
$manifestJson = ($manifestObj | ConvertTo-Json -Depth 6)
$localManifest = Join-Path $distDir "latest.json"
[System.IO.File]::WriteAllText($localManifest, $manifestJson, (New-Object System.Text.UTF8Encoding($false)))
Write-Host "已生成本地清单：$localManifest" -ForegroundColor Green

if ($DryRun) {
    Write-Host "DryRun 模式：跳过远程上传。" -ForegroundColor Yellow
    exit 0
}

# 3. 获取 GitHub Token（参数 -> 环境变量 -> 本机 git credential 凭据管理器）
if ([string]::IsNullOrWhiteSpace($Token)) {
    $credOut = "protocol=https`nhost=github.com`n`n" | git credential fill 2>$null
    foreach ($line in $credOut) {
        if ($line -match '^password=(.+)$') {
            $Token = $Matches[1].Trim()
            break
        }
    }
}
if ([string]::IsNullOrWhiteSpace($Token)) {
    throw "未找到 GitHub Token：请传入 -Token 参数、设置 `$env:GITHUB_TOKEN，或确保本机已登录 git credential。"
}

$headers = @{
    "Authorization" = "Bearer $Token"
    "Accept"        = "application/vnd.github+json"
    "User-Agent"    = "NextTV-Release-Publisher/1.0"
}

function Invoke-GhApi($method, $uri, $bodyObj = $null) {
    $params = @{
        Method  = $method
        Uri     = $uri
        Headers = $headers
    }
    if ($null -ne $bodyObj) {
        $json = $bodyObj | ConvertTo-Json -Depth 6
        $params["Body"] = [System.Text.Encoding]::UTF8.GetBytes($json)
        $params["ContentType"] = "application/json; charset=utf-8"
    }
    return Invoke-RestMethod @params
}

# 4. 确保公开分发仓存在（不存在则自动创建公开空仓，源码仓完全独立保持私有）
$repoName = $Repo.Split('/')[1]
$repoExists = $false
try {
    $repoInfo = Invoke-GhApi "GET" "https://api.github.com/repos/$Repo"
    $repoExists = $true
    if ($repoInfo.private -eq $true) {
        Write-Warning "注意：仓库 $Repo 当前是私有仓，外部朋友无法免登拉取更新！请在 GitHub 将其改为 Public。"
    }
} catch {
    Write-Host "分发仓 $Repo 不存在，正在自动创建公开分发仓（不含源码）…" -ForegroundColor Yellow
    $null = Invoke-GhApi "POST" "https://api.github.com/user/repos" @{
        name        = $repoName
        description = "Personal Android utility static builds"
        private     = $false
        auto_init   = $true
    }
    Start-Sleep -Seconds 2
    $repoExists = $true
    Write-Host "公开分发仓 $Repo 创建成功！" -ForegroundColor Green
}

# 5. 创建或获取对应 Tag 的 GitHub Release（使用中性标题）
$release = $null
try {
    $release = Invoke-GhApi "GET" "https://api.github.com/repos/$Repo/releases/tags/$tag"
    Write-Host "已存在 Release $tag，更新说明与附件…"
    $release = Invoke-GhApi "PATCH" "https://api.github.com/repos/$Repo/releases/$($release.id)" @{
        name = "Release $tag"
        body = $Notes
    }
} catch {
    Write-Host "创建新 Release $tag …"
    $release = Invoke-GhApi "POST" "https://api.github.com/repos/$Repo/releases" @{
        tag_name         = $tag
        target_commitish = "main"
        name             = "Release $tag"
        body             = $Notes
        draft            = $false
        prerelease       = $false
    }
}

# 6. 上传 3 个架构 APK（若同名或旧前缀资产已存在则先删后传）
$uploadBase = ($release.upload_url -replace '\{\?name,label\}$', '')
foreach ($oldAsset in $release.assets) {
    if ($oldAsset.name -like "aiotvlauncher_*" -or $oldAsset.name -like "*nexttv*") {
        Write-Host "清理旧命名资产 $($oldAsset.name) …"
        Invoke-GhApi "DELETE" "https://api.github.com/repos/$Repo/releases/assets/$($oldAsset.id)" | Out-Null
    }
}
foreach ($entry in $apkFiles) {
    $fi = $entry.File
    $remoteName = $entry.RemoteName
    $existingAsset = $release.assets | Where-Object { $_.name -eq $remoteName } | Select-Object -First 1
    if ($null -ne $existingAsset) {
        Invoke-GhApi "DELETE" "https://api.github.com/repos/$Repo/releases/assets/$($existingAsset.id)" | Out-Null
    }
    Write-Host "正在上传 $remoteName …"
    $uploadUri = "${uploadBase}?name=$([uri]::EscapeDataString($remoteName))"
    $uploadHeaders = @{
        "Authorization" = "Bearer $Token"
        "Accept"        = "application/vnd.github+json"
        "User-Agent"    = "NextTV-Release-Publisher/1.0"
        "Content-Type"  = "application/vnd.android.package-archive"
    }
    Invoke-RestMethod -Method Post -Uri $uploadUri -Headers $uploadHeaders -InFile $fi.FullName | Out-Null
}

# 7. 提交 latest.json 到 main 分支（立即通过 jsDelivr / gh-proxy 面向全国朋友分发）
$existingSha = $null
try {
    $curFile = Invoke-GhApi "GET" "https://api.github.com/repos/$Repo/contents/latest.json?ref=main"
    $existingSha = $curFile.sha
} catch {}

$b64 = [Convert]::ToBase64String([System.Text.Encoding]::UTF8.GetBytes($manifestJson))
$putBody = @{
    message = "Release $tag (versionCode=$verCode)"
    content = $b64
    branch  = "main"
}
if ($null -ne $existingSha) { $putBody["sha"] = $existingSha }
Invoke-GhApi "PUT" "https://api.github.com/repos/$Repo/contents/latest.json" $putBody | Out-Null

# 8. 主动刷新 jsDelivr 兜底节点缓存（主链路已走实时国内镜像）
try {
    Invoke-RestMethod -Method Get -Uri "https://purge.jsdelivr.net/gh/$Repo@main/latest.json" -TimeoutSec 8 | Out-Null
} catch {}

Write-Host ""
Write-Host "发布成功！朋友打开 NextTV 即可通过国内多镜像实时检测并升级至 $tag" -ForegroundColor Green
Write-Host "  实时清单 (gh-proxy)：https://gh-proxy.com/https://raw.githubusercontent.com/$Repo/main/latest.json"
Write-Host "  Release 页面：       https://github.com/$Repo/releases/tag/$tag"
