#requires -Version 7.0
[CmdletBinding()]
param(
    [ValidateSet('Quick', 'Contracts', 'Offline', 'Browser')]
    [string] $Suite = 'Quick'
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$python = Join-Path $root 'agent-python/.venv/Scripts/python.exe'
$total = [Diagnostics.Stopwatch]::StartNew()
$results = [Collections.Generic.List[object]]::new()

# 只传递工具运行必需的环境变量，不继承应用凭据、真实评测开关或额外启动参数。
function Invoke-IsolatedCommand([string] $directory, [string] $program, [string[]] $arguments) {
    $info = [Diagnostics.ProcessStartInfo]::new()
    $info.WorkingDirectory = Join-Path $root $directory
    $info.UseShellExecute = $false
    $info.RedirectStandardOutput = $true
    $info.RedirectStandardError = $true
    $info.Environment.Clear()
    foreach ($key in 'SystemRoot','windir','ComSpec','Path','PATHEXT','TEMP','TMP','USERPROFILE',
        'APPDATA','LOCALAPPDATA','ProgramData','ProgramFiles','ProgramFiles(x86)','JAVA_HOME','MAVEN_HOME') {
        $value = [Environment]::GetEnvironmentVariable($key)
        if ($value) { $info.Environment[$key] = $value }
    }
    $info.Environment['PYTHONUTF8'] = '1'
    $info.Environment['PYTHONNOUSERSITE'] = '1'
    $info.Environment['PYTEST_DISABLE_PLUGIN_AUTOLOAD'] = '1'
    $info.Environment['MAVEN_SKIP_RC'] = '1'
    $info.Environment['npm_config_userconfig'] = 'NUL'
    $info.Environment['npm_config_offline'] = 'true'
    $info.Environment['npm_config_update_notifier'] = 'false'
    $info.Environment['NO_COLOR'] = '1'

    $info.FileName = (Get-Command -Name $program -CommandType Application | Select-Object -First 1).Source
    if ($program.EndsWith('.cmd')) {
        # 批处理文件仅接受下方固定的参数，不拼接用户输入。
        $quoted = $arguments | ForEach-Object { '"' + $_ + '"' }
        $info.Arguments = '/d /s /c ""' + $info.FileName + '" ' + ($quoted -join ' ') + '"'
        $info.FileName = $env:ComSpec
    } else {
        foreach ($arg in $arguments) { $info.ArgumentList.Add($arg) }
    }
    $child = [Diagnostics.Process]::Start($info)
    try {
        $stdout = $child.StandardOutput.ReadToEndAsync()
        $stderr = $child.StandardError.ReadToEndAsync()
        while (-not $child.WaitForExit(1000)) { }
        $output = $stdout.Result + "`n" + $stderr.Result
        return @{ Code = $child.ExitCode; Text = $output -replace '\x1b\[[0-9;]*[mK]', '' }
    } finally {
        if (-not $child.HasExited) { $child.Kill($true) }
        $child.Dispose()
    }
}

# 限制 pytest 主进程的网络目标。即使被测代码捕获了异常，出站尝试也会使检查失败。
$pytestRunner = @'
import ipaddress, sys
blocked = False
def guard(event, args):
    global blocked
    if event not in ('socket.connect', 'socket.getaddrinfo'):
        return
    host = args[1][0] if event == 'socket.connect' else args[0]
    if host in ('localhost', b'localhost', None):
        return
    try:
        if ipaddress.ip_address(host).is_loopback:
            return
    except ValueError:
        pass
    blocked = True
    raise PermissionError('Offline check blocked a non-loopback address')
sys.addaudithook(guard)
import pytest
code = pytest.main(sys.argv[1:])
if blocked:
    print('OFFLINE_NETWORK_BLOCKED')
sys.exit(1 if blocked else code)
'@

function Get-SurefireFailureIds([DateTime] $sinceUtc) {
    $dir = Join-Path $root 'backend-java/target/surefire-reports'
    if (-not (Test-Path -LiteralPath $dir)) { return @() }
    $items = [Collections.Generic.List[string]]::new()
    $cutoff = $sinceUtc.AddSeconds(-2)
    foreach ($file in (Get-ChildItem -LiteralPath $dir -Filter 'TEST-*.xml' -File -ErrorAction SilentlyContinue |
        Where-Object { $_.LastWriteTimeUtc -ge $cutoff } | Sort-Object Name)) {
        try {
            [xml]$doc = Get-Content -LiteralPath $file.FullName -Raw -Encoding UTF8
            foreach ($tc in @($doc.testsuite.testcase)) {
                if (-not $tc) { continue }
                $kind = if ($tc.failure) { 'FAIL' } elseif ($tc.error) { 'ERROR' } else { $null }
                if (-not $kind) { continue }
                $cls = ([string]$tc.classname) -replace '[^\w.$]', ''
                $method = ([string]$tc.name) -replace '[^\w.$\[\]-]', ''
                if ($cls -and $method) { $items.Add("SUREFIRE $kind $cls#$method") }
            }
        } catch {
            continue
        }
    }
    return @($items | Select-Object -Unique)
}

function Invoke-CheckStep([string] $name, [string] $command, [scriptblock] $action) {
    $watch = [Diagnostics.Stopwatch]::StartNew()
    $startedUtc = [DateTime]::UtcNow
    Write-Host "[$name] $command"
    $status = 'PASS'
    $detail = ''
    $code = '-'
    try {
        $run = & $action
        $code = $run.Code
        $log = $run.Text
        if ($code -ne 0) { $status = 'FAIL' }
        # 只解析本轮子进程输出，不读取上次构建的报告。
        $summary = switch -Wildcard ($name) {
            'Python*' { '(?m)^(\d+) passed\b' }
            'Java'    { '(?m)^\[INFO\] Tests run: (\d+), Failures: 0, Errors: 0, Skipped: 0\s*$' }
            'Unit'    { '(?m)^[#ℹ]\s+pass (\d+)\s*$' }
            'Browser' { '(?m)^\s*(\d+) passed \(' }
        }
        if ($summary) {
            if ($log -match $summary -and [int]$Matches[1] -gt 0) {
                $passed = [int]$Matches[1]
                $detail = "$passed passed"
            } else {
                $status = 'FAIL'
                $detail = 'Missing successful test summary'
            }
            # 只豁免本文件中编号、原因与 pytest 汇总一一对应的已知失败。
            $knownCount = 0
            if ($name -eq 'Python' -and $Suite -in 'Quick','Offline') {
                $pattern = '(?m)^XFAIL tests[\\/]test_v1_1_decision_cases\.py::test_route\[(?<id>R\d{2}-(?:on|off))\] - V11 \k<id> (?<reason>[a-z-]+)\r?$'
                $known = @([regex]::Matches($log, $pattern) | ForEach-Object {
                    $_.Groups['id'].Value + ' ' + $_.Groups['reason'].Value
                } | Where-Object { $_ -cmatch '^(R0[13]-on read-blocked|R06-(on|off) catalog-missed|R(09|10)-on capability-missed)$' } | Sort-Object -Unique)
                $observed = [regex]::Matches($log, '(?m)^OBSERVE K0[67] literal=(full|partial|none) shop=(full|partial|none)\r?$')
                foreach ($item in $known) { Write-Host "KNOWN $item" }
                foreach ($item in $observed) { Write-Host $item.Value.Trim() }
                $knownCount = $known.Count
                if ($status -eq 'PASS' -and ($observed.Count -ne 2 -or $passed -le 2 -or
                    -not ($observed.Value -match '^OBSERVE K06 ') -or -not ($observed.Value -match '^OBSERVE K07 '))) {
                    $status = 'FAIL'
                    $detail = 'Missing evidence observations'
                } elseif ($status -eq 'PASS') {
                    $detail = "$($passed - $observed.Count) passed, $knownCount known, $($observed.Count) observed"
                }
            }
            $xfailed = if ($log -match '\b(\d+) xfailed\b') { [int]$Matches[1] } else { 0 }
            if ($xfailed -ne $knownCount) {
                $status = 'FAIL'
                $detail = "$xfailed xfailed, $knownCount registered"
            }
            if ($log -match '\b[1-9]\d* (skipped|xpassed|deselected|flaky|did not run)\b|(?:skipped:?|todo|cancelled) [1-9]\d*\b') {
                $status = 'FAIL'
                $detail = $Matches[0]
            }
        }
        if ($status -eq 'FAIL') {
            if ($log -match 'OFFLINE_NETWORK_BLOCKED') {
                $detail = 'Non-loopback network attempt blocked'
            } elseif ($name -like 'Python*' -and $code -eq 5) {
                $detail = 'No tests collected'
            } elseif ($log -match 'offline mode|has not been downloaded|No module named|ModuleNotFoundError|Cannot find module|Executable doesn.t exist|already in use|EADDRINUSE') {
                $status = 'BLOCKED'
                $detail = "$($Matches[0]). See docs/TESTING.md"
            } elseif ($log -match '\b[1-9]\d* (failed|errors?)\b|(?:Failures|Errors): [1-9]\d*\b') {
                $detail = $Matches[0]
            }
            # 仅输出安全的测试标识或文件位置，避免回显断言参数、请求正文、环境变量或日志时间戳。
            $emitted = [Collections.Generic.List[string]]::new()
            if ($name -eq 'Java') {
                foreach ($entry in (Get-SurefireFailureIds $startedUtc)) { $emitted.Add($entry) }
            }
            if ($emitted.Count -eq 0) {
                $locations = '(?m)^(?:FAILED |ERROR )tests[\\/][\w./\\:\[\]-]+|^\[ERROR\]\s+(?:[\w.$]+#[A-Za-z0-9_$\[\]-]+|[\w.$]+\.[A-Za-z0-9_$]+(?::\d+)?)|^[\w./\\-]+\.[A-Za-z][A-Za-z0-9]*:\d+:|^[\w./\\-]+\(\d+,\d+\): error TS\d+|\b[\w-]+\.spec\.ts:\d+'
                foreach ($m in [regex]::Matches($log, $locations)) { $emitted.Add($m.Value) }
            }
            $emitted | Select-Object -Unique | Select-Object -First 8 | ForEach-Object { Write-Host $_ }
        }
    } catch {
        $status = 'BLOCKED'
        $detail = $_.Exception.Message
    }
    $results.Add([pscustomobject]@{
        Step = $name; Status = $status; Exit = $code; Seconds = [math]::Round($watch.Elapsed.TotalSeconds, 2); Detail = $detail
    })
}

function Invoke-PythonCheck([string] $name, [string[]] $files) {
    $options = @('-q', '-rfEx', '-p', 'no:cacheprovider') + $files
    Invoke-CheckStep $name "agent-python: python -B -m pytest $options" {
        Invoke-IsolatedCommand agent-python $python (@('-B','-c',$pytestRunner) + $options)
    }
}

function Invoke-JavaCheck([string] $classes) {
    $options = @('-B','-ntp','-o','-Daether.syncContext.named.factory=rwlock-local',
        '-DargLine=-Djdk.httpclient.disableRetryConnect=true -Djdk.httpclient.enableAllMethodRetry=false',
        '-DfailIfNoTests=true')
    if ($classes) { $options += "-Dtest=$classes" }
    $options += 'test'
    $display = $options | ForEach-Object { if ($_ -match ' ') { "'$_'" } else { $_ } }
    Invoke-CheckStep Java "backend-java: mvn $display" {
        Invoke-IsolatedCommand backend-java mvn.cmd $options
    }
}

function Invoke-FrontendCheck([string] $name, [string[]] $options) {
    Invoke-CheckStep $name "frontend: npm run $options" {
        Invoke-IsolatedCommand frontend npm.cmd (@('run') + $options)
    }
}

Write-Host "ShopPilot $Suite"
if ($Suite -ne 'Browser') { Write-Host 'Browser: OUT_OF_SCOPE' }
try {
    if (-not $IsWindows) { throw 'Requires Windows and PowerShell 7.' }
    if ($Suite -eq 'Quick') { $null = Get-Command git.exe }
    if ($Suite -ne 'Browser') {
        if (-not (Test-Path -LiteralPath $python)) { throw 'agent-python: run uv sync --locked with Python 3.11.' }
        $py = Invoke-IsolatedCommand agent-python $python @('-B','-c','import sys, pytest; print(sys.version_info[:2])')
        if ($py.Code -or $py.Text -notmatch '\(3, 11\)') { throw 'Requires Python 3.11 and pytest. Run uv sync --locked.' }
        $maven = Invoke-IsolatedCommand backend-java mvn.cmd @('-version')
        if ($maven.Code -or $maven.Text -notmatch 'Java version: 17\.') { throw 'Check mvn -version and JAVA_HOME. Requires JDK 17.' }
    }
    if ($Suite -ne 'Contracts') {
        $null = Get-Command npm.cmd
        $node = Invoke-IsolatedCommand frontend node.exe @('--version')
        $version = [version]$node.Text.Trim().TrimStart('v')
        if (!(($version.Major -eq 20 -and $version.Minor -ge 19) -or $version -ge [version]'22.12')) {
            throw 'Requires Node ^20.19.0 or >=22.12.0.'
        }
        $tools = switch ($Suite) {
            Quick { 'tsx' }
            Offline { 'tsx'; 'vite'; 'vue-tsc' }
            Browser { 'playwright' }
        }
        foreach ($tool in $tools) {
            if (-not (Test-Path -LiteralPath "$root/frontend/node_modules/.bin/$tool.cmd")) { throw "Missing $tool. Run npm ci in frontend." }
        }
    }
} catch {
    Write-Host "BLOCKED: $($_.Exception.Message) Suite NOT_RUN. See docs/TESTING.md"
    exit 2
}

if ($Suite -eq 'Quick') {
    Invoke-CheckStep Git 'git diff --check' { Invoke-IsolatedCommand . git.exe @('diff','--check') }
    Invoke-CheckStep Staged 'git diff --cached --check' { Invoke-IsolatedCommand . git.exe @('diff','--cached','--check') }
    Invoke-PythonCheck Python @(
        'tests/test_knowledge_answering.py', 'tests/test_knowledge_retrieval.py',
        'tests/test_v1_1_batch02_catalog_tools.py', 'tests/test_v1_1_provider_adapter_and_catalog_repair.py',
        'tests/test_v1_1_fast_path_and_errors.py', 'tests/test_j01.py',
        'tests/test_v1_1_decision_cases.py'
    )
    Invoke-JavaCheck 'V11FastPathAndErrorContractTests,AgentExecutionStatusControllerTests'
    Invoke-FrontendCheck Unit @('test:unit')
} elseif ($Suite -eq 'Contracts') {
    Invoke-PythonCheck Python @('tests/test_v1_1_fast_path_and_errors.py',
        'tests/test_phase11_typed_plan.py', 'tests/test_phase11_typed_19_scenarios.py')
    Invoke-JavaCheck 'V11FastPathAndErrorContractTests,TypedPlanVectorTests'
} elseif ($Suite -eq 'Offline') {
    Invoke-PythonCheck Python @('--ignore=tests/test_j01_tcp.py')
    Invoke-PythonCheck PythonTCP @('tests/test_j01_tcp.py')
    Invoke-JavaCheck
    Invoke-FrontendCheck Unit @('test:unit')
    Invoke-FrontendCheck Build @('build','--','--outDir','../runtime-data/local-check/dist')
} else {
    Invoke-FrontendCheck Browser @('test:e2e','--','--reporter=dot','--output=../runtime-data/local-check/playwright')
}

$results | Format-Table -AutoSize -Wrap | Out-Host
Write-Host ("{0} elapsed: {1:n2}s" -f $Suite, $total.Elapsed.TotalSeconds)
if ($results.Status -contains 'FAIL') { exit 1 }
if ($results.Status -contains 'BLOCKED') { exit 2 }
exit 0
