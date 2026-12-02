#requires -Version 5.1
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
Import-Module (Join-Path $PSScriptRoot '..\V004Review.psm1') -Force
$script:passed = 0

function Assert-That([bool]$Condition, [string]$Name) {
    if (-not $Condition) { throw "FAIL: $Name" }
    $script:passed++
    Write-Output "PASS: $Name"
}

function Assert-Throws([scriptblock]$Operation, [string]$Name) {
    $threw = $false
    try { & $Operation | Out-Null } catch { $threw = $true }
    Assert-That $threw $Name
}

function As-Hex([string]$Value) {
    [BitConverter]::ToString([Text.Encoding]::UTF8.GetBytes($Value)).Replace('-','')
}

$expected = @('FAILED','INTERRUPTED','PARTIAL','RUNNING','SUCCEEDED')
$fixture = ConvertFrom-Json @'
{
    "clause": "(`status` in (_ascii\\\u0027RUNNING\\\u0027,_ascii\\\u0027SUCCEEDED\\\u0027,_ascii\\\u0027PARTIAL\\\u0027,_ascii\\\u0027FAILED\\\u0027,_ascii\\\u0027INTERRUPTED\\\u0027))",
    "clause_hex": "28607374617475736020696E20285F61736369695C2752554E4E494E475C272C5F61736369695C275355434345454445445C272C5F61736369695C275041525449414C5C272C5F61736369695C274641494C45445C272C5F61736369695C27494E5445525255505445445C272929"
}
'@
$result = Get-V004StatusEvidence (,@('CHECK','YES',$fixture.clause_hex)) $expected
Assert-That ($result.passed -and $result.clause -ceq $fixture.clause -and $result.clause_hex -ceq $fixture.clause_hex -and
    ($result.actual -join ',') -ceq ($expected -join ',')) 'Parse the exact MySQL 8.0.46 Review clause and HEX evidence'
