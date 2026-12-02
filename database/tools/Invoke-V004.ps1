#requires -Version 5.1
[CmdletBinding()]
param(
    [ValidateSet('Identify','Review','Apply','Verify','Test')][string]$Mode = 'Review',
    [PSCredential]$MigrationCredential,
    [PSCredential]$ApplicationCredential,
    [string]$ExpectedAccount,
    [string]$ExpectedDefiner,
    [string]$BackupFile,
    [string]$RecoveryEvidence,
    [switch]$MigrationApproved,
    [string]$BusinessDatabase,
    [string]$BusinessHost,
    [int]$BusinessPort,
    [string]$ExpectedServerUuid,
    [string]$ExpectedApplicationAccount,
    [string]$ExpectedBackupSha256,
    [string]$BusinessPreflight,
    [switch]$WritersStopped
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$secret = $null
$report = [ordered]@{
    mode=$Mode; result='STOP'; sql_sha256=$null; gates=[ordered]@{}; failed=@()
    show_grants=@(); direct_privileges=@(); error=$null
}
trap {
    $report.error = $_.Exception.Message
    if ($secret) { $report.error = $report.error.Replace($secret,'[redacted]') }
    Write-Output ($report | ConvertTo-Json -Depth 12)
    break
}
Import-Module (Join-Path $PSScriptRoot 'V004Review.psm1') -Force

$root = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..\..')).Path
$db = 'shop_pilot_auth_test'
$testAccount = $db + '@%'
$serverHost = '192.168.82.100'
$serverPort = 3306
$mysql = 'D:\mysql-9.6\bin\mysql.exe'
$utf8 = [Text.UTF8Encoding]::new($false,$true)
$ddlHash = '3d9d6121b2df71156651a57529496172a5a95fc9f5eb1213446aa2a5d9bfe62b'
$baseline = [ordered]@{
    agent_execution=23; agent_tool_receipt=12; chat_message=11; conversation=7
    knowledge_document=23; merchant=6; order_item=11; orders=12
    product=8; refund=12; sys_user=10
}
$additions = [ordered]@{
    session_clarification=25; execution_turn_binding=24
    clarification_transition=12; execution_context_snapshot=18
}
$triggerMessages = [ordered]@{
    trg_clarification_transition_immutable='Clarification transition is immutable'
    trg_execution_context_snapshot_immutable='Execution context snapshot is immutable'
}
$triggerTables = @('clarification_transition','execution_context_snapshot')

function Read-TestValue([string]$Key) {
    $entries = @(foreach ($line in [IO.File]::ReadAllLines((Join-Path $root '.env.java.local'))) {
        $assignment = [regex]::Match($line, '^\s*(?:export\s+)?' + [regex]::Escape($Key) + '\s*=(.*)$')
        if ($assignment.Success) { $assignment.Groups[1].Value }
    })
    if ($entries.Count -ne 1) { throw "$Key missing or duplicated." }
    $value = $entries[0].Trim()
    if ($value.Length -gt 0 -and $value[0] -in @([char]34,[char]39)) {
        if ($value.Length -lt 2 -or $value[-1] -ne $value[0]) { throw "$Key invalid quoting." }
        $value = $value.Substring(1,$value.Length-2)
    } elseif ($value.StartsWith('#') -or $value -match '\s#') {
        throw "$Key invalid assignment."
    }
    if ([string]::IsNullOrWhiteSpace($value) -or $value.IndexOf([char]0) -ge 0) {
        throw "$Key empty or invalid."
    }
    $value
}

function Get-SessionAccount([string]$Database, [PSCredential]$Credential, [string]$Account) {
    if ($Credential) {
        $login = $Credential.UserName
        if ($login -ceq $Database -or $login -cnotmatch '\A[A-Za-z0-9_.-]+\z' -or
            $Account -cnotmatch ('\A' + [regex]::Escape($login) + '@[^@\s]+\z')) {
            throw 'Supply an independent DBA login and its exact CURRENT_USER() value.'
        }
        return [pscustomobject]@{ login=$login; account=$Account; migration_account=$Account }
    }
    $defaultAccount = $Database + '@%'
    if ($Account -and $Account -cne $defaultAccount) { throw 'Default expected account is fixed.' }
    [pscustomobject]@{ login=$Database; account=$defaultAccount; migration_account=$null }
}

function Get-ExpectedStatus([string]$Text) {
    $definition = [regex]::Match($Text,
        "(?im)^\s*(?:ADD\s+)?CONSTRAINT\s+ck_execution_status\s+CHECK\s*\(\s*(status\s+IN\s*\([^)]*\))\s*\)")
    if (-not $definition.Success) { throw 'Migration status definition is missing or unsupported.' }
    ConvertFrom-V004StatusClause $definition.Groups[1].Value
}

function Join-QuotedIdentifiers([string[]]$Names) {
    ($Names | ForEach-Object {
        if ($_ -cnotmatch '\A[a-z0-9_]+\z') { throw 'Unexpected migration identifier.' }
        "'" + $_ + "'"
    }) -join ','
}

function Get-ReviewSql([string]$ForeignKeys, [string]$CheckNames, [string]$NewTables, [string]$TriggerNames) {
@"
SET SESSION time_zone='+00:00', SESSION lock_wait_timeout=30;
SET @grantee=CONCAT(QUOTE(SUBSTRING_INDEX(CURRENT_USER(),'@',1)),
                    '@',QUOTE(SUBSTRING_INDEX(CURRENT_USER(),'@',-1)));
SELECT 'TARGET',DATABASE(),CURRENT_USER(),VERSION(),@@session.time_zone,@@session.foreign_key_checks,
       @@global.log_bin,@@global.log_bin_trust_function_creators,@@global.read_only,@@global.super_read_only,
       @@global.server_uuid,CURRENT_ROLE();
SELECT 'TABLE',t.TABLE_NAME,t.TABLE_TYPE,COALESCE(t.ENGINE,''),COUNT(c.COLUMN_NAME)
FROM information_schema.TABLES t LEFT JOIN information_schema.COLUMNS c
 ON t.TABLE_SCHEMA=c.TABLE_SCHEMA AND t.TABLE_NAME=c.TABLE_NAME
WHERE t.TABLE_SCHEMA=DATABASE() GROUP BY t.TABLE_NAME,t.TABLE_TYPE,t.ENGINE ORDER BY t.TABLE_NAME;
SELECT 'COLUMN',TABLE_NAME,COLUMN_NAME,COLUMN_TYPE,IS_NULLABLE,IF(COLUMN_DEFAULT IS NULL,'NULL','VALUE'),
       COALESCE(CHARACTER_SET_NAME,''),COALESCE(COLLATION_NAME,'')
FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND
 ((TABLE_NAME='conversation' AND COLUMN_NAME IN ('merchant_id','user_id','id'))
 OR (TABLE_NAME='agent_execution' AND COLUMN_NAME IN ('merchant_id','conversation_id','id','execution_source','status'))
 OR (TABLE_NAME='chat_message' AND COLUMN_NAME='id'));
SELECT 'PARTITION',TABLE_NAME,PARTITION_NAME FROM information_schema.PARTITIONS
WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME IN ('conversation','agent_execution','chat_message')
AND PARTITION_NAME IS NOT NULL;
SELECT 'INDEX',TABLE_NAME,INDEX_NAME,GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX),
       MAX(NON_UNIQUE),SUM(SUB_PART IS NOT NULL),SUM(IS_VISIBLE<>'YES'),SUM(INDEX_TYPE<>'BTREE')
FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE()
AND ((TABLE_NAME='conversation' AND INDEX_NAME='uk_conversation_owner_id')
 OR (TABLE_NAME='agent_execution' AND INDEX_NAME='uk_execution_conversation_id')
 OR (TABLE_NAME='chat_message' AND INDEX_NAME='PRIMARY'))
GROUP BY TABLE_NAME,INDEX_NAME;
SELECT 'CHECK',t.ENFORCED,HEX(CONVERT(c.CHECK_CLAUSE USING utf8mb4))
FROM information_schema.TABLE_CONSTRAINTS t JOIN information_schema.CHECK_CONSTRAINTS c
 ON t.CONSTRAINT_SCHEMA=c.CONSTRAINT_SCHEMA AND t.CONSTRAINT_NAME=c.CONSTRAINT_NAME
WHERE t.TABLE_SCHEMA=DATABASE() AND t.TABLE_NAME='agent_execution'
AND t.CONSTRAINT_TYPE='CHECK' AND t.CONSTRAINT_NAME='ck_execution_status';
SELECT 'CONFLICT',TABLE_NAME,CONSTRAINT_TYPE,CONSTRAINT_NAME
FROM information_schema.TABLE_CONSTRAINTS WHERE CONSTRAINT_SCHEMA=DATABASE()
AND ((CONSTRAINT_TYPE='CHECK' AND LOWER(CONSTRAINT_NAME) IN ($CheckNames))
 OR (CONSTRAINT_TYPE='FOREIGN KEY' AND LOWER(CONSTRAINT_NAME) IN ($ForeignKeys)));
SELECT 'TRIGGER',TRIGGER_NAME,EVENT_OBJECT_TABLE,ACTION_TIMING,EVENT_MANIPULATION,
       ACTION_ORIENTATION,HEX(CONVERT(ACTION_STATEMENT USING utf8mb4)),DEFINER
FROM information_schema.TRIGGERS WHERE TRIGGER_SCHEMA=DATABASE()
AND (LOWER(TRIGGER_NAME) IN ($TriggerNames) OR LOWER(EVENT_OBJECT_TABLE) IN ($NewTables));
SELECT 'PRIV','GLOBAL','',PRIVILEGE_TYPE FROM information_schema.USER_PRIVILEGES WHERE GRANTEE=@grantee;
SELECT 'PRIV','SCHEMA','',PRIVILEGE_TYPE FROM information_schema.SCHEMA_PRIVILEGES
 WHERE TABLE_SCHEMA IN (DATABASE(),REPLACE(DATABASE(),'_',CONCAT(CHAR(92),'_'))) AND GRANTEE=@grantee;
SELECT 'PRIV','TABLE',TABLE_NAME,PRIVILEGE_TYPE FROM information_schema.TABLE_PRIVILEGES
 WHERE TABLE_SCHEMA=DATABASE() AND GRANTEE=@grantee;
SELECT 'PRIV','COLUMN',CONCAT(TABLE_NAME,'.',COLUMN_NAME),PRIVILEGE_TYPE
 FROM information_schema.COLUMN_PRIVILEGES WHERE TABLE_SCHEMA=DATABASE() AND GRANTEE=@grantee;
SHOW GRANTS FOR CURRENT_USER();
"@
}

