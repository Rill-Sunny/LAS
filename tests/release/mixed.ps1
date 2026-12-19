param([Parameter(Mandatory)][string]$RunDirectory,[Parameter(Mandatory)][ValidatePattern('^sha256:[0-9a-f]{64}$')][string]$OldImage)
. (Join-Path $PSScriptRoot '../system/common.ps1')
$lab=Open-Lab $RunDirectory
Assert-Lab ($lab.context.day -eq 28 -and $lab.settings.MYSQL_DATABASE -eq 'day28_validation') 'Owned Day 28 only'
$history=Lab-Sql $lab 'SELECT version,checksum,success FROM flyway_schema_history ORDER BY installed_rank'
Assert-Lab ($history -match '(?m)^2\s+-906845985\s+1' -and ($history -split '\r?\n').Count -eq 20) 'Review migration history before mixed use'
$old=(docker image inspect $OldImage | ConvertFrom-Json)[0]
$new=(docker image inspect $lab.context.image | ConvertFrom-Json)[0]
Assert-Lab ($old.Config.Labels.'org.opencontainers.image.revision' -eq '5dd40c081fe23d30f7e0058addd1247010963acd' -and
    $new.Config.Labels.'org.opencontainers.image.revision' -eq $lab.context.sourceCommit) 'Unapproved version pair'
$out=[IO.Directory]::CreateDirectory("$($lab.directory)/mixed-$(Get-Date -Format HHmmss)").FullName
& "$RepoRoot/tests/load/reset/reset.ps1" -RunDirectory $RunDirectory
& "$RepoRoot/tests/load/fixtures/prepare.ps1" -RunDirectory $RunDirectory -OutputDirectory $out -Scenario FAULT
$f=Get-Content "$out/fixture.private.json" -Raw|ConvertFrom-Json
$log=[Collections.Generic.List[object]]::new()
$auth=[Convert]::ToBase64String([Text.Encoding]::UTF8.GetBytes($lab.settings.RABBITMQ_USERNAME+':'+$lab.settings.RABBITMQ_PASSWORD))
function Switch-Pair($left,$right,$receiver){
    $file="$out/pair-$($log.Count).json"
    $spec=@{services=@{}}
    foreach($node in 'a','b'){
        $spec.services["app-$node"]=@{image=$(if($node -eq 'a'){$left}else{$right});environment=@{
            SPRING_RABBITMQ_LISTENER_SIMPLE_AUTO_STARTUP=($receiver -eq $node).ToString().ToLowerInvariant()}}
    }
    Save-Lab $file $spec
    [void](Lab-Compose $lab @('-f',$file,'up','-d','--no-deps','--no-build','--pull','never','app-a','app-b'))
    Wait-Lab 'mixed apps' {try{(Invoke-RestMethod ($lab.appA+'/actuator/health')).status -eq 'UP' -and (Invoke-RestMethod ($lab.appB+'/actuator/health')).status -eq 'UP'}catch{$false}} 180
    $cid=(Lab-Compose $lab @('ps','-q',"app-$receiver")).Trim()
    $ip=(docker inspect --format '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' $cid).Trim()
    Wait-Lab "only $receiver consumes payments" {
        $queue=Invoke-RestMethod ($lab.broker+'/api/queues/%2F/las.notification.payment') -Headers @{Authorization='Basic '+$auth}
        $peers=@($queue.consumer_details|ForEach-Object {$_.channel_details.peer_host}|Sort-Object -Unique)
        $peers.Count -eq 1 -and $peers[0] -eq $ip
    } 90
}
function Invoke-Trade($label,[bool]$writerB,$receiver){
    $order=Lab-Post $lab '/ticket-orders' $f.tokens[0] @{sessionId=$f.sessionId;requestId=$label;items=@(@{zoneId=$f.zoneId;allocationMode='AUTO_ASSIGN';quantity=1;acceptNonAdjacent=$true})} -B:$writerB
    $paid=Lab-Post $lab "/ticket-orders/$($order.orderId)/pay" $f.tokens[0] -B:$writerB
    Assert-Lab ($paid.status -eq 'PAID') 'Payment failed'
    $query="SELECT COUNT(*) FROM outbox_event e JOIN consumer_process c ON c.event_id=e.event_id AND c.consumer_name='payment-notification-v1' JOIN notification n ON n.event_id=e.event_id WHERE e.aggregate_id=$($order.orderId) AND e.event_type='PAYMENT_SUCCEEDED' AND e.status='SENT'"
    Wait-Lab $label {(Lab-Sql $lab $query) -eq '1'} 120
    $seen=Lab-Api $lab "/ticket-orders/$($order.orderId)" $f.tokens[0] -method GET -B:(!$writerB)
    Assert-Lab ($seen.body.status -eq 'PAID') 'Peer cannot read order'
    $log.Add(@{direction=$label;order=$order.orderId;solePaymentConsumer=$receiver;notifications=1;observed=[DateTimeOffset]::Now.ToString('o')})
    Save-Lab "$out/trades.json" $log.ToArray()
}
try{
    Switch-Pair $old.Id $new.Id b
    Invoke-Trade 'previous-to-candidate' $false b
    Switch-Pair $old.Id $new.Id a
    Invoke-Trade 'candidate-to-previous' $true a
    Switch-Pair $old.Id $old.Id a
    Invoke-Trade 'after-rollback' $true a
    Wait-Lab 'all published' {(Lab-Sql $lab "SELECT COUNT(*) FROM outbox_event WHERE status<>'SENT'") -eq '0'}
    Assert-Lab ((Lab-Sql $lab 'SELECT COUNT(*) FROM notification') -eq '3' -and (Lab-Sql $lab 'SELECT COUNT(*) FROM consumer_failure') -eq '0') 'Effects missing or duplicated'
    Assert-Lab ((Lab-Sql $lab 'SELECT version,checksum,success FROM flyway_schema_history ORDER BY installed_rank') -eq $history) 'History changed'
    Lab-Reconcile $lab "$out/final"
    Save-Lab "$out/result.json" @{previous=$old.Id;candidate=$new.Id;history=$history;trades=$log.ToArray();differences=0}
    Write-Output "MIXED=$out"
}finally{
    [void](Lab-Compose $lab @('up','-d','--no-deps','--no-build','--pull','never','app-a','app-b'))
}