$quote = [string][char]96
$plain = "status IN ('RUNNING','SUCCEEDED','PARTIAL','FAILED','INTERRUPTED')"
$formatted = "((($quote" + "status$quote) IN (_ascii'FAILED',_utf8mb4'RUNNING', _utf8'PARTIAL',_utf8mb3'SUCCEEDED','INTERRUPTED')))"
$withNewline = "(status IN (" + [Environment]::NewLine + "'INTERRUPTED','PARTIAL','RUNNING','FAILED','SUCCEEDED'))"
$escaped = "(status IN ( \'INTERRUPTED\', \'PARTIAL\', \'RUNNING\', \'FAILED\', \'SUCCEEDED\' ))"
foreach ($clause in @($plain,$formatted,$withNewline,$escaped)) {
    $row = ,@('CHECK','YES',(As-Hex $clause))
    $result = Get-V004StatusEvidence $row $expected
    Assert-That ($result.passed -and $result.clause -ceq $clause) 'Formatting and transport do not change status membership'
}
foreach ($bad in @(
    "(status NOT IN ('RUNNING','SUCCEEDED','PARTIAL','FAILED','INTERRUPTED'))",
    "(status IN ('RUNNING','SUCCEEDED','PARTIAL','FAILED','INTERRUPTED') OR 1=1)",
    "status IN ('RUNNING','RUNNING','PARTIAL','FAILED','INTERRUPTED')",
    "status IN ('running','SUCCEEDED','PARTIAL','FAILED','INTERRUPTED')",
    "status IN ('RUNNING ','SUCCEEDED','PARTIAL','FAILED','INTERRUPTED')",
    "status IN (_binary'RUNNING','SUCCEEDED','PARTIAL','FAILED','INTERRUPTED')",
    "status IN (N'RUNNING','SUCCEEDED','PARTIAL','FAILED','INTERRUPTED')",
    "status IN (\'RUNNING\','SUCCEEDED','PARTIAL','FAILED','INTERRUPTED')",
    "status IN (\'RUNNING',\'SUCCEEDED\',\'PARTIAL\',\'FAILED\',\'INTERRUPTED\')",
    "status IN ('RUN\NING','SUCCEEDED','PARTIAL','FAILED','INTERRUPTED')",
    "((status IN ('RUNNING','SUCCEEDED','PARTIAL','FAILED','INTERRUPTED'))",
    "statusIN ('RUNNING','SUCCEEDED','PARTIAL','FAILED','INTERRUPTED')",
    "other_column IN ('RUNNING','SUCCEEDED','PARTIAL','FAILED','INTERRUPTED')"
)) {
    Assert-Throws { ConvertFrom-V004StatusClause $bad } ("Reject weakened or unknown grammar: " + $bad)
}
$missing = "status IN ('RUNNING','SUCCEEDED','PARTIAL','FAILED')"
$extra = "status IN ('RUNNING','SUCCEEDED','PARTIAL','FAILED','INTERRUPTED','CLARIFY_REQUIRED')"
$changed = "status IN ('RUNNING','SUCCEEDED','PARTIAL','FAILED','CLARIFY_REQUIRED')"
foreach ($badSet in @($missing,$extra,$changed)) {
    $result = Get-V004StatusEvidence (,@('CHECK','YES',(As-Hex $badSet))) $expected
    Assert-That (-not $result.passed -and $result.reason -ceq 'status_set_mismatch' -and
        $result.actual.Count -gt 0 -and ($result.expected -join ',') -ceq ($expected -join ',')) "Reject a different status set: $badSet"
}
$result = Get-V004StatusEvidence (,@('CHECK','NO',(As-Hex $formatted))) $expected
Assert-That (-not $result.passed -and $result.reason -ceq 'check_not_enforced') 'Reject an unenforced CHECK'
$result = Get-V004StatusEvidence @() $expected
Assert-That (-not $result.passed -and $result.reason -ceq 'expected_one_metadata_row') 'Reject absent metadata'
$result = Get-V004StatusEvidence (@((,@('CHECK','YES',(As-Hex $formatted))),(,@('CHECK','YES',(As-Hex $formatted))))) $expected
Assert-That (-not $result.passed) 'Reject multiple metadata rows'
$result = Get-V004StatusEvidence (,@('CHECK','YES','GG')) $expected
Assert-That (-not $result.passed -and $result.clause_hex -ceq 'GG' -and $result.detail) 'Reject corrupt hex and keep diagnostic evidence'
$unsupported = "(status IN ('RUNNING') OR 1=1)"
$result = Get-V004StatusEvidence (,@('CHECK','YES',(As-Hex $unsupported))) $expected
Assert-That (-not $result.passed -and $result.reason -ceq 'unsupported_check_expression' -and $result.clause -ceq $unsupported -and
    $result.actual.Count -eq 0 -and ($result.expected -join ',') -ceq ($expected -join ',')) 'Unsupported CHECK stops Review with raw and expected values'

$testSchema = 'shop_pilot_auth_test'
$testAccount = $testSchema + '@%'
$dbaAccount = 'offline_dba@192.0.2.5'
$admin = @(foreach ($priv in @('CREATE','ALTER','INSERT','SELECT','REFERENCES','TRIGGER','SUPER')) { ,@('GLOBAL','',$priv) })
$limited = @(foreach ($priv in @('CREATE','ALTER','INSERT','SELECT','REFERENCES','TRIGGER','UPDATE','DELETE')) {
    ,@('SCHEMA','',$priv)
})
$ordinary = Get-V004DirectPrivileges $limited @('GRANT USAGE ON *.* TO current_user') $testSchema
$gates = Get-V004PermissionGates $ordinary '1' '0' $testAccount $testAccount
Assert-That ($gates.ddl.passed -and $gates.trigger.passed -and -not $gates.binlog.passed) 'DDL and TRIGGER privileges do not bypass binlog policy'
Assert-That ($gates.binlog.reason -ceq 'log_bin_on_trust_off_global_super_not_evidenced' -and
    $gates.binlog.session_kind -ceq 'auth_test' -and $gates.binlog.session_account -ceq $testAccount -and
    $gates.binlog.action -ceq 'review_with_independent_dba_account') 'Daily review explicitly identifies the need for a DBA session'