function Read-MysqlRows($Process, [string]$Marker) {
    $result = @{}
    $clock = [Diagnostics.Stopwatch]::StartNew()
    do {
        $remaining = 90000 - $clock.ElapsedMilliseconds
        if ($remaining -le 0) { throw "Evidence timeout before $Marker." }
        $read = $Process.StandardOutput.ReadLineAsync()
        if (-not $read.Wait([int]$remaining)) { throw "Evidence timeout before $Marker." }
        $line = $read.GetAwaiter().GetResult()
        if ($null -eq $line) { throw "mysql.exe ended before $Marker." }
        if ($line -ceq $Marker) { return $result }

        if ($line -cmatch '^(?:GRANT|REVOKE)\s') {
            $key = 'GRANT'
            $row = $line
        } else {
            $row = $line.Split([char]9)
            $key = $row[0]
            if ($key -cnotin @('TARGET','TABLE','COLUMN','PARTITION','INDEX','CHECK','CONFLICT','TRIGGER','PRIV','BAD_STATUS','COUNT','BUSINESS')) {
                throw 'Unexpected mysql.exe evidence row.'
            }
        }
        if (-not $result.ContainsKey($key)) { $result[$key] = [Collections.Generic.List[object]]::new() }
        $result[$key].Add($row)
    } while ($true)
}

