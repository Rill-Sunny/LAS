param([Parameter(Mandatory)][string]$RunDirectory,
      [Parameter(Mandatory)][ValidateSet('Daily','Full','Probe')][string]$Mode,
      [ValidateRange(1,5000)][int]$Batch=500)
. (Join-Path $PSScriptRoot '../system/common.ps1')
$lab=Open-Lab $RunDirectory
Assert-Lab ($lab.settings.MYSQL_DATABASE -eq "day$($lab.context.day)_validation" -and
    (Lab-Sql $lab 'SELECT DATABASE()') -eq $lab.settings.MYSQL_DATABASE) 'Unexpected lab'
$folder=[IO.Directory]::CreateDirectory("$($lab.directory)/checks").FullName
$state=if($Mode -eq 'Full'){"$folder/full.json"}else{"$folder/daily.json"}
$report=$null
$guard=[IO.File]::Open("$folder/guard",'OpenOrCreate','ReadWrite','None')
try{
    $previous=if(Test-Path $state){Get-Content $state -Raw|ConvertFrom-Json -DateKind String}
    $out=[IO.Directory]::CreateDirectory("$folder/$Mode-$(Get-Date -Format yyyyMMdd-HHmmss-fff)").FullName
    $report=@{mode=$Mode;source=$lab.context.sourceCommit;previousSuccess=$previous.success;started=[DateTimeOffset]::Now.ToString('o');passed=$false}
    if($Mode -eq 'Full'){
        $report.scope='All business invariants, messaging_reconciliation.sql diagnostic only'
        Lab-Reconcile $lab $out
        $report.differences=0
    }else{
        $last=[long]$previous.through
        $start=[Math]::Max(0L,$last-25)
        $limit=$Batch+($last-$start)
        $open='START TRANSACTION WITH CONSISTENT SNAPSHOT, READ ONLY;'
        if($Mode -eq 'Probe'){
            Assert-Lab ($lab.context.day -eq 30 -and $last -eq 0) 'Use a new Day 30 demo before the first daily pass'
            # Alter one result inside this connection only. Disconnect or ROLLBACK restores it.
            $open="START TRANSACTION; UPDATE ticket_refund_request SET result='PROBE' WHERE status='SUCCEEDED' ORDER BY refund_id LIMIT 1;"
        }
        $rows=Lab-Sql $lab @"
SET SESSION TRANSACTION ISOLATION LEVEL REPEATABLE READ;
$open
WITH page AS (SELECT refund_id,status,processed_at,result FROM ticket_refund_request
 WHERE refund_id>$start ORDER BY refund_id LIMIT $limit)
SELECT p.refund_id, IF((p.status='SUCCEEDED' AND (p.processed_at IS NULL
 OR NOT(p.result <=> 'SIMULATED_REFUND_SUCCEEDED') OR NOT EXISTS
 (SELECT 1 FROM ticket_refund_item i WHERE i.refund_id=p.refund_id)))
 OR EXISTS (SELECT 1 FROM ticket_refund_item i LEFT JOIN ticket t ON t.ticket_id=i.ticket_id
 WHERE i.refund_id=p.refund_id AND (p.status='SUCCEEDED' OR i.status='SUCCEEDED')
 AND (p.status<>'SUCCEEDED' OR i.status<>'SUCCEEDED' OR NOT(i.result <=> p.result)
 OR NOT(i.processed_at <=> p.processed_at) OR NOT(t.status <=> 'REFUNDED')
 OR NOT(t.refunded_at <=> p.processed_at))),1,0)
FROM page p ORDER BY p.refund_id;
ROLLBACK;
"@
        $ids=@();$bad=@()
        foreach($line in ($rows -split '\r?\n')){
            if(!$line){continue}
            Assert-Lab ($line -match '^(\d+)\s+([01])$') 'Malformed audit row'
            $ids+=[long]$Matches[1]
            if($Matches[2] -eq '1'){$bad+=[long]$Matches[1]}
        }
        $report.scope='Refund completion, item results and ticket state. Last 25 IDs overlap. Older updates require full sweep.'
        $report.fromExclusive=$start;$report.through=if($ids.Count){$ids[-1]}else{$last}
        $report.count=$ids.Count;$report.differences=$bad.Count;$report.sample=@($bad|Select-Object -First 10)
        if($Mode -eq 'Probe'){Assert-Lab ($bad.Count -eq 1) 'Expected exactly one injected difference';$report.detected=$true;return}
        Assert-Lab (!$bad.Count) "Refund differences: $($bad.Count)"
    }
    $report.success=[DateTimeOffset]::Now.ToString('o');$report.passed=$true
    Save-Lab "$state.new" $report
    [IO.File]::Move("$state.new",$state,$true)
}finally{
    $guard.Dispose()
    if($report){Save-Lab "$out/run.json" $report;$report|ConvertTo-Json -Compress}
}
