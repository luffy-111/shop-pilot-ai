[CmdletBinding()]
param(
    [switch]$CheckOnly,
    [string]$QwenEnvFile,
    [ValidateSet('full', 'A', 'A1', 'A1Semantic')][string]$Scenario = 'full'
)

$ErrorActionPreference = 'Stop'
$backend = $PSScriptRoot
$repo = Split-Path -Parent $backend
$pythonRoot = Join-Path $repo 'agent-python'
$python = Join-Path $pythonRoot '.venv\Scripts\python.exe'
$testNames = @('AUTH_TEST_DB_PASSWORD', 'AUTH_TEST_REDIS_PASSWORD', 'AUTH_TEST_REDIS_USERNAME')
$modelNames = @('LLM_PROVIDER', 'LLM_API_KEY', 'LLM_MODEL', 'LLM_BASE_URL', 'LLM_ENABLE_THINKING', 'LLM_MAX_OUTPUT_TOKENS',
    'LLM_THINKING_BUDGET')
$names = $testNames + $modelNames + @('PYTHONPATH', 'SHOPPILOT_PHASE11_STAGE3', 'SHOPPILOT_PHASE11_STAGE3_REPORT_DIR',
    'SHOPPILOT_PHASE11_STAGE3_SCOPE', 'SHOPPILOT_PHASE11_STAGE3_PRIOR_REQUESTS')
$previous = @{}
foreach ($name in $names) { $previous[$name] = [Environment]::GetEnvironmentVariable($name, 'Process') }

function Read-Setting($lines, [string]$name) {
    $pattern = '^\s*(?:export\s+)?' + [regex]::Escape($name) + '\s*=(.*)$'
    $matchesFound = @(foreach ($line in $lines) {
        $match = [regex]::Match($line, $pattern)
        if ($match.Success) { $match.Groups[1].Value }
    })
    if ($matchesFound.Count -eq 0) { return $null }
    if ($matchesFound.Count -ne 1) { throw "$name 重复" }
    $value = $matchesFound[0].Trim()
    if ($value.Length -gt 0 -and $value[0] -in @([char]34, [char]39)) {
        if ($value.Length -lt 2 -or $value[-1] -ne $value[0]) { throw "$name 引号不完整" }
        return $value.Substring(1, $value.Length - 2)
    }
    if ($value.StartsWith('#') -or $value -match '\s#') { throw "$name 格式不明确" }
    return $value
}