function Get-Rows($Rows, [string]$Tag) {
    if ($Rows.ContainsKey($Tag)) { return ,($Rows[$Tag].ToArray()) }
    ,([object[]]@())
}

function Write-MysqlBytes($Process, [byte[]]$Buffer) {
    $pipe = $Process.StandardInput.BaseStream
    $pipe.Write($Buffer,0,$Buffer.Length)
    $pipe.Flush()
}

function Write-MysqlSql($Process, [string]$Sql, [string]$Marker) {
    $suffix = if ($Marker) { "SELECT '$Marker';" } else { '' }
    $nl = [Environment]::NewLine
    Write-MysqlBytes $Process ($utf8.GetBytes($nl + $Sql + $nl + $suffix + $nl))
}

function Get-TableDefinitionHashes($Process) {
    $schema = [ordered]@{}
    $sha = [Security.Cryptography.SHA256]::Create()
    try {
        foreach ($table in $baseline.Keys) {
            $marker = 'SP_V004_TABLE_END'
            Write-MysqlSql $Process "SET SESSION sql_quote_show_create=1; SHOW CREATE TABLE $table;" $marker
            $lines = [Collections.Generic.List[string]]::new()
            $clock = [Diagnostics.Stopwatch]::StartNew()
            do {
                $remaining = 90000 - $clock.ElapsedMilliseconds
                $read = $Process.StandardOutput.ReadLineAsync()
                if ($remaining -le 0 -or -not $read.Wait([int]$remaining)) { throw "Table definition timeout: $table" }
                $line = $read.GetAwaiter().GetResult()
                if ($null -eq $line) { throw "Incomplete table definition: $table" }
                if ($line -ceq $marker) { break }
                $lines.Add($line)
            } while ($true)
            $prefix = $table + [char]9
            if ($lines.Count -lt 2 -or -not $lines[0].StartsWith($prefix,[StringComparison]::Ordinal) -or
                $lines[$lines.Count - 1] -cnotmatch '^\) ENGINE=InnoDB ') { throw "Unexpected table definition: $table" }
            $lines[0] = $lines[0].Substring($prefix.Length)
            $last = $lines.Count - 1
            $lines[$last] = $lines[$last] -creplace '^(\) ENGINE=InnoDB) AUTO_INCREMENT=[0-9]+(?= )','$1'
            $hash = $sha.ComputeHash($utf8.GetBytes(($lines -join "`n")))
            $schema.Add($table,[BitConverter]::ToString($hash).Replace('-','').ToLowerInvariant())
        }
    } finally { $sha.Dispose() }
    $schema
}

function Get-Identity($Rows, [string]$Account, [string]$PinnedUuid, [string]$DiscoveryLogin) {
    $found = Get-Rows $Rows 'TARGET'
    if ($found.Count -ne 1 -or $found[0].Count -ne 12) { throw 'Missing or ambiguous target identity.' }
    $v = $found[0]
    $accountMatches = if ($DiscoveryLogin) {
        $v[2].StartsWith($DiscoveryLogin + '@',[StringComparison]::Ordinal)
    } else { $v[2] -ceq $Account }
    $passed = $v[1] -ceq $db -and $accountMatches -and $v[3] -match '\A8\.0\.46(?:\z|[-+])' -and
        $v[4] -ceq '+00:00' -and $v[5] -ceq '1' -and
        $v[10] -match '\A[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\z' -and
        (-not $PinnedUuid -or $v[10] -ieq $PinnedUuid)
    [pscustomobject]@{
        passed=$passed; database=$v[1]; account=$v[2]; expected_account=$Account; version=$v[3]
        time_zone=$v[4]; foreign_key_checks=$v[5]; log_bin=$v[6]; trust_function_creators=$v[7]
        read_only=$v[8]; super_read_only=$v[9]; server_uuid=$v[10]; active_roles=$v[11]
    }
}

