[CmdletBinding()]
param(
    [switch]$CheckOnly,
    [switch]$InitializeBudget,
    [string]$BatchAuthorizationFile,
    [string]$ApprovedSha256,
    [string]$QwenEnvFile,
    [ValidateSet('full', 'A', 'A1', 'A1Semantic')][string]$Scenario = 'full'
)

$ErrorActionPreference = 'Stop'
$backend = $PSScriptRoot
$repo = Split-Path -Parent $backend
$pythonRoot = Join-Path $repo 'agent-python'
$python = Join-Path $pythonRoot '.venv\Scripts\python.exe'
$batchNames = @('SHOPPILOT_PHASE11_STAGE3_BATCH_ID', 'SHOPPILOT_PHASE11_STAGE3_BATCH_LIMIT',
    'SHOPPILOT_PHASE11_STAGE3_AUTHORIZATION', 'SHOPPILOT_PHASE11_STAGE3_APPROVED_SHA256', 'SHOPPILOT_PHASE11_STAGE3_RUN_ID')
$testNames = @('AUTH_TEST_DB_PASSWORD', 'AUTH_TEST_REDIS_PASSWORD', 'AUTH_TEST_REDIS_USERNAME')
$modelNames = @('LLM_PROVIDER', 'LLM_API_KEY', 'LLM_MODEL', 'LLM_BASE_URL', 'LLM_ENABLE_THINKING', 'LLM_MAX_OUTPUT_TOKENS',
    'LLM_THINKING_BUDGET')
$names = $testNames + $modelNames + $batchNames + @('PYTHONPATH', 'SHOPPILOT_PHASE11_STAGE3', 'SHOPPILOT_PHASE11_STAGE3_REPORT_DIR',
    'SHOPPILOT_PHASE11_STAGE3_SCOPE', 'SHOPPILOT_PHASE11_STAGE3_PRIOR_REQUESTS')
$previous = @{}
foreach ($name in $names) { $previous[$name] = [Environment]::GetEnvironmentVariable($name, 'Process') }

function Set-ProcessSetting([string]$name, $value) {
    if ($null -eq $value) {
        # 普通 $null 绑定到 .NET 字符串参数时可能变为空字符串。
        [Environment]::SetEnvironmentVariable($name, [NullString]::Value, 'Process')
    } else {
        [Environment]::SetEnvironmentVariable($name, $value, 'Process')
    }
}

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

function Test-Stage3Shutdown($shutdown, [string]$batchId, [string]$runId, [int]$requests) {
    return ($shutdown.batch_id -ceq $batchId -and $shutdown.run_id -ceq $runId -and
        $shutdown.closure_confirmed -eq $true -and $shutdown.timed_out -eq $false -and $shutdown.exit_code -eq 0 -and
        $shutdown.active_slots -eq 0 -and $shutdown.pending_tasks -eq 0 -and $shutdown.unconfirmed_resources -eq 0 -and
        $shutdown.provider_requests -eq $requests)
}

