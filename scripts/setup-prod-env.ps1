<#
.SYNOPSIS
    AICall 生产环境 .env 交互式安全配置脚本（Windows PowerShell 5.1 兼容）
.DESCRIPTION
    逐项中文引导配置数据库、访问域名与强随机安全密钥（>=32 字节），自动脱敏显示已配置项、
    直接回车保留原值、自动通过 icacls 限制 .env 仅当前用户可读，并执行格式与基础工具检查。
#>

$ErrorActionPreference = "Stop"
$ProjectRoot = Split-Path -Parent $PSScriptRoot
$EnvFile = Join-Path $ProjectRoot ".env"

function New-StrongHexSecret([int]$Bytes = 32) {
    $rng = New-Object System.Security.Cryptography.RNGCryptoServiceProvider
    $buf = New-Object byte[] $Bytes
    $rng.GetBytes($buf)
    $rng.Dispose()
    return ([System.BitConverter]::ToString($buf) -replace "-", "").ToLowerInvariant()
}

function Mask-Value([string]$Val) {
    if ([string]::IsNullOrWhiteSpace($Val)) { return "(未配置)" }
    if ($Val.Length -le 8) { return "********" }
    return $Val.Substring(0, 4) + "****" + $Val.Substring($Val.Length - 4)
}

function Clean-Input([string]$Raw) {
    if ($null -eq $Raw) { return "" }
    $s = $Raw.Trim()
    if (($s.StartsWith('"') -and $s.EndsWith('"')) -or ($s.StartsWith("'") -and $s.EndsWith("'"))) {
        if ($s.Length -ge 2) { $s = $s.Substring(1, $s.Length - 2).Trim() }
    }
    return $s
}

# 读取已有 .env
$Current = @{}
if (Test-Path $EnvFile) {
    foreach ($line in Get-Content -Path $EnvFile -Encoding UTF8) {
        $trim = $line.Trim()
        if ($trim -eq "" -or $trim.StartsWith("#")) { continue }
        $idx = $trim.IndexOf("=")
        if ($idx -gt 0) {
            $k = $trim.Substring(0, $idx).Trim()
            $v = Clean-Input $trim.Substring($idx + 1)
            $Current[$k] = $v
        }
    }
}

Write-Host ""
Write-Host "============================================================" -ForegroundColor Cyan
Write-Host "   AICall 生产环境配置向导 (.env)" -ForegroundColor Cyan
Write-Host "   说明：直接回车保留当前值；强密钥留空可自动随机生成 64 位十六进制" -ForegroundColor Gray
Write-Host "============================================================" -ForegroundColor Cyan
Write-Host ""

function Prompt-Field {
    param(
        [string]$Key,
        [string]$Label,
        [string]$DefaultVal = "",
        [switch]$Secret,
        [switch]$AutoStrongSecret,
        [int]$MinLen = 0
    )
    $existing = if ($Current.ContainsKey($Key) -and $Current[$Key] -ne "") { $Current[$Key] } else { $DefaultVal }
    $shown = if ($Secret) { Mask-Value $existing } elseif ($existing -ne "") { $existing } else { "(未配置)" }

    while ($true) {
        $hint = if ($AutoStrongSecret -and $existing -eq "") { "[回车自动生成64位强密钥]" } else { "[当前: $shown]" }
        $inputVal = Clean-Input (Read-Host "$Label $hint")
        $finalVal = if ($inputVal -ne "") { $inputVal } elseif ($existing -ne "") { $existing } elseif ($AutoStrongSecret) { New-StrongHexSecret 32 } else { "" }

        if ($MinLen -gt 0 -and $finalVal.Length -lt $MinLen) {
            Write-Host "  [校验失败] $Key 长度至少需要 $MinLen 位，请重新输入。" -ForegroundColor Red
            continue
        }
        if ($Secret -and $finalVal.Contains('$')) {
            Write-Host "  [校验失败] 为避免 Docker Compose 解析变量冲突，密钥/密码不可包含 `$ 字符，请重新输入。" -ForegroundColor Red
            continue
        }
        if ($AutoStrongSecret -and ($finalVal.ToLowerInvariant().Contains("dev") -or $finalVal.ToLowerInvariant().Contains("placeholder"))) {
            Write-Host "  [校验失败] 生产密钥禁止包含 dev 或 placeholder 字样，请重新输入。" -ForegroundColor Red
            continue
        }
        return $finalVal
    }
}

$Out = [ordered]@{}
$Out["WEB_PORT"] = Prompt-Field -Key "WEB_PORT" -Label "1. 前端 Web 访问端口" -DefaultVal "8088"
$Out["AICALL_CORS_ORIGINS"] = Prompt-Field -Key "AICALL_CORS_ORIGINS" -Label "2. 允许访问的完整域名/Origin（逗号分隔）" -DefaultVal ("http://localhost:" + $Out["WEB_PORT"])
$Out["AICALL_COOKIE_SECURE"] = Prompt-Field -Key "AICALL_COOKIE_SECURE" -Label "3. 是否仅 HTTPS 传输 Cookie (true/false)" -DefaultVal "false"