function Get-Inventory($Rows, [bool]$Post) {
    $expected = [ordered]@{}
    foreach ($key in $baseline.Keys) { $expected[$key] = $baseline[$key] }
    if ($Post) { foreach ($key in $additions.Keys) { $expected[$key] = $additions[$key] } }
    $actual = Get-Rows $Rows 'TABLE'
    $actualKeys = @($actual | ForEach-Object { $_[1] })
    $missing = @($expected.Keys | Where-Object { $_ -cnotin $actualKeys })
    $unexpected = @($actualKeys | Where-Object { $_ -cnotin @($expected.Keys) })
    $wrong = @($actual | Where-Object {
        $_[1] -cin @($expected.Keys) -and
        ($_[2] -cne 'BASE TABLE' -or $_[3] -cne 'InnoDB' -or [string]$expected[$_[1]] -cne $_[4])
    })
    [pscustomobject]@{
        passed=$missing.Count -eq 0 -and $unexpected.Count -eq 0 -and
            $wrong.Count -eq 0 -and $actual.Count -eq $expected.Count
        expected=$expected; actual=$actual; missing=$missing; unexpected=$unexpected; mismatched=$wrong
    }
}

function Get-ForeignKeyParents($Rows) {
    $columns = Get-Rows $Rows 'COLUMN'
    $expectedColumns = @(
        'conversation:merchant_id:bigint:NO','conversation:user_id:bigint:NO','conversation:id:bigint:NO',
        'agent_execution:merchant_id:bigint:NO','agent_execution:conversation_id:bigint:NO','agent_execution:id:bigint:NO',
        'chat_message:id:bigint:NO','agent_execution:execution_source:varchar(32):YES',
        'agent_execution:status:varchar(16):NO'
    )
    $actualColumns = @($columns | ForEach-Object { $_[1..4] -join ':' })
    $missing = @($expectedColumns | Where-Object { $_ -cnotin $actualColumns })
    $sourceDefault = @($columns | Where-Object { $_[1] -ceq 'agent_execution' -and
        $_[2] -ceq 'execution_source' -and $_[5] -ceq 'NULL' }).Count -eq 1
    $statusCollation = @($columns | Where-Object { $_[1] -ceq 'agent_execution' -and
        $_[2] -ceq 'status' -and $_[6] -ceq 'ascii' -and $_[7] -ceq 'ascii_bin' }).Count -eq 1
    $partitions = Get-Rows $Rows 'PARTITION'
    $indexes = Get-Rows $Rows 'INDEX'
    $expectedIndexes = @(
        'conversation:uk_conversation_owner_id:merchant_id,user_id,id:0:0:0:0',
        'agent_execution:uk_execution_conversation_id:merchant_id,conversation_id,id:0:0:0:0',
        'chat_message:PRIMARY:id:0:0:0:0'
    )
    $actualIndexes = @($indexes | ForEach-Object { $_[1..7] -join ':' })
    $missingIndexes = @($expectedIndexes | Where-Object { $_ -cnotin $actualIndexes })
    [pscustomobject]@{
        columns = [pscustomobject]@{
            passed=$missing.Count -eq 0 -and $sourceDefault -and $statusCollation -and $partitions.Count -eq 0
            actual=$columns; missing=$missing; execution_source_null_default=$sourceDefault
            status_ascii_bin=$statusCollation; partitions=$partitions
        }
        indexes = [pscustomobject]@{
            passed=$missingIndexes.Count -eq 0 -and $indexes.Count -eq $expectedIndexes.Count
            actual=$indexes; missing=$missingIndexes
        }
    }
}

function Get-PostTriggers($Rows, [string]$Definer) {
    $observed = Get-Rows $Rows 'TRIGGER'
    $entries = @(foreach ($name in $triggerMessages.Keys) {
        $row = @($observed | Where-Object { $_[1] -ceq $name })
        $body = if ($row.Count -eq 1) { ConvertFrom-V004Hex $row[0][6] }
        $definition = "(?i:\ASIGNAL\s+SQLSTATE\s+(?:VALUE\s+)?'45000'\s+SET\s+MESSAGE_TEXT\s*=\s*)'" +
            [regex]::Escape($triggerMessages[$name]) + "'\s*;?\s*\z"
        $targetTable = if ($name -ceq 'trg_clarification_transition_immutable') { $triggerTables[0] }
            else { $triggerTables[1] }
        $actualDefiner = if ($row.Count -eq 1) { $row[0][7] }
        $definerMatches = $actualDefiner -cmatch '\A[^@]+@.+\z' -and
            -not $actualDefiner.StartsWith($db + '@',[StringComparison]::Ordinal) -and
            (-not $Definer -or $actualDefiner -ceq $Definer)
        $passed = $row.Count -eq 1 -and $row[0][2] -ceq $targetTable -and
            ($row[0][3..5] -join ':') -ceq 'BEFORE:UPDATE:ROW' -and $body.Trim() -cmatch $definition -and $definerMatches
        [pscustomobject]@{ name=$name; passed=$passed; body=$body; definer=$actualDefiner; rows=$row }
    })
    [pscustomobject]@{
        passed=$observed.Count -eq 2 -and @($entries | Where-Object { -not $_.passed }).Count -eq 0 -and
            $entries[0].definer -ceq $entries[1].definer
        expected_definer=if ($Definer) { $Definer }; entries=$entries; observed=$observed
    }
}

