param([Parameter(Mandatory)][string]$RunDirectory,[Parameter(Mandatory)][string]$Phase,
    [ValidateSet('S01','S02','S03','S04','S05','S06','S07','S08','S09')][string]$Scenario,
    [ValidateRange(1,300)][int]$Vus=50,[switch]$Cold,[switch]$LastSlot,[switch]$WarmQuota,[switch]$Smoke,
    [switch]$Anonymous,[switch]$Evict,
    [ValidateRange(1,300)][int]$Accounts=$Vus,[ValidateRange(1,100000)][int]$Seats=($Accounts*6),
    [ValidateRange(1,300)][int]$Zones=1,[ValidateSet('contiguous','fragmented')][string]$Layout='contiguous',[switch]$Designated)
. (Join-Path $PSScriptRoot '../system/common.ps1')
$lab=Open-Lab $RunDirectory
Assert-Lab ($Phase -match '^[a-z0-9-]+$') 'Invalid phase'
$label="$Scenario-vu$Vus"+$(if($Cold){'-cold'}else{''})+$(if($LastSlot){'-last-slot'}else{''})
if($Designated){
    Assert-Lab ($Scenario -eq 'S04' -and $Zones -eq 1 -and $Layout -eq 'contiguous') 'Designated comparison requires S04 with one contiguous zone'
    $label+='-designated'
}
if($Scenario -eq 'S04'){
    if($LastSlot -or $Accounts -lt $Vus -or $Zones -gt $Accounts -or [Math]::Floor($Seats/$Zones) -lt 3*[Math]::Ceiling($Accounts/$Zones)){throw 'Invalid quota experiment dimensions'}
    if($PSBoundParameters.Keys | Where-Object {$_ -in 'Accounts','Seats','Zones','Layout'}){$label+="-a$Accounts-s$Seats-z$Zones-$Layout"}
}
$round=Join-Path $lab.directory ($Phase+'/'+$label+'-'+(Get-Date -Format HHmmss))
[void][IO.Directory]::CreateDirectory($round)
Write-Output "PREPARING $round"
& (Join-Path $PSScriptRoot 'reset/reset.ps1') -RunDirectory $RunDirectory
& (Join-Path $PSScriptRoot 'fixtures/prepare.ps1') -RunDirectory $RunDirectory -OutputDirectory $round -Scenario $Scenario -Vus $Vus -LastSlot:$LastSlot -Accounts $Accounts -Seats $Seats -Zones $Zones -Layout $Layout -Designated:$Designated
if($Anonymous -or $Evict){
    Assert-Lab ($Scenario -eq 'S08' -and $lab.settings.MYSQL_DATABASE -eq 'day27_validation') 'S08 isolated reads only'
    if($Evict){
        Assert-Lab $Cold 'Eviction test needs a finite burst'
        $fixture=Get-Content "$round/fixture.private.json" -Raw|ConvertFrom-Json
        foreach($b in $true,$false){
            foreach($path in "/activities/$($fixture.activityId)","/products/$($fixture.productId)"){
                $r=Lab-Api $lab $path $fixture.tokens[0] -method GET -B:$b
                Assert-Lab ($r.status -eq 200) 'Unable to warm views'
            }
        }
        $removed=Lab-Compose $lab @('exec','-T','redis','redis-cli','DEL',"las:activity:$($fixture.activityId)","las:product:$($fixture.productId)")
        Assert-Lab ($removed.Trim() -eq '2') 'Only the two warmed fixture values should be removed'
    }
}
if($WarmQuota){
    Assert-Lab ($Scenario -eq 'S01' -and $lab.settings.MYSQL_DATABASE -eq 'day27_validation') 'Reservation warm-up is for the isolated S01 lab'
    $fixture=Get-Content (Join-Path $round 'fixture.private.json') -Raw|ConvertFrom-Json
    # Separate free session and separate accounts. All warm-up reservations are cancelled via HTTP.
    [void](Lab-Sql $lab "INSERT INTO activity_session(activity_session_id,activity_id,start_time,end_time,capacity,status)
        VALUES(270199,270100,NOW(3)+INTERVAL 24 DAY,NOW(3)+INTERVAL 25 DAY,6,'SCHEDULED');
        INSERT INTO free_session_quota(session_id,capacity,remaining) VALUES(270199,6,6);")
    $created=@()
    for($i=0;$i -lt 8;$i++){
        $reply=Lab-Api $lab '/sessions/270199/reservations' $fixture.tokens[200+$i] -B:($i%2 -eq 1)
        if($i -lt 6){
            Assert-Lab ($reply.status -eq 201 -and $reply.body.reservationId) 'Warm-up reservation failed'
            $created+=$reply.body.reservationId
        }else{
            Assert-Lab ($reply.status -eq 409 -and $reply.body.code -eq 'RESERVATION_QUOTA_EXHAUSTED') 'Warm-up refusal failed'
        }
    }
    for($i=0;$i -lt 6;$i++){
        $reply=Lab-Api $lab ("/reservations/"+$created[$i]+"/cancel") $fixture.tokens[200+$i] -B:($i%2 -eq 1)
        Assert-Lab ($reply.status -eq 200) 'Warm-up cancellation failed'
    }
    Assert-Lab ((Lab-Sql $lab "SELECT COUNT(*) FROM free_reservation WHERE status='ACTIVE'") -eq '0') 'Unexpected active reservation'
    Lab-Reconcile $lab (Join-Path $round 'after-warmup')
    Save-Lab (Join-Path $round 'warmup.json') @{session=270199;created=6;refused=2;cancelled=6}
    Start-Sleep -Seconds 1
}
[void](Lab-Sql $lab 'TRUNCATE TABLE performance_schema.events_statements_summary_by_digest; TRUNCATE TABLE mysql.slow_log;' -Root)
$scripts=@{S01='free-reservation';S02='ticket-payment';S03='seat-contention';S04='purchase-limit';S05='multi-sku-payment';S06='product-limit';S07='duplicate-operations';S08='cache-read';S09='cancellation-async'}
$before=Lab-Sql $lab "SHOW GLOBAL STATUS WHERE Variable_name IN ('Innodb_row_lock_waits','Innodb_row_lock_time','Threads_created','Questions');" -Root
$sourceFiles=@(Get-ChildItem (Join-Path $PSScriptRoot '.') -Recurse -File|ForEach-Object{@{path=$_.FullName.Substring($RepoRoot.Length+1);hash=(Get-FileHash $_.FullName).Hash}})
Save-Lab (Join-Path $round 'workload-source.json') $sourceFiles
$sampler=Start-Process (Get-Process -Id $PID).Path -ArgumentList @('-NoProfile','-File',('"'+(Join-Path $PSScriptRoot 'collect.ps1')+'"'),'-RunDirectory',('"'+$RunDirectory+'"'),'-OutputDirectory',('"'+$round+'"')) -WindowStyle Hidden -PassThru
function Save-CpuBudget([string]$side){
    foreach($node in 'app-a','app-b'){
        $stats=Lab-Compose $lab @('exec','-T',$node,'cat','/sys/fs/cgroup/cpu.stat')
        $stats|Set-Content "$round/$node-$side.cpu"
    }
}
$transactionRound=$Scenario -in 'S02','S03','S04','S05','S06'
if($transactionRound){ Save-CpuBudget 'before' }
$started=[DateTimeOffset]::UtcNow
$args=@('run','--rm','--pull','never','--network',($lab.context.project+'_backend'),'-v',($RepoRoot+':/work:ro'),'-v',($round+':/results'),'-e','FIXTURE_FILE=/results/fixture.private.json','-e',"VUS=$Vus",'-e',"SCENARIO=$Scenario",'-e',('RUN_ID='+$label))
if($Anonymous){$args+=@('-e','ANONYMOUS=1')}
if($Cold){$args+=@('-e','MODE=cold')};if($Smoke){$args+=@('-e','WARMUP=5s','-e','DURATION=10s')}
$args+=@('grafana/k6:1.8.1','--log-format','raw','run',('/work/tests/load/scenarios/'+$scripts[$Scenario]+'.js'))
Write-Output "RUNNING $label ($Phase)"
try{
    $result=Invoke-Program docker $args -AllowFailure -OutputFile (Join-Path $round 'k6-output.log')
    $result.Error|Set-Content (Join-Path $round 'k6-error.log') -Encoding utf8
    $httpFinished=[DateTimeOffset]::UtcNow
    if($transactionRound){
        Save-CpuBudget 'after'
        $since=$started.ToString('o')
        $requests=(Lab-Compose $lab @('logs','--no-log-prefix','--no-color','--since',$since,'app-a','app-b')) -split '\r?\n'
        $requests | Where-Object {$_ -match '"message":"Ticket payment request timing"|"message":"Product payment request timing"'} |
            Set-Content "$round/request-timings.jsonl"
    }
    if($Scenario -ne 'S08'){
        Get-Content -LiteralPath (Join-Path $round 'k6-error.log'),(Join-Path $round 'k6-output.log') |
            Where-Object { $_.StartsWith('ATTEMPT ') } | ForEach-Object { $_.Substring(8) } |
            Set-Content (Join-Path $round 'attempts.jsonl')
    }
    if($Scenario -eq 'S09'){Wait-Lab 'cancellation final convergence' {(Lab-Sql $lab "SELECT COUNT(*) FROM cancellation_batch WHERE status='COMPLETED';") -eq '1'} 240}
    Wait-Lab 'outbox publication convergence' {(Lab-Sql $lab "SELECT COUNT(*) FROM outbox_event WHERE status<>'SENT';") -eq '0'} 120
    $assertionFailure=$null
    try{$business=& (Join-Path $PSScriptRoot 'assert-round.ps1') -RunDirectory $RunDirectory -OutputDirectory $round}
    catch{
        $assertionFailure=$_.Exception.Message
        $business=Get-Content (Join-Path $round 'business-result.json') -Raw|ConvertFrom-Json
        (Lab-Compose $lab @('logs','--no-color','--since','5m','app-a','app-b'))|Set-Content (Join-Path $round 'failure-app.log')
        Save-Lab (Join-Path $round 'assertion-failure.json') @{passed=$false;message=$assertionFailure}
    }
    $finished=[DateTimeOffset]::UtcNow
    $summary=Get-Content (Join-Path $round 'k6-summary.json') -Raw|ConvertFrom-Json
    $duration=if($Scenario -eq 'S08' -and -not $Cold){if($Smoke){10}else{300}}else{$summary.state.testRunDurationMs/1000}
    $newEffects=switch($Scenario){
        'S01'{$business.reservations}
        {$_ -in 'S02','S03','S04'}{$business.paidOrders}
        'S05'{$business.productPaid-1} # the competing order was paid before k6
        'S06'{$business.productPaid}
        'S07'{$business.paidOrders-1+$business.refunds} # one pre-paid refund fixture
        'S08'{0}
        'S09'{$business.refunds}
    }
    $after=Lab-Sql $lab "SHOW GLOBAL STATUS WHERE Variable_name IN ('Innodb_row_lock_waits','Innodb_row_lock_time','Threads_created','Questions'); SELECT DIGEST_TEXT,COUNT_STAR,SUM_TIMER_WAIT/1000000000000 seconds_total,AVG_TIMER_WAIT/1000000000 avg_ms,SUM_LOCK_TIME/1000000000000 lock_seconds,SUM_ROWS_EXAMINED FROM performance_schema.events_statements_summary_by_digest WHERE SCHEMA_NAME=DATABASE() ORDER BY SUM_TIMER_WAIT DESC LIMIT 25; SELECT start_time,query_time,lock_time,rows_sent,rows_examined,CONVERT(sql_text USING utf8mb4) FROM mysql.slow_log WHERE db=DATABASE() ORDER BY query_time DESC LIMIT 30;" -Root
    $after|Set-Content (Join-Path $round 'mysql-after.txt') -Encoding utf8
    Lab-Sql $lab "SELECT DIGEST_TEXT,COUNT_STAR,SUM_ROWS_SENT,SUM_ROWS_EXAMINED,SUM_TIMER_WAIT/1000000000,SUM_LOCK_TIME/1000000000,MAX_TIMER_WAIT/1000000000 FROM performance_schema.events_statements_summary_by_digest WHERE SCHEMA_NAME=DATABASE() AND DIGEST_TEXT IS NOT NULL ORDER BY SUM_TIMER_WAIT DESC;" -Root |
        Set-Content (Join-Path $round 'statements.tsv') -Encoding utf8
    (Lab-Compose $lab @('exec','-T','redis','redis-cli','INFO','memory')) -split '\r?\n' |
        Where-Object {$_ -match '^used_memory:'} | Set-Content (Join-Path $round 'redis-memory.txt')
    $before|Set-Content (Join-Path $round 'mysql-before.txt') -Encoding utf8
    if($Scenario -eq 'S01'){
        $since=$started.ToString('yyyy-MM-ddTHH:mm:ss.fffZ')
        $lines=(Lab-Compose $lab @('logs','--no-log-prefix','--no-color','--since',$since,'app-a','app-b')) -split '\r?\n'
        $lines | Where-Object { $_ -match '"message":"Free reservation quota timing"' } |
            Set-Content (Join-Path $round 'quota-phases.jsonl')
    }
    if($Scenario -in 'S02','S03','S04','S07'){
        $since=$started.ToString('yyyy-MM-ddTHH:mm:ss.fffZ')
        $lines=(Lab-Compose $lab @('logs','--no-log-prefix','--no-color','--since',$since,'app-a','app-b')) -split '\r?\n'
        $lines | Where-Object { $_ -match '"message":"Ticket payment phases"' } |
            Set-Content (Join-Path $round 'payment-phases.jsonl')
    }
    $auditFile=Join-Path $round 'after/reconciliation.json'
    $auditDifferences=if(Test-Path $auditFile){(Get-Content $auditFile -Raw|ConvertFrom-Json|Where-Object {-not $_.diagnostic}|Measure-Object differences -Sum).Sum}else{$null}
    Save-Lab (Join-Path $round 'result.json') @{phase=$Phase;scenario=$Scenario;vus=$Vus;cold=[bool]$Cold;anonymous=[bool]$Anonymous;evicted=[bool]$Evict;smoke=[bool]$Smoke;lastSlot=[bool]$LastSlot;startedAt=$started.ToString('o');httpFinishedAt=$httpFinished.ToString('o');finishedAt=$finished.ToString('o');durationSeconds=$duration;convergenceSeconds=($finished-$started).TotalSeconds;exitCode=$result.ExitCode;requests=$summary.metrics.measured_requests.values.count;rps=$summary.metrics.measured_requests.values.count/$duration;newBusinessEffects=$newEffects;effectiveTps=$newEffects/$(if($Scenario -eq 'S09'){($finished-$started).TotalSeconds}else{$duration});latency=$summary.metrics.measured_latency.values;successLatency=$summary.metrics.successful_latency.values;technicalErrors=$summary.metrics.technical_errors.values;businessChecks=$summary.metrics.business_checks.values;accepted=$summary.metrics.accepted_responses.values.count;expectedRefusals=$summary.metrics.expected_refusals.values.count;assertionFailure=$assertionFailure;databaseDifferences=$auditDifferences;sourceCommit=$lab.context.sourceCommit;imageId=(Invoke-Program docker @('image','inspect',$lab.context.image,'--format','{{.Id}}')).Output.Trim()}
    Assert-Lab (-not $assertionFailure) "Business assertion failed: $assertionFailure; inspect $round"
    Assert-Lab ($result.ExitCode -eq 0) "k6 failed ($($result.ExitCode)); inspect $round"
    Write-Output "PASSED $round"
}finally{
    [IO.File]::WriteAllText((Join-Path $round 'sampling.stop'),'stop')
    if(-not $sampler.WaitForExit(15000)){$sampler.Kill()}
    $sampler.Dispose()
}
