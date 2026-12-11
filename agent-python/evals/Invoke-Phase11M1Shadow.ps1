[CmdletBinding()]
param(
    [switch]$InitializeBudget,
    [switch]$CheckOnly,
    [switch]$RunLive,
    [string]$AuthorizationFile,
    [string]$ApprovedSha256,
    [string]$QwenEnvFile
)

$ErrorActionPreference = 'Stop'
$evalsDir = $PSScriptRoot
$pythonRoot = Split-Path -Parent $evalsDir
$repo = Split-Path -Parent $pythonRoot
$python = Join-Path $pythonRoot '.venv\Scripts\python.exe'

$modeCount = @($InitializeBudget, $CheckOnly, $RunLive | Where-Object { $_ }).Count
if ($modeCount -ne 1) {
    throw '必须且仅能指定 -InitializeBudget、-CheckOnly 或 -RunLive 之一'
}
if (-not $AuthorizationFile -or $ApprovedSha256 -cnotmatch '^[a-f0-9]{64}$') {
    throw 'M1 影子评估必须显式提供 -AuthorizationFile 与 64 位小写十六进制 -ApprovedSha256'
}
$authorization = (Resolve-Path -LiteralPath $AuthorizationFile).Path

function Read-Setting($lines, [string]$name) {
    $pattern = '^\s*(?:export\s+)?' + [regex]::Escape($name) + '\s*=(.*)$'
    $found = @(foreach ($line in $lines) {
        $m = [regex]::Match($line, $pattern)
        if ($m.Success) { $m.Groups[1].Value }
    })
    if ($found.Count -eq 0) { return $null }
    if ($found.Count -ne 1) { throw "$name 重复" }
    $value = $found[0].Trim()
    if ($value.Length -gt 0 -and $value[0] -in @([char]34, [char]39)) {
        if ($value.Length -lt 2 -or $value[-1] -ne $value[0]) { throw "$name 引号不完整" }
        return $value.Substring(1, $value.Length - 2)
    }
    if ($value.StartsWith('#') -or $value -match '\s#') { throw "$name 格式不明确" }
    return $value
}

$modelNames = @('LLM_PROVIDER', 'LLM_API_KEY', 'LLM_MODEL', 'LLM_BASE_URL', 'LLM_ENABLE_THINKING', 'LLM_MAX_OUTPUT_TOKENS', 'LLM_THINKING_BUDGET', 'PYTHONPATH')
$previous = @{}
foreach ($name in $modelNames) { $previous[$name] = [Environment]::GetEnvironmentVariable($name, 'Process') }

$mutex = [Threading.Mutex]::new($false, 'Local\ShopPilotPhase11M1Shadow')
$held = $false
try {
    $held = $mutex.WaitOne(0)
    if (-not $held) { throw '已有本机 M1 影子评估作业在运行' }
    [Environment]::SetEnvironmentVariable('PYTHONPATH', $pythonRoot, 'Process')

    if ($InitializeBudget) {
        & $python -B -m evals.phase11_m1_budget --authorization $authorization --approved-sha256 $ApprovedSha256 --initialize
        if ($LASTEXITCODE -ne 0) { throw 'M1 独立预算初始化失败' }
        return
    }

    if ($CheckOnly) {
        & $python -B -m evals.phase11_m1_shadow --check-only --authorization $authorization --approved-sha256 $ApprovedSha256
        if ($LASTEXITCODE -ne 0) { throw 'M1 CheckOnly 预检未通过' }
        return
    }

    # -RunLive：仅加载模型调用所需凭据，绝不注入业务数据库/Redis 凭据，且强制冻结模型参数。
    if ($QwenEnvFile) {
        $qwenLines = Get-Content -LiteralPath $QwenEnvFile -Encoding UTF8
        foreach ($name in @('LLM_API_KEY', 'BATCH05_CHAT_API_KEY')) {
            if ([string]::IsNullOrEmpty([Environment]::GetEnvironmentVariable('LLM_API_KEY', 'Process'))) {
                $val = Read-Setting $qwenLines $name
                if (-not [string]::IsNullOrWhiteSpace($val)) {
                    [Environment]::SetEnvironmentVariable('LLM_API_KEY', $val, 'Process')
                }
            }
        }
    }
    if ([string]::IsNullOrWhiteSpace([Environment]::GetEnvironmentVariable('LLM_API_KEY', 'Process'))) {
        throw '缺少 LLM_API_KEY（请通过当前进程环境或 -QwenEnvFile 提供）'
    }
    [Environment]::SetEnvironmentVariable('LLM_PROVIDER', 'qwen', 'Process')
    [Environment]::SetEnvironmentVariable('LLM_MODEL', 'qwen3.7-plus', 'Process')
    [Environment]::SetEnvironmentVariable('LLM_ENABLE_THINKING', 'true', 'Process')
    [Environment]::SetEnvironmentVariable('LLM_THINKING_BUDGET', '96', 'Process')
    [Environment]::SetEnvironmentVariable('LLM_MAX_OUTPUT_TOKENS', '512', 'Process')

    & $python -B -m evals.phase11_m1_shadow --live --authorization $authorization --approved-sha256 $ApprovedSha256
    if ($LASTEXITCODE -ne 0) { throw "M1 影子评估返回非零退出码：$LASTEXITCODE" }
} finally {
    foreach ($name in $modelNames) {
        if ($null -eq $previous[$name]) {
            [Environment]::SetEnvironmentVariable($name, [NullString]::Value, 'Process')
        } else {
            [Environment]::SetEnvironmentVariable($name, $previous[$name], 'Process')
        }
    }
    if ($held) { $mutex.ReleaseMutex() }
    $mutex.Dispose()
}