function Get-TestPermissions($Direct) {
    $allFixtureTables = @('merchant','sys_user','conversation','agent_execution','chat_message') + @($additions.Keys)
    $missing = @(foreach ($table in $allFixtureTables) {
        foreach ($permission in @('SELECT','INSERT','DELETE')) {
            if (-not (Test-V004Privilege $Direct $permission $table)) { "$permission ON $table" }
        }
    })
    $updateColumns = @{clarification_transition='reason'; execution_context_snapshot='policy_version'}
    $missing += @(foreach ($table in $triggerTables) {
        if (-not (Test-V004Privilege $Direct 'TRIGGER' $table)) { "TRIGGER ON $table" }
        if (-not (Test-V004Privilege $Direct 'UPDATE' $table $updateColumns[$table])) {
            "UPDATE ($($updateColumns[$table])) ON $table"
        }
    })
    [pscustomobject]@{ passed=$missing.Count -eq 0 -and -not $Direct.Unclear; missing=$missing }
}

function Invoke-JavaAcceptance {
    $mvn = 'D:\maven_box\apache-maven-3.9.15\bin\mvn.cmd'
    $names = @('AUTH_TEST_DB_PASSWORD','AUTH_TEST_REDIS_PASSWORD','AUTH_TEST_REDIS_USERNAME','JAVA_HOME')
    $previous = @{}
    foreach ($name in $names) { $previous[$name] = [Environment]::GetEnvironmentVariable($name,'Process') }
    Push-Location -LiteralPath (Join-Path $root 'backend-java')
    try {
        $env:JAVA_HOME = 'D:\Java\jdk-17'
        $env:AUTH_TEST_DB_PASSWORD = $secret
        $env:AUTH_TEST_REDIS_PASSWORD = Read-TestValue 'AUTH_TEST_REDIS_PASSWORD'
        [Environment]::SetEnvironmentVariable('AUTH_TEST_REDIS_USERNAME',$null,'Process')
        $common = @('-o','-B','-ntp','-Pauth-integration','-Djunit.jupiter.execution.parallel.enabled=false',
            '-DargLine=-Djdk.httpclient.disableRetryConnect=true -Djdk.httpclient.enableAllMethodRetry=false')
        $integration = @('test-compile','failsafe:integration-test','failsafe:verify')
        & $mvn @common '-Dit.test=AuthV004IT' @integration
        if ($LASTEXITCODE -ne 0) { throw "AuthV004IT failed: $LASTEXITCODE" }
        & $mvn @common '-Dit.test=AgentToolEvidenceIT' @integration
        if ($LASTEXITCODE -ne 0) { throw "V003 regression failed: $LASTEXITCODE" }
        & $mvn @common verify
        if ($LASTEXITCODE -ne 0) { throw "Full auth-integration failed: $LASTEXITCODE" }
    } finally {
        foreach ($name in $names) { [Environment]::SetEnvironmentVariable($name,$previous[$name],'Process') }
        Pop-Location
    }
}

$business = $false
foreach ($parameter in @('BusinessDatabase','BusinessHost','BusinessPort','ExpectedServerUuid','ExpectedApplicationAccount',
    'ExpectedBackupSha256','BusinessPreflight','WritersStopped','ApplicationCredential')) {
    if ($PSBoundParameters.ContainsKey($parameter)) { $business = $true; break }
}
if ($business) {
    Assert-V004BusinessTarget $BusinessDatabase $BusinessHost $BusinessPort $ExpectedServerUuid -Identify:($Mode -eq 'Identify')
    if ($Mode -eq 'Test') { throw 'Business targets cannot execute fixture tests.' }
    $db = $BusinessDatabase
    $serverHost = $BusinessHost
    $serverPort = $BusinessPort
    $report['target_kind'] = 'business'
    if ($Mode -eq 'Identify') {
        if (-not $ApplicationCredential -or $MigrationCredential -or
            $ApplicationCredential.UserName -cnotmatch '\A[A-Za-z0-9_.-]+\z' -or
            $ApplicationCredential.UserName -ceq 'shop_pilot_auth_test') { throw 'Identify requires the business application login.' }
    } else {
        if ($ExpectedApplicationAccount -cnotmatch '\A[A-Za-z0-9_.-]+@[^@\s]+\z' -or -not $MigrationCredential -or
            $MigrationCredential.UserName -ieq ($ExpectedApplicationAccount -split '@')[0] -or
            $MigrationCredential.UserName -ieq 'shop_pilot_auth_test' -or $ApplicationCredential) {
            throw 'Use an independent DBA and the exact observed application CURRENT_USER().'
        }
        if ($Mode -eq 'Verify' -and $ExpectedDefiner -cne $ExpectedAccount) {
            throw 'Business Verify requires the same approved DBA identity as definer.'
        }
    }
    if ($Mode -eq 'Apply' -and (-not $WritersStopped -or -not $BusinessPreflight -or
        $ExpectedBackupSha256 -notmatch '\A[0-9a-f]{64}\z')) {
        throw 'Business Apply requires a stopped write window, preflight evidence and the approved SHA-256.'
    }
} elseif ($Mode -eq 'Identify') { throw 'Identify requires an explicit business target.' }