$mutex = [Threading.Mutex]::new($false, 'Local\ShopPilotAuthIntegration')
$held = $false
try {
    $testLines = Get-Content -LiteralPath (Join-Path $repo '.env.java.local') -Encoding UTF8
    foreach ($name in $testNames) {
        $value = Read-Setting $testLines $name
        if ($name -ne 'AUTH_TEST_REDIS_USERNAME' -and [string]::IsNullOrWhiteSpace($value)) { throw "$name 缺失或为空" }
        [Environment]::SetEnvironmentVariable($name, $value, 'Process')
    }
    $qwenLines = if ($QwenEnvFile) { Get-Content -LiteralPath $QwenEnvFile -Encoding UTF8 }
    foreach ($name in $modelNames) {
        if ([string]::IsNullOrEmpty($previous[$name])) {
            $value = Read-Setting $qwenLines $name
            if ($null -eq $value) { $value = Read-Setting $testLines $name }
            if ($null -ne $value) { [Environment]::SetEnvironmentVariable($name, $value, 'Process') }
        }
    }
    if (-not $env:LLM_API_KEY) {
        $env:LLM_API_KEY = $env:BATCH05_CHAT_API_KEY
        if (-not $env:LLM_API_KEY) { $env:LLM_API_KEY = Read-Setting $qwenLines 'BATCH05_CHAT_API_KEY' }
        if (-not $env:LLM_API_KEY) { $env:LLM_API_KEY = Read-Setting $testLines 'BATCH05_CHAT_API_KEY' }
    }
    if (-not $env:LLM_PROVIDER) { $env:LLM_PROVIDER = 'qwen' }
    if (-not $env:LLM_THINKING_BUDGET -and $env:LLM_ENABLE_THINKING -cne 'false') {
        $env:LLM_THINKING_BUDGET = '96'
    }
    if (-not $CheckOnly) {
        $held = $mutex.WaitOne(0)
        if (-not $held) { throw '已有本机专用库验收作业在运行' }
    }
    $target = Join-Path $backend 'target'
    $spentText = & $python -B (Join-Path $pythonRoot 'evals\phase11_stage3_budget.py')
    if ($LASTEXITCODE -ne 0 -or "$spentText" -notmatch '^\d+$') { throw '无法读取共用 Stage 3 Provider 请求账本' }
    $spent = [int]$spentText
    if ($spent -ge 60) { throw "首批 Provider 请求额度已用完（$spent/60）" }
    $scope = switch ($Scenario) {
        'A' { 'A' }
        'A1' { 'A1' }
        'A1Semantic' { 'A1Semantic' }
        default { 'full' }
    }
    $scopeLimit = @{ full = 60; A = 16; A1 = 4; A1Semantic = 2 }[$scope]
    $requestLimit = [Math]::Min($scopeLimit, (60 - $spent))
    $env:SHOPPILOT_PHASE11_STAGE3_SCOPE = $scope
    $env:SHOPPILOT_PHASE11_STAGE3_PRIOR_REQUESTS = [string]$spent
    $env:PYTHONPATH = $pythonRoot
    & $python -B (Join-Path $pythonRoot 'tests\phase11_qwen_eval_peer.py') --check-config
    if ($LASTEXITCODE -ne 0) { throw 'Qwen 配置预检失败。未启动真实评估。' }
    if ($CheckOnly) { return }

    $archivePrefix = if ($scope -eq 'full') { 'phase11-stage3-' } else { "phase11-stage3-$scope-" }
    $archive = Join-Path $target ($archivePrefix + (Get-Date -Format 'yyyyMMdd-HHmmss-fff'))
    New-Item -ItemType Directory -Path $archive | Out-Null
    $env:SHOPPILOT_PHASE11_STAGE3 = '1'
    $env:SHOPPILOT_PHASE11_STAGE3_REPORT_DIR = $archive
    $mavenArgs = @('-f', (Join-Path $backend 'pom.xml'), '-o', '-B', '-ntp', '-Pauth-integration',
        '-Djunit.jupiter.execution.parallel.enabled=false',
        '-DargLine=-Djdk.httpclient.disableRetryConnect=true -Djdk.httpclient.enableAllMethodRetry=false',
        '-Dit.test=Phase11PythonHistoryIT', '-Dgroups=phase11-stage3',
        '-l', (Join-Path $archive 'maven.log'), 'test-compile', 'failsafe:integration-test', 'failsafe:verify')
    $started = [DateTime]::UtcNow
    Write-Host "Stage 3 报告目录 $archive"
    & mvn @mavenArgs
    $runExit = $LASTEXITCODE
    $failsafe = Join-Path $target 'failsafe-reports'
    if (Test-Path -LiteralPath $failsafe) {
        Get-ChildItem -LiteralPath $failsafe -File |
            Where-Object { $_.LastWriteTimeUtc -ge $started -and ($_.Name -like '*Phase11PythonHistoryIT*' -or $_.Name -eq 'failsafe-summary.xml') } |
            Copy-Item -Destination $archive
    }
    $evidence = @('turns.jsonl', 'provider-attempts.jsonl', 'summary.json', 'cleanup.json', 'python-shutdown.json',
        'maven.log', 'failsafe-summary.xml', 'com.shoppilot.backend.persistence.Phase11PythonHistoryIT.txt',
        'TEST-com.shoppilot.backend.persistence.Phase11PythonHistoryIT.xml')
    $missing = @($evidence | Where-Object { -not (Test-Path -LiteralPath (Join-Path $archive $_)) })
    if ($missing.Count -ne 0) { Write-Host "缺失报告 $($missing -join ', ')" }
    if ($runExit -ne 0 -or $missing.Count -ne 0) { throw "Stage 3 未通过，Maven exit=$runExit，报告目录 $archive" }
    $summary = Get-Content -LiteralPath (Join-Path $archive 'summary.json') -Raw -Encoding UTF8 | ConvertFrom-Json
    $shutdown = Get-Content -LiteralPath (Join-Path $archive 'python-shutdown.json') -Raw -Encoding UTF8 | ConvertFrom-Json
    $attempts = @(Get-Content -LiteralPath (Join-Path $archive 'provider-attempts.jsonl') -Encoding UTF8)
    if (-not $summary.target_met -or $summary.scope -ne $scope -or -not $summary.provider_request_count_complete -or
        $summary.prior_provider_requests -ne $spent -or $summary.provider_request_limit -ne $requestLimit -or
        $attempts.Count -eq 0 -or $attempts.Count -gt $requestLimit -or
        $attempts.Count -ne $summary.provider_requests -or $attempts.Count -ne $shutdown.provider_requests) {
        throw "Stage 3 质量门禁或 Provider 请求账本校验失败，请核对 $archive"
    }
    if (-not $summary.stage3_ready) {
        Write-Host "Stage 3 保持 OPEN：本次范围 $scope 已通过，raw_target_met=$($summary.raw_target_met)。关闭需要全批次证据。"
    }
    Write-Host "Stage 3 $scope 评估及清理通过 $archive"
} finally {
    foreach ($name in $names) { [Environment]::SetEnvironmentVariable($name, $previous[$name], 'Process') }
    if ($held) { $mutex.ReleaseMutex() }
    $mutex.Dispose()
}