$limitedDba = @($limited | Where-Object { $_[2] -cnotin @('ALTER','INSERT','UPDATE','DELETE') })
$limitedDba += ,@('TABLE','agent_execution','ALTER')
$limitedDba += ,@('TABLE','agent_execution','INSERT')
$dba = $limitedDba + ,@('GLOBAL','','SUPER')
$gates = Get-V004PermissionGates (Get-V004DirectPrivileges $dba @() $testSchema) '1' '0' $dbaAccount $testAccount $dbaAccount
Assert-That ($gates.ddl.passed -and $gates.trigger.passed -and $gates.binlog.passed -and $gates.binlog.requires_global_super -and
    $gates.binlog.session_kind -ceq 'dba_migration' -and $gates.binlog.expected_migration_account -ceq $dbaAccount -and
    $gates.binlog.auth_test_account -ceq $testAccount) 'Scoped migration grants and global SUPER pass in the DBA session'
$withoutSuper = $limitedDba + ,@('GLOBAL','','SET_USER_ID') + ,@('GLOBAL','','SYSTEM_VARIABLES_ADMIN')
$gates = Get-V004PermissionGates (Get-V004DirectPrivileges $withoutSuper @() $testSchema) '1' '0' $dbaAccount $testAccount $dbaAccount
Assert-That (-not $gates.binlog.passed -and $gates.binlog.action -ceq 'verify_existing_dba_global_super') 'DBA label and dynamic privileges do not replace SUPER'
$gates = Get-V004PermissionGates $ordinary '0' '0' $testAccount $testAccount
Assert-That ($gates.binlog.passed -and -not $gates.binlog.requires_global_super) 'Binlog off does not require SUPER'
$gates = Get-V004PermissionGates $ordinary '1' 'unknown' $testAccount $testAccount
Assert-That (-not $gates.binlog.passed -and $gates.binlog.reason -ceq 'unrecognized_binlog_settings') 'Unknown binlog flags fail closed'
$withoutTrigger = @($limited | Where-Object { $_[2] -cne 'TRIGGER' })
$gates = Get-V004PermissionGates (Get-V004DirectPrivileges $withoutTrigger @() $testSchema) '1' '1'
Assert-That ($gates.ddl.passed -and -not $gates.trigger.passed -and $gates.binlog.passed) 'Trigger name visibility remains an independent gate'
$revoke = "REVOKE TRIGGER, SELECT ON $quote$testSchema$quote.* FROM 'review'@'%'"
$revoked = Get-V004DirectPrivileges $admin @($revoke) $testSchema
$gates = Get-V004PermissionGates $revoked '1' '0'
Assert-That (-not $gates.ddl.passed -and -not $gates.trigger.passed -and $gates.binlog.passed) 'Target schema partial revokes are honored'
Assert-That (-not (Test-V004Privilege $revoked 'DELETE' 'clarification_transition')) 'Migration privileges do not grant fixture DELETE'
$scoped = Get-V004DirectPrivileges (,@('TABLE','clarification_transition','UPDATE')) @() $testSchema
Assert-That ((Test-V004Privilege $scoped 'UPDATE' 'clarification_transition') -and
    -not (Test-V004Privilege $scoped 'UPDATE' 'execution_context_snapshot')) 'Fixture permission is table-scoped'
$columnGrant = Get-V004DirectPrivileges (,@('COLUMN','clarification_transition.reason','UPDATE')) @() $testSchema
Assert-That ((Test-V004Privilege $columnGrant 'UPDATE' 'clarification_transition' 'reason') -and
    -not (Test-V004Privilege $columnGrant 'UPDATE' 'clarification_transition' 'version')) 'Column-level fixture UPDATE does not extend to other columns'