if ($Mode -eq 'Apply' -and (-not $MigrationCredential -or -not $MigrationApproved -or -not $BackupFile -or -not $RecoveryEvidence)) {
    throw 'Apply needs independent -MigrationCredential, -ExpectedAccount, -MigrationApproved, -BackupFile and -RecoveryEvidence.'
}
if ($Mode -eq 'Test' -and $MigrationCredential) { throw 'Test must use the dedicated auth-test identity.' }
if ($ExpectedDefiner -and $Mode -notin @('Verify','Test')) { throw 'ExpectedDefiner is only used in Verify and Test.' }
if ($Mode -eq 'Identify') {
    $session = [pscustomobject]@{login=$ApplicationCredential.UserName; account=$null}
    $secret = $ApplicationCredential.GetNetworkCredential().Password
} elseif ($MigrationCredential) {
    $session = Get-SessionAccount $db $MigrationCredential $ExpectedAccount
    $secret = $MigrationCredential.GetNetworkCredential().Password
} else {
    $session = Get-SessionAccount $db $null $ExpectedAccount
    $secret = Read-TestValue 'AUTH_TEST_DB_PASSWORD'
}
if ([string]::IsNullOrWhiteSpace($secret) -or $secret.IndexOf([char]0) -ge 0) { throw 'Invalid MySQL credential.' }

$version = & $mysql --version
if ($LASTEXITCODE -ne 0 -or $version -notmatch '\bVer\s+9\.6\.0\b') { throw 'Expected mysql.exe 9.6.0.' }
$bytes = [IO.File]::ReadAllBytes((Join-Path $root 'database\migrations\V004__add_trusted_turn_context.sql'))
$sha = [Security.Cryptography.SHA256]::Create()
try {
    $hex = [BitConverter]::ToString($sha.ComputeHash($bytes)).Replace('-','').ToLowerInvariant()
} finally {
    $sha.Dispose()
}
$report.sql_sha256 = $hex
if ($hex -cne $ddlHash) { throw 'V004 DDL SHA-256 mismatch.' }
$ddl = $utf8.GetString($bytes)
$expectedOld = @(Get-ExpectedStatus ([IO.File]::ReadAllText((Join-Path $root 'database\migrations\V001__initial_schema.sql'))))
$expectedNew = @(Get-ExpectedStatus $ddl)
$fk = @([regex]::Matches($ddl,'(?im)^\s*CONSTRAINT\s+([a-z0-9_]+)\s+FOREIGN KEY') |
    ForEach-Object { $_.Groups[1].Value })
$ck = @([regex]::Matches($ddl,'(?im)^\s*CONSTRAINT\s+([a-z0-9_]+)\s+CHECK') |
    ForEach-Object { $_.Groups[1].Value })
if ($fk.Count -ne 23 -or $ck.Count -ne 14) { throw 'Unexpected V004 constraint inventory.' }
$sqlArgs = @((Join-QuotedIdentifiers $fk), (Join-QuotedIdentifiers $ck),
    (Join-QuotedIdentifiers @($additions.Keys)), (Join-QuotedIdentifiers @($triggerMessages.Keys)))
$reviewSql = Get-ReviewSql @sqlArgs

$report['endpoint'] = [pscustomobject]@{ host=$serverHost; port=$serverPort }
$start = [Diagnostics.ProcessStartInfo]::new()
$start.FileName = $mysql
$start.Arguments = "--no-defaults --no-login-paths --protocol=TCP --host=$serverHost --port=$serverPort" +
    " --database=$db --user=$($session.login)" +
    ' --connect-timeout=5 --ssl-mode=REQUIRED --default-character-set=utf8mb4 --batch --raw --skip-column-names' +
    ' --unbuffered --binary-mode --skip-reconnect --local-infile=0'
$start.UseShellExecute = $false
$start.RedirectStandardInput = $true
$start.RedirectStandardOutput = $true
$start.RedirectStandardError = $true
$start.StandardOutputEncoding = $utf8
$start.StandardErrorEncoding = $utf8
$start.EnvironmentVariables['MYSQL_PWD'] = $secret
$proc = [Diagnostics.Process]::new()
$proc.StartInfo = $start
$started = $false
$done = $false
$ddlSent = $false
$stderrTask = $null