$mutex = [Threading.Mutex]::new($false, 'Local\ShopPilotAuthIntegration')
$held = $false
try {
    if (-not $BatchAuthorizationFile -or $ApprovedSha256 -cnotmatch '^[a-f0-9]{64}$' -or ($InitializeBudget -and $CheckOnly)) {
        throw 'Stage 3 requires an explicit batch authorization file and its approved SHA-256'
    }
    $authorization = (Resolve-Path -LiteralPath $BatchAuthorizationFile).Path
    $held = $mutex.WaitOne(0)
    if (-not $held) { throw '已有本机专用库验收作业在运行' }
    $budgetArgs = @('-B', (Join-Path $pythonRoot 'evals\phase11_stage3_budget.py'), '--authorization',
        $authorization, '--approved-sha256', $ApprovedSha256)
    if ($InitializeBudget) {
        & $python @budgetArgs --initialize
        if ($LASTEXITCODE -ne 0) { throw 'Stage 3 batch provisioning failed' }
        return
    }
    $balanceText = & $python @budgetArgs
    if ($LASTEXITCODE -ne 0) { throw 'Stage 3 batch audit failed' }
    $balance = $balanceText | ConvertFrom-Json
    $batchId = $balance.batch_id
    if ($batchId -cnotin @('stage3-batch-02', 'stage3-batch-03') -or $balance.batch_limit -gt 60 -or $balance.remaining -le 0) {
        throw 'Stage 3 batch identity or balance is invalid'
    }
    if ($batchId -ceq 'stage3-batch-03' -and ($Scenario -ne 'full' -or $balance.batch_limit -ne 60 -or $balance.spent -ne 0)) {
        throw 'Stage 3 Batch 03 requires full scope and its untouched request budget'
    }
    $env:SHOPPILOT_PHASE11_STAGE3_BATCH_ID = $batchId
    $env:SHOPPILOT_PHASE11_STAGE3_BATCH_LIMIT = [string]$balance.batch_limit
    $env:SHOPPILOT_PHASE11_STAGE3_AUTHORIZATION = $authorization
    $env:SHOPPILOT_PHASE11_STAGE3_APPROVED_SHA256 = $ApprovedSha256
    $env:SHOPPILOT_PHASE11_STAGE3_RUN_ID = [guid]::NewGuid().ToString()
    $testLines = Get-Content -LiteralPath (Join-Path $repo '.env.java.local') -Encoding UTF8
    foreach ($name in $testNames) {
        $value = Read-Setting $testLines $name
        if ($name -ne 'AUTH_TEST_REDIS_USERNAME' -and [string]::IsNullOrWhiteSpace($value)) { throw "$name 缺失或为空" }
        Set-ProcessSetting $name $value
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
    $target = Join-Path $backend 'target'
    $spent = [int]$balance.spent
    $scope = switch ($Scenario) {
        'A' { 'A' }
        'A1' { 'A1' }
        'A1Semantic' { 'A1Semantic' }
        default { 'full' }
    }
    $scopeLimit = @{ full = 60; A = 16; A1 = 4; A1Semantic = 2 }[$scope]
    if ($balance.remaining -lt $scopeLimit) { throw "Stage 3 scope $scope requires $scopeLimit remaining requests" }
    $requestLimit = [int]$scopeLimit
    $env:SHOPPILOT_PHASE11_STAGE3_SCOPE = $scope
    $env:SHOPPILOT_PHASE11_STAGE3_PRIOR_REQUESTS = [string]$spent
    $env:PYTHONPATH = $pythonRoot
    $peerText = & $python -B (Join-Path $pythonRoot 'tests\phase11_qwen_eval_peer.py') --check-config
    if ($LASTEXITCODE -ne 0) { throw 'Qwen 配置预检失败。未启动真实评估。' }
    $peer = $peerText | ConvertFrom-Json
    if ($peer.batch_id -cne $batchId -or $peer.batch_limit -ne $balance.batch_limit -or
        $peer.run_id -cne $env:SHOPPILOT_PHASE11_STAGE3_RUN_ID -or $peer.scope -cne $scope -or
        $peer.prior_provider_requests -ne $spent -or $peer.max_provider_requests -ne $requestLimit) {
        throw 'Stage 3 PowerShell and Python batch budgets differ'
    }
    Write-Host "Stage 3 batch=$batchId run=$($peer.run_id) scope=$scope spent=$spent request_limit=$requestLimit"
    if ($CheckOnly) {
        $thinking = if ($null -eq $peer.enable_thinking) { 'null' } else { $peer.enable_thinking }
        $thinkingBudget = if ($null -eq $peer.thinking_budget) { 'null' } else { $peer.thinking_budget }
        Write-Host "Qwen credential=SET model=$($peer.model) enable_thinking=$thinking thinking_budget=$thinkingBudget output_token_limit=$($peer.output_token_limit)"
        $preflightLog = Join-Path $target "phase11-stage3-preflight-$($peer.run_id).log"
        Write-Host "Stage 3 只读环境预检日志 $preflightLog"
        $preflightArgs = @('-f', (Join-Path $backend 'pom.xml'), '-o', '-B', '-ntp', '-Pauth-integration',
            '-Daether.syncContext.named.factory=rwlock-local', '-Dit.test=Phase11Stage3PreflightIT',
            '-l', $preflightLog, 'test-compile', 'failsafe:integration-test', 'failsafe:verify')
        & mvn @preflightArgs
        if ($LASTEXITCODE -ne 0) { throw "Stage 3 专用环境预检失败，日志 $preflightLog" }
        return
    }

    $archive = Join-Path (Join-Path $target $batchId) $env:SHOPPILOT_PHASE11_STAGE3_RUN_ID
    New-Item -ItemType Directory -Path $archive -Force | Out-Null
    $env:SHOPPILOT_PHASE11_STAGE3 = '1'
    $env:SHOPPILOT_PHASE11_STAGE3_REPORT_DIR = $archive
    $mavenArgs = @('-f', (Join-Path $backend 'pom.xml'), '-o', '-B', '-ntp', '-Pauth-integration',
        '-Daether.syncContext.named.factory=rwlock-local',
        '-Djunit.jupiter.execution.parallel.enabled=false',
        '-DargLine=-Djdk.httpclient.disableRetryConnect=true -Djdk.httpclient.enableAllMethodRetry=false',
        '-Dit.test=Phase11PythonHistoryIT', '-Dgroups=phase11-stage3',
        '-l', (Join-Path $archive 'maven.log'), 'test-compile', 'failsafe:integration-test', 'failsafe:verify')
    $started = [DateTime]::UtcNow
    Write-Host "Stage 3 报告目录 $archive"
    & mvn @mavenArgs
    $runExit = $LASTEXITCODE
    $finalBalanceText = & $python @budgetArgs
    $auditExit = $LASTEXITCODE
    if ($finalBalanceText) {
        $finalBalanceText | Set-Content -LiteralPath (Join-Path $archive 'budget-balance.json') -Encoding UTF8
    }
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
        $summary.batch_id -cne $batchId -or $summary.batch_limit -ne $balance.batch_limit -or
        $summary.run_id -cne $env:SHOPPILOT_PHASE11_STAGE3_RUN_ID -or
        -not (Test-Stage3Shutdown $shutdown $batchId $summary.run_id $attempts.Count) -or
        $summary.prior_provider_requests -ne $spent -or $summary.provider_request_limit -ne $requestLimit -or
        $attempts.Count -eq 0 -or $attempts.Count -gt $requestLimit -or
        $attempts.Count -ne $summary.provider_requests) {
        throw "Stage 3 质量门禁或 Provider 请求账本校验失败，请核对 $archive"
    }
    if ($auditExit -ne 0) { throw 'Stage 3 final archive audit failed' }
    $finalBalance = $finalBalanceText | ConvertFrom-Json
    if ($finalBalance.batch_id -cne $batchId -or $finalBalance.spent -ne ($spent + $attempts.Count)) {
        throw 'Stage 3 batch ledger delta does not match its archived Provider requests'
    }
    if (-not $summary.stage3_ready) {
        Write-Host "Stage 3 保持 OPEN：本次范围 $scope 已通过，raw_target_met=$($summary.raw_target_met)。关闭需要全批次证据。"
    }
    Write-Host "Stage 3 $scope 评估及清理通过 $archive"
} finally {
    foreach ($name in $names) { Set-ProcessSetting $name $previous[$name] }
    if ($held) { $mutex.ReleaseMutex() }
    $mutex.Dispose()
}
