param([Parameter(Mandatory)][string]$Source,[Parameter(Mandatory)][string]$Recovery,[Parameter(Mandatory)][string]$BackupRoot)
. (Join-Path $PSScriptRoot '../system/common.ps1')
$src=Open-Lab $Source
$dst=Open-Lab $Recovery
Assert-Lab ($src.context.day -eq 28 -and $dst.context.day -eq 29 -and $src.context.sourceCommit -eq $dst.context.sourceCommit -and
    $src.context.image -eq $dst.context.image -and (Lab-Sql $src 'SELECT DATABASE()') -eq 'day28_validation' -and
    (Lab-Sql $dst 'SELECT DATABASE()') -eq 'day29_validation' -and $dst.settings.MYSQL_USER -eq 'day29_app') 'Separate source and recovery labs required'
$runId=[Guid]::NewGuid().ToString('N')
$target="las_restore_$runId"
$out=[IO.Directory]::CreateDirectory("$Source/recovery-$runId").FullName
$backup=Join-Path $BackupRoot "$target/backup.sql"
$history=[Collections.Generic.List[object]]::new()
function Record-Step($name){
    $now=[DateTimeOffset]::UtcNow
    $history.Add(@{step=$name;at=$now.ToString('o')})
    Save-Lab "$out/times.json" $history.ToArray()
    $now
}
function Read-Snapshot($lab,$database){
    $names=Invoke-DatabaseSql -Compose $lab.compose -Sql 'SHOW TABLES;' -Root -Database $database
    $hashes=@{}
    foreach($name in ($names -split '\r?\n')){
        Assert-Lab ($name -match '^[a-z_]+$') 'Unexpected table'
        # Server-side JSON distinguishes nulls, empty strings and arbitrary field separators.
        $columns=Invoke-DatabaseSql -Compose $lab.compose -Sql "SELECT GROUP_CONCAT(CONCAT(CHAR(96),column_name,CHAR(96)) ORDER BY ordinal_position) FROM information_schema.columns WHERE table_schema=DATABASE() AND table_name='$name'" -Root -Database $database
        Assert-Lab ($columns -match '^[a-z0-9_,`]+$') 'Unexpected columns'
        $rows=Invoke-DatabaseSql -Compose $lab.compose -Sql "SELECT SHA2(CAST(JSON_ARRAY($columns) AS CHAR),256) AS digest FROM $name ORDER BY digest;" -Root -Database $database
        $hashes[$name]=@{count=$(if($rows){@($rows -split '\r?\n').Count}else{0});hash=[Convert]::ToHexString([Security.Cryptography.SHA256]::HashData([Text.Encoding]::UTF8.GetBytes($rows)))}
    }
    $hashes
}
function New-Purchase($lab,$key){
    $order=Lab-Post $lab '/product-orders/confirm' $f.tokens[1] @{requestId=$key;items=@(@{skuId=$f.skuA;quantity=1})}
    $paid=Lab-Post $lab "/product-orders/$($order.orderId)/pay" $f.tokens[1]
    Assert-Lab ($paid.status -eq 'PAID') 'Purchase failed'
    [long]$order.orderId
}
function Wait-App($url){
    Wait-Lab 'ready' {try{(Invoke-RestMethod ($url+'/actuator/health') -TimeoutSec 4).status -eq 'UP'}catch{$false}} 180
}
[void](Lab-Compose $dst @('stop','app-a','app-b'))
& "$RepoRoot/tests/load/reset/reset.ps1" -RunDirectory $Source
& "$RepoRoot/tests/load/fixtures/prepare.ps1" -RunDirectory $Source -OutputDirectory $out -Scenario FAULT
$f=Get-Content "$out/fixture.private.json" -Raw|ConvertFrom-Json
$beforeId=New-Purchase $src "before-$runId"
Wait-Lab 'published' {(Lab-Sql $src "SELECT COUNT(*) FROM outbox_event WHERE status<>'SENT'") -eq '0'}
$container=$null
try{
    [void](Lab-Compose $src @('stop','app-a','app-b'))
    Lab-Reconcile $src "$out/source"
    $before=Read-Snapshot $src $src.settings.MYSQL_DATABASE
    Save-Lab "$out/before.json" $before
    $snapshot=Record-Step snapshot
    & "$DeployRoot/scripts/backup-db.ps1" -Project $src.context.project -EnvFile $src.context.envFile -OutputFile $backup
    $saved=Record-Step saved
    [void](Lab-Compose $src @('start','app-a','app-b'))
    Wait-App $src.appA
    $marker=New-Purchase $src "after-$runId"
    Assert-Lab ($marker -ne $beforeId) 'Invalid boundary'
    $placed=Record-Step marker
    $loss=Record-Step outage
    [void](Lab-Compose $src @('stop','app-a','app-b'))
    foreach($url in $src.appA,$src.appB){
        $up=$false
        try{$up=(Invoke-RestMethod ($url+'/actuator/health') -TimeoutSec 3).status -eq 'UP'}catch{}
        Assert-Lab (!$up) 'Source still online'
    }
    $detected=Record-Step detected
    $hash=(Get-FileHash $backup).Hash
    Assert-Lab ($hash -eq (Get-Content "$backup.json" -Raw|ConvertFrom-Json).sha256) 'Bad copy'
    $decision=Record-Step decision
    & "$DeployRoot/scripts/restore-db.ps1" -Project $dst.context.project -EnvFile $dst.context.envFile -BackupFile $backup -TargetDatabase $target
    $restored=Record-Step imported
    $after=Read-Snapshot $dst $target
    Save-Lab "$out/after.json" $after
    Assert-Lab ($before.Count -eq $after.Count) 'Table count differs'
    foreach($name in $before.Keys){Assert-Lab ($before[$name].hash -eq $after[$name].hash) "Different table $name"}
    function Target-Query($sql){Invoke-DatabaseSql -Compose $dst.compose -Sql $sql -Root -Database $target}
    Assert-Lab ((Target-Query "SELECT COUNT(*) FROM product_order WHERE order_id=$beforeId AND status='PAID'") -eq '1' -and
        (Target-Query "SELECT COUNT(*) FROM product_order WHERE request_id='after-$runId'") -eq '0') 'Boundary failed'
    Lab-Reconcile $dst "$out/imported" $target
    [void](Lab-Sql $dst "GRANT ALL PRIVILEGES ON $target.* TO 'day29_app'@'%'" -Root)
    $id=(Lab-Compose $dst @('ps','-a','-q','app-a')).Trim()
    $envText=(Invoke-Program docker @('inspect',$id,'--format','{{range .Config.Env}}{{println .}}{{end}}')).Output
    $envText=$envText.Replace('/day29_validation?',"/${target}?")
    Assert-Lab ($envText.Contains("/${target}?")) 'URL replacement failed'
    $envText=[regex]::Replace($envText,'(?m)^JWT_SECRET_BASE64=.*$','JWT_SECRET_BASE64='+$src.settings.JWT_SECRET_BASE64)
    $envText+="`nCACHE_REDIS_KEY_PREFIX=restore:$target`:`nMESSAGING_RABBIT_NAME_PREFIX=restore.$target.`n"
    $private=Join-Path $out '.env.restore'
    [IO.File]::WriteAllText($private,$envText,[Text.UTF8Encoding]::new($false))
    $argsBase=@('--pull','never','--network',($dst.context.project+'_backend'),'--env-file',$private)
    [void](Invoke-Program docker (@('run','--rm')+$argsBase+@($dst.context.image,'migrate')) -OutputFile "$out/migrate.log")
    $validated=Record-Step validated
    $container=(Invoke-Program docker (@('run','-d','-p','127.0.0.1::8080')+$argsBase+@($dst.context.image))).Output.Trim()
    $endpoint=(docker port $container 8080).Trim()
    Assert-Lab ($endpoint -match '^127\.0\.0\.1:\d+$') 'Loopback only'
    Wait-App "http://$endpoint"
    $ready=Record-Step ready
    $dst.appA="http://$endpoint"
    $product=Lab-Api $dst "/products/$($f.productId)" -method GET
    Assert-Lab ($product.status -eq 200) 'Traffic switch failed'
    $switched=Record-Step switched
    $first=New-Purchase $dst "recovery-$runId"
    Assert-Lab ((Target-Query "SELECT COUNT(*) FROM product_order WHERE order_id=$first AND status='PAID' AND request_id='recovery-$runId'") -eq '1') 'New transaction not durable'
    $paid=Record-Step paid
    Wait-Lab 'recovery outbox drained' {(Target-Query "SELECT COUNT(*) FROM outbox_event WHERE status<>'SENT'") -eq '0'} 120
    Lab-Reconcile $dst "$out/final" $target
    $end=Record-Step reconciled
    Save-Lab "$out/result.json" @{image=$dst.context.image;sha256=$hash;source=$src.context.project;destination=$dst.context.project;tables=$before.Count;before=$beforeId;marker=$marker;markerRestored=$false;first=$first;tableDifferences=0;sqlDifferences=0;timeline=$history.ToArray();seconds=@{
        backup=($saved-$snapshot).TotalSeconds;rpo=($loss-$snapshot).TotalSeconds;detection=($detected-$loss).TotalSeconds;decision=($decision-$detected).TotalSeconds;import=($restored-$decision).TotalSeconds;validation=($validated-$restored).TotalSeconds;startup=($ready-$validated).TotalSeconds;switch=($switched-$ready).TotalSeconds;trade=($paid-$switched).TotalSeconds;reconcile=($end-$paid).TotalSeconds;rto=($paid-$loss).TotalSeconds;total=($end-$loss).TotalSeconds}}
    Write-Output "RECOVERY=$out"
}finally{
    if($container){[void](Invoke-Program docker @('stop',$container) -AllowFailure)}
    [void](Lab-Compose $src @('start','app-a','app-b'))
}