$Out["MYSQL_DATABASE"] = Prompt-Field -Key "MYSQL_DATABASE" -Label "4. MySQL 数据库名" -DefaultVal "aicall"
$Out["MYSQL_USER"] = Prompt-Field -Key "MYSQL_USER" -Label "5. MySQL 业务用户名" -DefaultVal "aicall"
$Out["MYSQL_PASSWORD"] = Prompt-Field -Key "MYSQL_PASSWORD" -Label "6. MySQL 业务密码" -Secret -AutoStrongSecret -MinLen 12
$Out["MYSQL_ROOT_PASSWORD"] = Prompt-Field -Key "MYSQL_ROOT_PASSWORD" -Label "7. MySQL Root 密码" -Secret -AutoStrongSecret -MinLen 12

$Out["AICALL_SESSION_SECRET"] = Prompt-Field -Key "AICALL_SESSION_SECRET" -Label "8. 会话签名主密钥 (AICALL_SESSION_SECRET, >=32位)" -Secret -AutoStrongSecret -MinLen 32
$Out["AICALL_MASTER_KEY"] = Prompt-Field -Key "AICALL_MASTER_KEY" -Label "9. 敏感配置 AES 加密主密钥 (AICALL_MASTER_KEY, >=32位)" -Secret -AutoStrongSecret -MinLen 32
$Out["AICALL_INTERNAL_TOKEN"] = Prompt-Field -Key "AICALL_INTERNAL_TOKEN" -Label "10. Java-Python 内部鉴权令牌 (AICALL_INTERNAL_TOKEN, >=32位)" -Secret -AutoStrongSecret -MinLen 32
$Out["AICALL_MEDIA_TOKEN"] = Prompt-Field -Key "AICALL_MEDIA_TOKEN" -Label "11. /ws/media 外部音频流独立鉴权令牌 (AICALL_MEDIA_TOKEN, >=32位)" -Secret -AutoStrongSecret -MinLen 32
$Out["AICALL_INIT_ADMIN_PASSWORD"] = Prompt-Field -Key "AICALL_INIT_ADMIN_PASSWORD" -Label "12. 首次建库管理员 admin 初始密码 (>=10位)" -Secret -DefaultVal "" -MinLen 10

# 写入 .env（无 BOM UTF-8）
$lines = New-Object System.Collections.Generic.List[string]
$lines.Add("# Generated by scripts/setup-prod-env.ps1 at $(Get-Date -Format 'yyyy-MM-dd HH:mm:ss')")
foreach ($entry in $Out.GetEnumerator()) {
    $lines.Add("$($entry.Key)=$($entry.Value)")
}
$parentDir = Split-Path -Parent $EnvFile
if (-not (Test-Path $parentDir)) { New-Item -ItemType Directory -Path $parentDir -Force | Out-Null }
[System.IO.File]::WriteAllLines($EnvFile, $lines, (New-Object System.Text.UTF8Encoding($false)))

# 锁定 .env 仅当前 Windows 用户可读写
try {
    $me = [System.Security.Principal.WindowsIdentity]::GetCurrent().Name
    & icacls $EnvFile /inheritance:r /grant:r "${me}:(R,W)" | Out-Null
    if ($LASTEXITCODE -eq 0) {
        Write-Host "`n[权限保护] 已通过 icacls 将 .env 权限收紧为仅当前用户 ($me) 可读写。" -ForegroundColor Green
    } else {
        Write-Host "`n[警告] icacls 返回退出码 $LASTEXITCODE，请手动确认 .env 仅当前用户可读。" -ForegroundColor Yellow
    }
} catch {
    Write-Host "`n[警告] icacls 权限设置失败，请手动检查 .env 文件权限: $($_.Exception.Message)" -ForegroundColor Yellow
}

# 格式与环境自检
$ok = $true
if ($Out["AICALL_CORS_ORIGINS"] -notmatch "^https?://") {
    Write-Host "[校验警告] AICALL_CORS_ORIGINS 应以 http:// 或 https:// 开头。" -ForegroundColor Yellow
    $ok = $false
}
$dockerCmd = Get-Command docker -ErrorAction SilentlyContinue
if ($dockerCmd) {
    Write-Host "[环境校验] 检测到 Docker CLI，可执行: docker compose up -d --build" -ForegroundColor Green
} else {
    Write-Host "[环境提示] 本机暂未检测到 Docker CLI，可直接将 .env 与工程目录部署至生产服务器。" -ForegroundColor Yellow
}

if ($ok) {
    Write-Host "`n[完成] 生产配置已写入: $EnvFile`n" -ForegroundColor Green
}