$fixtureCounts = [ordered]@{
    agent_execution=5; agent_tool_receipt=2; chat_message=0; conversation=1; knowledge_document=0
    merchant=1; order_item=0; orders=0; product=0; refund=0; sys_user=1
}
$source = '11111111-1111-1111-1111-111111111111'
$restoreUuid = '22222222-2222-2222-2222-222222222222'
$restoreName = 'shoppilot-v003-restore-' + ('0' * 32)
$fixtureFile = 'shop_pilot_auth_test_v003.sql'
$fixtureHash = 'a' * 64
$objectCounts = [pscustomobject]@{ triggers=0; constraints=60; checks=38; foreign_keys=11; indexes=26; views=0; routines=0; events=0 }
$receipt = [pscustomobject]@{
    source_server_uuid=$source; restore_server_uuid=$restoreUuid
    source_database=$testSchema; restore_database=$testSchema; backup_sha256=$fixtureHash; backup_file=$fixtureFile
    mysql_version='8.0.46'; source_mysql_version='8.0.46'; restore_mysql_version='8.0.46'
    backup_timestamp='2026-12-02T12:00:00Z'; verification_timestamp='2026-12-02T12:10:00Z'
    table_count=11; column_count=135; receipt_columns=12; restored_table_count=11; restored_column_count=135
    restore_exit_code=0; schema_verified=$true; verified_by='offline-fixture'; restore_success=$true
    restored_trigger_count=0; restored_constraint_count=60; restored_counts=([pscustomobject]$fixtureCounts)
    restore_target=[pscustomobject]@{
        server_uuid=$restoreUuid; container=$restoreName; volume=($restoreName + '-data'); network_mode='none'
        database=$testSchema; mysql_version='8.0.46'
    }
    data_validation=[pscustomobject]@{
        method='mysql80_repeat_dump_sha256'; restored_dump_sha256=$fixtureHash; count_queries_passed=$true
        source_counts=([pscustomobject]$fixtureCounts); source_object_counts=$objectCounts; restored_object_counts=$objectCounts
    }
}
$fixtureJson = $receipt | ConvertTo-Json -Depth 8
$recoveryInputs = @($fixtureHash, $source, @($fixtureCounts.Keys), $fixtureCounts, $fixtureFile, '8.0.46')
Assert-V004RecoveryEvidence (ConvertFrom-Json $fixtureJson) @recoveryInputs
Assert-That $true 'Restore proof binds file, server identities, dump digests and counts after JSON decoding'
foreach ($recoveryCase in @(
    @{ label='Reject mismatched backup hash'; mutate={param($v) $v.backup_sha256 = 'b' * 64} },
    @{ label='Reject mismatched backup basename'; mutate={param($v) $v.backup_file = 'different.sql'} },
    @{ label='Reject restore on source server'; mutate={param($v) $v.restore_server_uuid = $source} },
    @{ label='Reject mismatched live source MySQL version'; mutate={param($v) $v.source_mysql_version = '8.0.45'} },
    @{ label='Reject a networked restore target'; mutate={param($v) $v.restore_target.network_mode = 'bridge'} },
    @{ label='Reject mismatched restored dump with same row counts'; mutate={param($v) $v.data_validation.restored_dump_sha256 = 'b' * 64} },
    @{ label='Reject mismatched CHECK totals'; mutate={param($v) $v.data_validation.restored_object_counts.checks = 37} },
    @{ label='Reject mismatched restored table counts'; mutate={param($v) $v.restored_counts.agent_tool_receipt = 1} },
    @{ label='Reject missing source table count'; mutate={param($v) $v.data_validation.source_counts.PSObject.Properties.Remove('agent_tool_receipt')} },
    @{ label='Reject string success flag'; mutate={param($v) $v.restore_success = 'true'} },
    @{ label='Reject string restore exit code'; mutate={param($v) $v.restore_exit_code = '0'} },
    @{ label='Reject unverified source and restore object queries'; mutate={param($v) $v.data_validation.count_queries_passed = $false} },
    @{ label='Reject verification predating the backup'; mutate={param($v) $v.verification_timestamp = '2026-12-02T11:59:59Z'} }
)) {
    $variant = ConvertFrom-Json $fixtureJson
    & $recoveryCase.mutate $variant
    Assert-Throws { Assert-V004RecoveryEvidence $variant @recoveryInputs } $recoveryCase.label
}

