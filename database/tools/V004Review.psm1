Set-StrictMode -Version Latest

function ConvertFrom-V004StatusClause {
    param([Parameter(Mandatory)][string]$Clause)

    # 元数据可能用反斜杠转义定界引号，仅在完整的状态字面值两侧接受这种形式。
    $quote = if ($Clause.Contains("\'")) { "\\'" } else { "'" }
    $literal = '(?:(?i:_(?:ascii|utf8mb4|utf8mb3|utf8))\s*)?' + $quote + '(?<value>[A-Z][A-Z_]*)' + $quote
    $pattern = '\A\s*(?<open>\(\s*)*(?i:status\b|\x60status\x60)\s*' +
        '(?<identifierClose>\)\s*)*(?i:IN)\s*\(\s*' + $literal + '\s*(?:,\s*' +
        $literal + '\s*)*\)\s*(?<outerClose>\)\s*)*\z'
    $match = [regex]::Match($Clause, $pattern)
    $opening = $match.Groups['open'].Captures.Count
    $closing = $match.Groups['outerClose'].Captures.Count + $match.Groups['identifierClose'].Captures.Count
    if (-not $match.Success -or $opening -ne $closing) {
        throw 'CHECK must be a positive status IN list of plain ASCII literals.'
    }
    $seen = [Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
    foreach ($capture in $match.Groups['value'].Captures) {
        if (-not $seen.Add($capture.Value)) { throw 'CHECK repeats a status literal.' }
    }
    $values = [string[]]::new($seen.Count)
    $seen.CopyTo($values)
    [Array]::Sort($values, [StringComparer]::Ordinal)
    $values
}

function Get-V004StatusEvidence {
    param([object[]]$Rows, [string[]]$Expected)

    $evidence = [ordered]@{
        table = 'agent_execution'
        constraint = 'ck_execution_status'
        rows = $Rows.Count
        enforced = $null
        clause = $null
        clause_hex = $null
        actual = @()
        expected = $Expected
        passed = $false
        reason = 'expected_one_metadata_row'
        detail = $null
    }
    if ($Rows.Count -eq 1) {
        $evidence.enforced = [string]$Rows[0][1]
        $evidence.clause_hex = [string]$Rows[0][2]
        try {
            $evidence.clause = ConvertFrom-V004Hex $evidence.clause_hex
            $evidence.actual = @(ConvertFrom-V004StatusClause $evidence.clause)
            $evidence.reason = 'status_set_mismatch'
            if ($evidence.enforced -cne 'YES') {
                $evidence.reason = 'check_not_enforced'
            } elseif (($evidence.actual -join ',') -ceq ($Expected -join ',')) {
                $evidence.passed = $true
                $evidence.reason = 'enforced_status_set_matches'
            }
        } catch {
            $evidence.reason = 'unsupported_check_expression'
            $evidence.detail = $_.Exception.Message
        }
    }
    [pscustomobject]$evidence
}

function ConvertFrom-V004Hex {
    param([AllowEmptyString()][string]$Hex)

    if ($Hex -cnotmatch '\A(?:[0-9A-F]{2})*\z') { throw 'Invalid MySQL metadata hex.' }
    $bytes = [byte[]]::new($Hex.Length / 2)
    for ($i = 0; $i -lt $bytes.Length; $i++) {
        $bytes[$i] = [Convert]::ToByte($Hex.Substring(2 * $i, 2), 16)
    }
    ([Text.UTF8Encoding]::new($false,$true)).GetString($bytes)
}

function Get-V004DirectPrivileges {
    param([object[]]$Rows, [string[]]$ShowGrants, [string]$Schema)

    $partial = [Collections.Generic.HashSet[string]]::new([StringComparer]::Ordinal)
    $unclear = $false
    foreach ($grant in $ShowGrants) {
        if ($grant -match '^\s*REVOKE\s+(.+?)\s+ON\s+(.+?)\s+FROM\s+') {
            $privileges = $Matches[1].ToUpperInvariant()
            $scope = $Matches[2].Replace([string][char]96,'')
            if ($scope -ceq ($Schema + '.*')) {
                foreach ($privilege in ($privileges -split '\s*,\s*')) {
                    if ($privilege -in @('ALL', 'ALL PRIVILEGES')) {
                        $unclear = $true
                    } else {
                        [void]$partial.Add($privilege)
                    }
                }
            }
        } elseif ($grant -match '^\s*REVOKE\b') {
            $unclear = $true
        }
    }
    [pscustomobject]@{ Rows = $Rows; PartialRevokes = $partial; Unclear = $unclear }
}

function Test-V004Privilege {
    param($Evidence, [string]$Privilege, [string]$Table = '', [string]$Column = '')

    foreach ($row in $Evidence.Rows) {
        if ($row[2] -cne $Privilege) { continue }
        if ($row[0] -ceq 'GLOBAL' -and -not $Evidence.PartialRevokes.Contains($Privilege)) { return $true }
        if ($row[0] -ceq 'SCHEMA') { return $true }
        if ($Table -and $row[0] -ceq 'TABLE' -and $row[1] -ceq $Table) { return $true }
        if ($Table -and $Column -and $row[0] -ceq 'COLUMN' -and
            $row[1] -ceq ($Table + '.' + $Column)) { return $true }
    }
    $false
}

function Get-V004PermissionGates {
    param($Evidence, [string]$LogBin, [string]$TrustCreators, [string]$SessionAccount,
        [string]$TestAccount, $MigrationAccount)

    $schemaDdl = @('CREATE','SELECT','REFERENCES' | Where-Object {
        -not (Test-V004Privilege $Evidence $_)
    })
    $executionDdl = @('ALTER','INSERT' | Where-Object {
        -not (Test-V004Privilege $Evidence $_ 'agent_execution')
    })
    $hasTrigger = Test-V004Privilege $Evidence 'TRIGGER'
    $hasSuper = @($Evidence.Rows | Where-Object { $_[0] -ceq 'GLOBAL' -and $_[2] -ceq 'SUPER' }).Count -gt 0
    $validFlags = $LogBin -cin @('0','1') -and $TrustCreators -cin @('0','1')
    $requiresSuper = $LogBin -ceq '1' -and $TrustCreators -ceq '0'
    $binlogPassed = $validFlags -and (-not $requiresSuper -or $hasSuper)
    $superRequirement = if ($validFlags) { $requiresSuper }
    $binlogReason = if (-not $validFlags) { 'unrecognized_binlog_settings' }
        elseif ($LogBin -ceq '0') { 'binary_log_disabled' }
        elseif ($TrustCreators -ceq '1') { 'server_trusts_trigger_creators' }
        elseif ($hasSuper) { 'existing_global_super_present' }
        else { 'log_bin_on_trust_off_global_super_not_evidenced' }
    [pscustomobject]@{
        ddl = [pscustomobject]@{
            passed = -not $Evidence.Unclear -and $schemaDdl.Count -eq 0 -and $executionDdl.Count -eq 0
            missing_schema = $schemaDdl
            missing_agent_execution = $executionDdl
            unclear_partial_revokes = $Evidence.Unclear
        }
        trigger = [pscustomobject]@{
            passed = $hasTrigger -and -not $Evidence.Unclear
            direct_schema_or_global_trigger = $hasTrigger
            reason = if ($hasTrigger -and -not $Evidence.Unclear) { 'schema_visibility_evidenced' }
                else { 'schema_trigger_visibility_not_evidenced' }
        }
        binlog = [pscustomobject]@{
            passed = $binlogPassed
            session_kind = if ($MigrationAccount) { 'dba_migration' } else { 'auth_test' }
            session_account = $SessionAccount
            auth_test_account = $TestAccount
            expected_migration_account = $MigrationAccount
            log_bin = $LogBin
            trust_function_creators = $TrustCreators
            requires_global_super = $superRequirement
            direct_global_super = $hasSuper
            reason = $binlogReason
            action = if ($requiresSuper -and -not $hasSuper) {
                if ($MigrationAccount) { 'verify_existing_dba_global_super' }
                else { 'review_with_independent_dba_account' }
            }
        }
    }
}

function Test-V004RecoveryInteger($Value) {
    ($Value -is [int] -or $Value -is [long]) -and $Value -ge 0
}

function ConvertFrom-V004RecoveryTimestamp($Value) {
    if ($Value -is [datetime] -and $Value.Kind -eq [DateTimeKind]::Utc) { return $Value }
    $format = "yyyy-MM-dd'T'HH:mm:ss'Z'"
    [datetime]::ParseExact($Value, $format, [Globalization.CultureInfo]::InvariantCulture,
        [Globalization.DateTimeStyles]'AssumeUniversal, AdjustToUniversal')
}

function Assert-V004RecoveryEvidence {
    param($Evidence, [string]$BackupSha256, [string]$ServerUuid, [string[]]$Tables,
        [System.Collections.IDictionary]$LiveCounts, [string]$BackupName, [string]$SourceMysqlVersion,
        [string]$Database = 'shop_pilot_auth_test')

    if ($Evidence.source_server_uuid -cne $ServerUuid -or
        $Evidence.source_database -cne $Database -or
        $Evidence.restore_database -cne $Database -or
        $Evidence.restore_server_uuid -cnotmatch '\A[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}\z' -or
        $Evidence.restore_server_uuid -eq $ServerUuid -or
        $Evidence.backup_file -cne $BackupName -or $Evidence.backup_file -notmatch '\.sql\z' -or
        $Evidence.backup_sha256 -notmatch '\A[0-9a-f]{64}\z' -or $Evidence.backup_sha256 -ine $BackupSha256 -or
        $Evidence.source_mysql_version -cne $SourceMysqlVersion -or
        $Evidence.restore_mysql_version -cne $Evidence.mysql_version -or
        $Evidence.mysql_version -cne $SourceMysqlVersion -or
        $Evidence.mysql_version -notmatch '\A8\.0\.46(?:\z|[-+])' -or
        $Evidence.table_count -ne 11 -or $Evidence.column_count -ne 135 -or
        $Evidence.restored_table_count -ne 11 -or $Evidence.restored_column_count -ne 135 -or
        $Evidence.receipt_columns -ne 12 -or $Evidence.restore_exit_code -ne 0 -or
        $Evidence.restore_success -isnot [bool] -or -not $Evidence.restore_success -or
        $Evidence.schema_verified -isnot [bool] -or -not $Evidence.schema_verified -or
        [string]::IsNullOrWhiteSpace($Evidence.verified_by)) {
        throw 'Recovery evidence does not prove a matching V003 restore on an isolated server.'
    }
    foreach ($key in @('table_count','column_count','restored_table_count','restored_column_count','receipt_columns',
            'restored_trigger_count','restored_constraint_count','restore_exit_code')) {
        if (-not (Test-V004RecoveryInteger $Evidence.$key)) { throw "Invalid recovery count: $key" }
    }
    $backupTime = ConvertFrom-V004RecoveryTimestamp $Evidence.backup_timestamp
    $verifiedTime = ConvertFrom-V004RecoveryTimestamp $Evidence.verification_timestamp
    if ($verifiedTime -lt $backupTime) { throw 'Recovery verification predates the backup.' }

    $target = $Evidence.restore_target
    if ($target.server_uuid -cne $Evidence.restore_server_uuid -or $target.database -cne $Evidence.restore_database -or
        $target.mysql_version -cne $Evidence.restore_mysql_version -or $target.network_mode -cne 'none' -or
        $target.container -cnotmatch '\Ashoppilot-v003-restore-[0-9a-f]{32}\z' -or
        $target.volume -cne ($target.container + '-data')) {
        throw 'Recovery target identity or isolation evidence does not match.'
    }
    $data = $Evidence.data_validation
    if ($data.method -cne 'mysql80_repeat_dump_sha256' -or $data.restored_dump_sha256 -ine $BackupSha256 -or
        $data.count_queries_passed -isnot [bool] -or -not $data.count_queries_passed) {
        throw 'Recovery requires matching logical dump digests and successful queries.'
    }
    $objectKeys = @('triggers','constraints','checks','foreign_keys','indexes','views','routines','events')
    if (@($data.source_object_counts.PSObject.Properties).Count -ne $objectKeys.Count -or
        @($data.restored_object_counts.PSObject.Properties).Count -ne $objectKeys.Count) {
        throw 'Recovery requires the full object inventory.'
    }
    foreach ($key in $objectKeys) {
        $source = $data.source_object_counts.$key
        $restored = $data.restored_object_counts.$key
        if (-not (Test-V004RecoveryInteger $source) -or -not (Test-V004RecoveryInteger $restored) -or
            $source -ne $restored) { throw "Restored object count does not match: $key" }
    }
    $objects = $data.restored_object_counts
    if ($objects.triggers -ne $Evidence.restored_trigger_count -or $objects.constraints -ne $Evidence.restored_constraint_count -or
        $objects.checks -eq 0 -or $objects.foreign_keys -eq 0 -or $objects.indexes -lt $Tables.Count -or
        $objects.constraints -lt ($objects.checks + $objects.foreign_keys + $Tables.Count)) {
        throw 'Restored object totals do not describe the V003 schema.'
    }
    if (@($Evidence.restored_counts.PSObject.Properties).Count -ne $Tables.Count -or
        @($data.source_counts.PSObject.Properties).Count -ne $Tables.Count -or $LiveCounts.Count -ne $Tables.Count) {
        throw 'Recovery evidence requires an exact V003 table count inventory.'
    }
    foreach ($table in $Tables) {
        $source = $data.source_counts.$table
        $restored = $Evidence.restored_counts.$table
        if (-not $LiveCounts.Contains($table) -or -not (Test-V004RecoveryInteger $source) -or
            -not (Test-V004RecoveryInteger $restored) -or $source -ne $restored -or
            [string]$restored -cne [string]$LiveCounts[$table]) {
            throw ('Restored row count does not match the current V003 baseline: ' + $table)
        }
    }
}

function Assert-V004BusinessTarget {
    param([string]$Database, [string]$ServerHost, [int]$Port, [string]$ServerUuid, [switch]$Identify)

    if ($Database -cnotmatch '\A[a-z][a-z0-9_]{0,63}\z' -or
        $Database -in @('shop_pilot_auth_test','mysql','sys','information_schema','performance_schema') -or
        $ServerHost -notmatch '\A[A-Za-z0-9][A-Za-z0-9.-]{0,252}\z' -or $Port -lt 1 -or $Port -gt 65535 -or
        (-not $Identify -and $ServerUuid -cnotmatch '\A[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}\z')) {
        throw 'Invalid business host, port, schema or expected server UUID.'
    }
}

function Assert-V004BusinessRecovery {
    param($Evidence, [string]$ExpectedHash, [string]$ActualHash, [string[]]$Tables,
        [System.Collections.IDictionary]$LiveSchema, $Preflight)

    if ($ExpectedHash -notmatch '\A[0-9a-f]{64}\z' -or $ExpectedHash -ine $ActualHash -or
        $Evidence.business_v003_contract_verified -isnot [bool] -or -not $Evidence.business_v003_contract_verified -or
        $Evidence.legacy_data_sha256 -notmatch '\A[0-9a-f]{64}\z' -or
        @($Evidence.v003_schema_sha256.PSObject.Properties).Count -ne $Tables.Count -or
        $LiveSchema.Count -ne $Tables.Count) {
        throw 'The explicitly approved backup and verified business V003 contract are required.'
    }
    if ($Preflight.result -cne 'PASS' -or $Preflight.schema -cne 'V003' -or
        $Preflight.database -cne $Evidence.source_database -or $Preflight.server_uuid -cne $Evidence.source_server_uuid -or
        $Preflight.mysql_version -cne $Evidence.source_mysql_version -or $Preflight.backup_sha256 -ine $ActualHash -or
        $Preflight.legacy_data_sha256 -cne $Evidence.legacy_data_sha256 -or
        (ConvertFrom-V004RecoveryTimestamp $Preflight.verification_timestamp) -lt
            (ConvertFrom-V004RecoveryTimestamp $Evidence.verification_timestamp)) {
        throw 'Business pre-Apply data evidence does not match the verified backup.'
    }
    foreach ($table in $Tables) {
        $expected = $Evidence.v003_schema_sha256.$table
        if ($expected -cnotmatch '\A[0-9a-f]{64}\z' -or -not $LiveSchema.Contains($table) -or
            $LiveSchema[$table] -cne $expected) {
            throw "Business V003 schema changed or differs from the frozen contract: $table"
        }
    }
}

Export-ModuleMember -Function ConvertFrom-V004StatusClause, Get-V004StatusEvidence, ConvertFrom-V004Hex,
    Get-V004DirectPrivileges, Test-V004Privilege, Get-V004PermissionGates, Assert-V004RecoveryEvidence,
    Assert-V004BusinessTarget, Assert-V004BusinessRecovery