try {
    $started = $proc.Start()
    if (-not $started) { throw 'mysql.exe did not start.' }
    $stderrTask = $proc.StandardError.ReadToEndAsync()
    if ($Mode -eq 'Identify') {
        Write-MysqlSql $proc @'
SET SESSION time_zone='+00:00';
SELECT 'TARGET',DATABASE(),CURRENT_USER(),VERSION(),@@session.time_zone,@@session.foreign_key_checks,
       @@global.log_bin,@@global.log_bin_trust_function_creators,@@global.read_only,@@global.super_read_only,
       @@global.server_uuid,CURRENT_ROLE();
SELECT 'TABLE',TABLE_NAME,TABLE_TYPE,COALESCE(ENGINE,''),''
FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() ORDER BY TABLE_NAME;
'@ 'SP_V004_IDENTIFY'
        $rows = Read-MysqlRows $proc 'SP_V004_IDENTIFY'
        $report.gates['target'] = Get-Identity $rows $null $ExpectedServerUuid $ApplicationCredential.UserName
        if (-not $report.gates['target'].passed) { throw 'Unexpected business application identity or server.' }
        $report['visible_tables'] = Get-Rows $rows 'TABLE'
    } else {
        Write-MysqlSql $proc $reviewSql 'SP_V004_REVIEW_END'
        $rows = Read-MysqlRows $proc 'SP_V004_REVIEW_END'
        $identity = Get-Identity $rows $session.account $ExpectedServerUuid
        $gates = $report.gates
        $gates['target'] = $identity
        $grants = Get-Rows $rows 'GRANT'
        if ($grants.Count -eq 0) { throw 'Missing SHOW GRANTS evidence.' }
        $report.show_grants = $grants
        $privilegeRows = @(foreach ($row in (Get-Rows $rows 'PRIV')) { ,($row[1..3]) })
        $direct = Get-V004DirectPrivileges $privilegeRows $grants $db
        $report.direct_privileges = $direct.Rows
        $post = $Mode -in @('Verify','Test')
        $inventory = Get-Inventory $rows $post
        $parents = Get-ForeignKeyParents $rows
        $expected = if ($post) { $expectedNew } else { $expectedOld }
        $status = Get-V004StatusEvidence (Get-Rows $rows 'CHECK') $expected
        $permissions = Get-V004PermissionGates $direct $identity.log_bin $identity.trust_function_creators `
            $identity.account $testAccount $session.migration_account
        $gates['inventory'] = $inventory
        $gates['parent_columns'] = $parents.columns
        $gates['parent_indexes'] = $parents.indexes
        $gates['status_check'] = $status
        if ($post) {
            $gates['triggers'] = Get-PostTriggers $rows $ExpectedDefiner
            if (-not $MigrationCredential) { $gates['test_permissions'] = Get-TestPermissions $direct }
            if ($business) {
                $gates['definer_privilege'] = $permissions.trigger
            }
        } else {
            $collision = Get-Rows $rows 'CONFLICT'
            $triggers = Get-Rows $rows 'TRIGGER'
            $gates['name_conflicts'] = [pscustomobject]@{
                passed=$collision.Count -eq 0 -and $triggers.Count -eq 0 -and $permissions.trigger.passed
                constraints=$collision; triggers=$triggers; full_trigger_visibility=$permissions.trigger.passed
            }
            $gates['ordinary_ddl'] = $permissions.ddl
            $gates['trigger_privilege'] = $permissions.trigger
            $gates['binlog_trigger_policy'] = $permissions.binlog
            $gates['writable_server'] = [pscustomobject]@{
                passed=$identity.read_only -ceq '0' -and $identity.super_read_only -ceq '0'
                read_only=$identity.read_only; super_read_only=$identity.super_read_only
            }
            $bad = @()
            if ($identity.passed -and $inventory.passed -and $parents.columns.passed) {
                Write-MysqlSql $proc @'
SELECT 'BAD_STATUS',COUNT(*) FROM agent_execution WHERE status IS NULL OR
 BINARY status NOT IN ('RUNNING','SUCCEEDED','PARTIAL','FAILED','INTERRUPTED');
'@ 'SP_V004_STATUS_END'
                $bad = Get-Rows (Read-MysqlRows $proc 'SP_V004_STATUS_END') 'BAD_STATUS'
            }
            $gates['v003_status_data'] = [pscustomobject]@{
                passed=$bad.Count -eq 1 -and $bad[0][1] -ceq '0'
                invalid_rows=if ($bad.Count -eq 1) { $bad[0][1] }
            }
            if ($business -and $identity.passed -and $inventory.passed -and $status.passed) {
                $applicationLogin = ($ExpectedApplicationAccount -split '@')[0]
                $processVisibility = Test-V004Privilege $direct 'PROCESS' ''
                Write-MysqlSql $proc @"
SELECT 'BUSINESS','running',COUNT(*) FROM agent_execution WHERE BINARY status='RUNNING';
SELECT 'BUSINESS','writer_sessions',COUNT(*) FROM information_schema.PROCESSLIST
WHERE ID<>CONNECTION_ID() AND DB=DATABASE() AND (USER='$applicationLogin' OR COMMAND<>'Sleep');
"@ 'SP_V004_BUSINESS_END'
                $activity = @{}
                foreach ($row in (Get-Rows (Read-MysqlRows $proc 'SP_V004_BUSINESS_END') 'BUSINESS')) {
                    $activity.Add($row[1],$row[2])
                }
                $gates['business_activity'] = [pscustomobject]@{
                    passed=$activity.Count -eq 2 -and $processVisibility -and ($Mode -ne 'Apply' -or
                        ($activity['running'] -ceq '0' -and $activity['writer_sessions'] -ceq '0'))
                    running_executions=$activity['running']; writer_sessions=$activity['writer_sessions']
                    direct_global_process=$processVisibility
                    apply_requires_zero=$true
                }
            }
        }
        $report.failed = @($gates.Keys | Where-Object { -not $gates[$_].passed })
        if ($report.failed.Count -gt 0) { throw ('V004 gate failed: ' + ($report.failed -join ', ')) }

        if ($Mode -eq 'Apply') {
            $countSql = (@($baseline.Keys | ForEach-Object { "SELECT 'COUNT','$_',COUNT(*) FROM $_;" })) -join [Environment]::NewLine
            Write-MysqlSql $proc $countSql 'SP_V004_COUNT_END'
            $counts = [ordered]@{}
            foreach ($row in (Get-Rows (Read-MysqlRows $proc 'SP_V004_COUNT_END') 'COUNT')) {
                $counts.Add($row[1],$row[2])
            }
            $evidence = ConvertFrom-Json -InputObject ([IO.File]::ReadAllText($RecoveryEvidence))
            $backup = Get-Item -LiteralPath $BackupFile
            if ($backup -isnot [IO.FileInfo] -or $backup.Extension -ine '.sql' -or $backup.Length -eq 0) {
                throw 'BackupFile must be a non-empty SQL dump file.'
            }
            $backupHash = (Get-FileHash -LiteralPath $backup.FullName -Algorithm SHA256).Hash
            Assert-V004RecoveryEvidence $evidence $backupHash $identity.server_uuid @($baseline.Keys) $counts `
                $backup.Name $identity.version $db
            if ($business) {
                $preflight = ConvertFrom-Json -InputObject ([IO.File]::ReadAllText($BusinessPreflight))
                Assert-V004BusinessRecovery $evidence $ExpectedBackupSha256 $backupHash @($baseline.Keys) `
                    (Get-TableDefinitionHashes $proc) $preflight
            }
            $report['recovery'] = [pscustomobject]@{
                backup_sha256=$backupHash; restore_server_uuid=$evidence.restore_server_uuid
                verification_timestamp=$evidence.verification_timestamp
            }

            # 全部门禁通过后，才向同一个会话发送已经核对哈希的原始字节。
            $ddlSent = $true
            Write-MysqlBytes $proc $bytes
            Write-MysqlSql $proc "SELECT 'SP_V004_DDL_FINISHED';"
        } elseif ($post) {
            Write-MysqlSql $proc @'
SHOW CREATE TABLE agent_tool_receipt;
SHOW CREATE TABLE session_clarification;
SHOW CREATE TABLE execution_turn_binding;
SHOW CREATE TABLE clarification_transition;
SHOW CREATE TABLE execution_context_snapshot;
SHOW CREATE TABLE agent_execution;
SHOW CREATE TRIGGER trg_clarification_transition_immutable;
SHOW CREATE TRIGGER trg_execution_context_snapshot_immutable;
'@
        }
    }

    $proc.StandardInput.Close()
    $outputTask = $proc.StandardOutput.ReadToEndAsync()
    $proc.WaitForExit()
    $output = $outputTask.GetAwaiter().GetResult()
    $done = $true
    $err = $stderrTask.GetAwaiter().GetResult().Replace($secret,'[redacted]').Trim()
    if ($err) { $report['mysql_stderr'] = $err }
    if ($proc.ExitCode -ne 0 -or ($ddlSent -and $output -cnotmatch '(?m)^SP_V004_DDL_FINISHED\r?$')) {
        if ($ddlSent) { Write-Warning 'DDL was sent. Inspect the live schema. Do not replay.' }
        throw "mysql.exe exit=$($proc.ExitCode); completion not confirmed."
    }
    if ($output.Trim()) { $report['mysql_output'] = $output.Replace($secret,'[redacted]').TrimEnd() }
} finally {
    $start.EnvironmentVariables.Remove('MYSQL_PWD')
    if ($started -and -not $done) {
        try { $proc.StandardInput.Close() } catch {}
        if (-not $proc.HasExited -and -not $ddlSent -and -not $proc.WaitForExit(5000)) {
            $proc.Kill()
            $proc.WaitForExit()
        }
        if ($proc.HasExited -and $stderrTask) {
            $failure = $stderrTask.GetAwaiter().GetResult().Replace($secret,'[redacted]').Trim()
            if ($failure) { $report['mysql_stderr'] = $failure }
        }
        if ($ddlSent) { Write-Warning 'DDL was sent. Inspect the live schema. Do not replay.' }
    }
    $proc.Dispose()
}

if ($Mode -eq 'Test') { Invoke-JavaAcceptance }
$report.result = 'PASS'
Write-Output ($report | ConvertTo-Json -Depth 12)