$runner = Join-Path $PSScriptRoot '..\Invoke-V004.ps1'
$tokens = $null
$errors = $null
$ast = [Management.Automation.Language.Parser]::ParseFile($runner,[ref]$tokens,[ref]$errors)
Assert-That ($errors.Count -eq 0) 'Review launcher syntax parses'
$functions = $ast.FindAll({
    param($node)
    $node -is [Management.Automation.Language.FunctionDefinitionAst] -and
        $node.Name -in @('Get-SessionAccount','Get-Identity','Get-Rows','Get-ExpectedStatus','Get-Inventory',
              'Get-ForeignKeyParents','Read-MysqlRows','Get-PostTriggers',
              'Get-TableDefinitionHashes','Write-MysqlSql','Write-MysqlBytes')
}, $false)
foreach ($function in $functions) {
    . ([scriptblock]::Create($function.Extent.Text))
}
$root = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..\..\..')).Path
$ddl = [IO.File]::ReadAllText((Join-Path $root 'database\migrations\V004__add_trusted_turn_context.sql'))
$v1 = [IO.File]::ReadAllText((Join-Path $root 'database\migrations\V001__initial_schema.sql'))
Assert-That ((@(Get-ExpectedStatus $v1) -join ',') -ceq ($expected -join ',')) 'Old status is extracted from V001, inherited by V003'
Assert-That ((@(Get-ExpectedStatus $ddl) -join ',') -ceq
    'CLARIFY_CLOSED,CLARIFY_REQUIRED,FAILED,INTERRUPTED,PARTIAL,RUNNING,SUCCEEDED') 'New status is extracted from original V004'
$baseline = [ordered]@{ agent_execution=23; agent_tool_receipt=12 }
$additions = [ordered]@{ session_clarification=25 }
$rows = @{
    TABLE = [Collections.Generic.List[object]]::new()
    TARGET = [Collections.Generic.List[object]]::new()
}
$rows.TABLE.Add(@('TABLE','agent_execution','BASE TABLE','InnoDB','23'))
$rows.TABLE.Add(@('TABLE','agent_tool_receipt','BASE TABLE','InnoDB','12'))
$rows.TARGET.Add(@('TARGET',$testSchema,($testSchema + '@%'),'8.0.46','+00:00','1','1','0','0','0',$source,'NONE'))
$db = $testSchema
Assert-That ((Get-Identity $rows ($testSchema + '@%')).passed) 'Tagged client identity matches the pinned auth-test account'
Assert-That (-not (Get-Identity $rows 'unexpected@%').passed) 'Wrong effective account is rejected'
Assert-That ((Get-Inventory $rows $false).passed) 'Tagged V003 inventory parses as one row per table'
$rows.TABLE.Add(@('TABLE','session_clarification','BASE TABLE','InnoDB','25'))
Assert-That (-not (Get-Inventory $rows $false).passed) 'Partial V004 prevents migration replay'
$tab = [string][char]9
$wire = @(
    (@('CHECK','YES',$fixture.clause_hex) -join $tab)
    ("GRANT SELECT ON " + $quote + $testSchema + $quote + ".* TO 'review'@'%'")
    'SP_V004_REVIEW_END'
) -join [Environment]::NewLine
$reader = [pscustomobject]@{ StandardOutput = [IO.StringReader]::new($wire) }
$wireRows = Read-MysqlRows $reader 'SP_V004_REVIEW_END'
Assert-That ((Get-V004StatusEvidence (Get-Rows $wireRows 'CHECK') $expected).passed -and
    (Get-Rows $wireRows 'GRANT').Count -eq 1) 'Read-only batch evidence preserves raw CHECK and grant rows'
$incomplete = [pscustomobject]@{ StandardOutput = [IO.StringReader]::new((@('PRIV','GLOBAL','','SELECT') -join $tab)) }
Assert-Throws { Read-MysqlRows $incomplete 'SP_V004_REVIEW_END' } 'A truncated evidence stream never reaches migration'

$triggerMessages = [ordered]@{
    trg_clarification_transition_immutable='Clarification transition is immutable'
    trg_execution_context_snapshot_immutable='Execution context snapshot is immutable'
}
$triggerTables = @('clarification_transition','execution_context_snapshot')
$rows.TRIGGER = [Collections.Generic.List[object]]::new()
$index = 0
foreach ($name in $triggerMessages.Keys) {
    $body = "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = '$($triggerMessages[$name])'"
    $rows.TRIGGER.Add(@('TRIGGER',$name,$triggerTables[$index],'BEFORE','UPDATE','ROW',(As-Hex $body),$dbaAccount))
    $index++
}
Assert-That ((Get-PostTriggers $rows $dbaAccount).passed) 'Two correct triggers with the exact DBA definer pass'
Assert-That (-not (Get-PostTriggers $rows 'wrong_dba@%').passed) 'Verify rejects unexpected definer'
$rows.TRIGGER[0][7] = $testAccount
Assert-That (-not (Get-PostTriggers $rows '').passed) 'Verify rejects a daily test-account definer'
$rows.TRIGGER[0][7] = 'different_dba@%'
Assert-That (-not (Get-PostTriggers $rows '').passed) 'Verify rejects differing definers without an explicit pin'

$import = $ast.Find({
    param($node)
    $node -is [Management.Automation.Language.CommandAst] -and $node.GetCommandName() -ceq 'Import-Module'
}, $false)
$offlineReview = [scriptblock]::Create($ast.Extent.Text.Substring(0,$import.Extent.StartOffset) +
    [Environment]::NewLine + 'Get-SessionAccount ''shop_pilot_auth_test'' $MigrationCredential $ExpectedAccount')
$jsonOutput = [Collections.Generic.List[string]]::new()
try {
    & $offlineReview -Mode Review -ExpectedAccount 'invalid@offline' | ForEach-Object { $jsonOutput.Add($_) }
    throw 'Invalid Review account did not terminate the script.'
} catch {
    if ($_.Exception.Message -cne 'Default expected account is fixed.') { throw }
}
$report = ConvertFrom-Json ($jsonOutput -join [Environment]::NewLine)
Assert-That ($jsonOutput.Count -eq 1 -and $report.mode -ceq 'Review' -and $report.result -ceq 'STOP' -and
    $report.error -ceq 'Default expected account is fixed.') 'A pre-connection Review failure produces one structured diagnostic JSON'

$fixtureSecret = ConvertTo-SecureString 'offline-fixture' -AsPlainText -Force
$dailyCredential = [PSCredential]::new($testSchema,$fixtureSecret)
$jsonOutput.Clear()
try {
    & $offlineReview -Mode Review -MigrationCredential $dailyCredential -ExpectedAccount $testAccount |
        ForEach-Object { $jsonOutput.Add($_) }
    throw 'The test user was accepted as a migration identity.'
} catch {
    if ($_.Exception.Message -cne 'Supply an independent DBA login and its exact CURRENT_USER() value.') { throw }
}
$report = ConvertFrom-Json ($jsonOutput -join [Environment]::NewLine)
Assert-That ($jsonOutput.Count -eq 1 -and $report.result -ceq 'STOP' -and
    $report.error -ceq 'Supply an independent DBA login and its exact CURRENT_USER() value.') 'Review rejects the daily credential as a DBA before mysql starts'
$dbaCredential = [PSCredential]::new('offline_dba',$fixtureSecret)
$dailySession = Get-SessionAccount $testSchema $null ''
$dbaSession = Get-SessionAccount $testSchema $dbaCredential $dbaAccount
Assert-That ($dailySession.account -ceq $testAccount -and $null -eq $dailySession.migration_account -and
    $dbaSession.login -ceq 'offline_dba' -and $dbaSession.account -ceq $dbaAccount -and
    $dbaSession.migration_account -ceq $dbaAccount) 'Credential selection pins daily and DBA session identities independently'

$business = 'offline_business'
Assert-V004BusinessTarget $business 'db.offline.invalid' 3306 $source
Assert-That $true 'An explicit business target with a pinned server UUID is accepted'
Assert-Throws { Assert-V004BusinessTarget $testSchema 'db.offline.invalid' 3306 $source } 'Auth-test is excluded from business mode'
Assert-Throws { Assert-V004BusinessTarget $business 'db.offline.invalid' 3306 '' } 'Business migration cannot omit the server UUID'
Assert-Throws { Assert-V004BusinessTarget $business 'db.offline.invalid --user=root' 3306 $source } 'Client argument injection is rejected'
Assert-That (-not (Get-Identity $rows ($testSchema + '@%') $restoreUuid).passed) 'A mismatching live UUID cannot pass the identity gate'
Assert-Throws { & $runner -Mode Test -BusinessDatabase $business -BusinessHost 'db.offline.invalid' -BusinessPort 3306 -ExpectedServerUuid $source | Out-Null } 'Business mode cannot execute fixture tests'
Assert-Throws { & $runner -Mode Apply -BusinessDatabase $business -BusinessHost 'db.offline.invalid' -BusinessPort 3306 -ExpectedServerUuid $source -ExpectedApplicationAccount 'app@%' -MigrationCredential $dbaCredential -ExpectedAccount $dbaAccount -MigrationApproved | Out-Null } 'Business Apply needs separate write-window and backup evidence'

$businessProof = ConvertFrom-Json (ConvertTo-Json $receipt -Depth 8)
$businessProof.source_database = $business
$businessProof.restore_database = $business
$businessProof.restore_target.database = $business
Assert-Throws { Assert-V004RecoveryEvidence $businessProof @recoveryInputs } 'Default recovery validator still only accepts the auth-test schema'
Assert-V004RecoveryEvidence $businessProof @recoveryInputs -Database $business
$schemaHashes = [ordered]@{}
foreach ($table in $fixtureCounts.Keys) { $schemaHashes[$table] = 'b' * 64 }
$businessProof | Add-Member -NotePropertyName 'business_v003_contract_verified' -NotePropertyValue $true
$businessProof | Add-Member -NotePropertyName 'legacy_data_sha256' -NotePropertyValue ('c' * 64)
$businessProof | Add-Member -NotePropertyName 'v003_schema_sha256' -NotePropertyValue ([pscustomobject]$schemaHashes)
$preflight = [pscustomobject]@{
    result='PASS'; schema='V003'; database=$business; server_uuid=$source; mysql_version='8.0.46'
    backup_sha256=$fixtureHash; legacy_data_sha256=('c' * 64); verification_timestamp='2026-12-02T12:15:00Z'
}
Assert-V004BusinessRecovery $businessProof $fixtureHash $fixtureHash @($fixtureCounts.Keys) $schemaHashes $preflight
Assert-That $true 'Business approval binds the backup, live schema and pre-Apply data evidence'
Assert-Throws { Assert-V004BusinessRecovery $businessProof ('d' * 64) $fixtureHash @($fixtureCounts.Keys) $schemaHashes $preflight } 'Different approved SHA-256 stops Apply'
$schemaHashes['agent_execution'] = 'e' * 64
Assert-Throws { Assert-V004BusinessRecovery $businessProof $fixtureHash $fixtureHash @($fixtureCounts.Keys) $schemaHashes $preflight } 'Schema drift with equal table counts stops Apply'
$schemaHashes['agent_execution'] = 'b' * 64
$preflight.legacy_data_sha256 = 'e' * 64
Assert-Throws { Assert-V004BusinessRecovery $businessProof $fixtureHash $fixtureHash @($fixtureCounts.Keys) $schemaHashes $preflight } 'Pre-Apply data digest must match the isolated restore'

$baseline = [ordered]@{ merchant=6 }
$utf8 = [Text.UTF8Encoding]::new($false,$true)
$schemaWire = @(
    "merchant`tCREATE TABLE merchant ("
    '  id bigint NOT NULL'
    ') ENGINE=InnoDB AUTO_INCREMENT=19 DEFAULT CHARSET=utf8mb4'
    'SP_V004_TABLE_END'
) -join "`r`n"
$fakeMysql = [pscustomobject]@{
    StandardInput=[pscustomobject]@{ BaseStream=[IO.MemoryStream]::new() }
    StandardOutput=[IO.StringReader]::new($schemaWire)
}
try {
    $canonicalHash = (Get-TableDefinitionHashes $fakeMysql)['merchant']
    Assert-That ($canonicalHash -ceq '1707186b827029f44c2017ef3d3ca0f85680ab05a37dae68e01235107baaf1e1') 'Windows SHOW CREATE transport matches the Linux schema digest'
} finally {
    $fakeMysql.StandardOutput.Dispose()
    $fakeMysql.StandardInput.BaseStream.Dispose()
}

Write-Output "V004 offline checks: $script:passed passed."
