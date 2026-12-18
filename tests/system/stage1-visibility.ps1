# Only run in a fresh, disposable Day 27 lab. Uses the real HTTP security filters.
param([Parameter(Mandatory)][string]$RunDirectory,[switch]$Reproduce,
      [ValidatePattern('^visibility(-[a-z0-9]+)?$')][string]$EvidenceName='visibility')
$ErrorActionPreference='Stop'
. (Join-Path $PSScriptRoot 'common.ps1')
$lab=Open-Lab $RunDirectory
Assert-Lab ($lab.context.day -eq 27 -and $lab.settings.MYSQL_DATABASE -eq 'day27_validation') 'Wrong lab'
Assert-Lab (-not (Test-Path (Join-Path $lab.directory $EvidenceName))) 'Existing evidence'
& (Join-Path $PSScriptRoot '../load/reset/reset.ps1') -RunDirectory $RunDirectory
$out=Join-Path $lab.directory $EvidenceName
& (Join-Path $PSScriptRoot '../load/fixtures/prepare.ps1') -RunDirectory $RunDirectory -OutputDirectory $out -Scenario S08
$fixture=Get-Content "$out/fixture.private.json" -Raw | ConvertFrom-Json
$publisher=$fixture.publisherToken
function Read-Public([string]$path,[bool]$second=$false){
    Lab-Api $lab $path -method GET -B:$second
}
function Confirm-Hidden([long]$id,[long]$product,[long]$sku,[string]$phase,[string]$accepted){
    $bad=0
    foreach($second in $false,$true){
        $started=[DateTimeOffset]::UtcNow.ToString('o')
        $detail=Read-Public "/products/$product" $second
        $item=Read-Public "/products/$product/skus/$sku" $second
        $base=if($second){$lab.appB}else{$lab.appA}
        $list=Invoke-WebRequest "$base/activities/$id/products" -SkipHttpErrorCheck -TimeoutSec 15
        $json=if($list.Content -is [byte[]]){[Text.Encoding]::UTF8.GetString($list.Content)}else{$list.Content}
        $rows=@($json|ConvertFrom-Json).Count
        $ok=$detail.status -eq 404 -and $item.status -eq 404 -and $list.StatusCode -eq 200 -and $json -match '^\s*\[\s*\]\s*$'
        $entry=[ordered]@{activity=$id;phase=$phase;node=$(if($second){'B'}else{'A'});accepted202=$accepted
            started=$started;detail=$detail.status;sku=$item.status;list=[int]$list.StatusCode;rows=$rows;ok=$ok}
        ($entry|ConvertTo-Json -Compress)|Add-Content "$out/reads.jsonl"
        if(-not $ok){$bad++}
    }
    Assert-Lab ($bad -eq 0) "Activity $id stale on $bad instance(s) during $phase"
}
function Cancel-Whole([long]$id){
    $result=Lab-Api $lab "/publisher/activities/$id/cancel" $publisher @{requestId="whole-$id";reason='stage1'} -B
    Assert-Lab ($result.status -eq 202) "Cancellation $id returned $($result.status)"
    [DateTimeOffset]::UtcNow.ToString('o')
}
if($Reproduce){
    $id=$fixture.activityId
    Assert-Lab ((Read-Public "/products/$($fixture.productId)").status -eq 200) 'Preheat product'
    Assert-Lab ((Read-Public "/products/$($fixture.productId)/skus/$($fixture.skuA)").status -eq 200) 'Preheat SKU'
    $ttl=Lab-Compose $lab @('exec','-T','redis','redis-cli','PTTL',"las:product:$($fixture.productId)")
    Assert-Lab ([long]$ttl -gt 0) 'Missing cache'
    Write-Output "Preheated TTL $ttl"
    Confirm-Hidden $id $fixture.productId $fixture.skuA 'warm' (Cancel-Whole $id)
    return
}
# Each case owns its activity, two sessions, public product and SKU. Fixture product is unrelated.
$cases=[Collections.Generic.List[object]]::new()
$sql=[Text.StringBuilder]::new()
foreach($mode in 'cold','detail','sku','both','single','offline-cold','offline-hot'){
    foreach($n in 1..10){
        $id=310000+$cases.Count
        $session=2*$id
        $other=$session+1
        $cases.Add([pscustomobject]@{id=$id;mode=$mode;accepted='';session=$session;order=0})
        [void]$sql.AppendLine(@"
INSERT INTO activity(activity_id,publisher_id,name,type,status,open_time,close_time)
VALUES($id,270001,'Catalog $id','FREE','PUBLISHED',NOW(3)-INTERVAL 1 DAY,NOW(3)+INTERVAL 1 DAY);
INSERT INTO activity_session(activity_session_id,activity_id,start_time,end_time,capacity,status)
VALUES($session,$id,NOW(3)+INTERVAL 10 DAY,NOW(3)+INTERVAL 11 DAY,20,'SCHEDULED'),
      ($other,$id,NOW(3)+INTERVAL 20 DAY,NOW(3)+INTERVAL 21 DAY,20,'SCHEDULED');
INSERT INTO free_session_quota(session_id,capacity,remaining) VALUES($session,20,20),($other,20,20);
INSERT INTO product(product_id,publisher_id,activity_id,name,status,qualification_type,refund_policy_template,purchase_limit,first_on_sale_at)
VALUES($id,270001,$id,'Product $id','ON_SALE','PUBLIC','STANDARD_7D',4,NOW(3));
INSERT INTO sku(sku_id,product_id,sku_name,price,total_stock,remains_stock)
VALUES($id,$id,'Model $id',20.00,10,10);
"@)
    }
}
[void](Lab-Sql $lab $sql.ToString())
Lab-Reconcile $lab "$out/seeded"
function Warm-Case($case){
    $id=$case.id
    if($case.mode -in 'detail','both','single','offline-hot'){
        Assert-Lab ((Read-Public "/products/$id").status -eq 200) "Cannot preheat $id"
    }
    if($case.mode -in 'sku','both','single','offline-hot'){
        Assert-Lab ((Read-Public "/products/$id/skus/$id").status -eq 200) "Cannot preheat SKU $id"
    }
    $ttl=[long](Lab-Compose $lab @('exec','-T','redis','redis-cli','PTTL',"las:product:$id"))
    $cold=$case.mode -in 'cold','offline-cold'
    Assert-Lab (($cold -and $ttl -eq -2) -or (-not $cold -and $ttl -gt 0)) "Wrong cache state $id"
    @{activity=$id;mode=$case.mode;ttlMs=$ttl}|ConvertTo-Json -Compress|Add-Content "$out/preheat.jsonl"
}
function Confirm-Visible([long]$id,[long]$sku){
    foreach($second in $false,$true){
        $detail=Read-Public "/products/$id" $second
        $item=Read-Public "/products/$id/skus/$sku" $second
        Assert-Lab ($detail.body.productId -eq $id -and $item.body.skuId -eq $sku) "Product $id or SKU $sku hidden"
        @{at=[DateTimeOffset]::UtcNow.ToString('o');product=$id;node=$(if($second){'B'}else{'A'})
            detail=$detail.status;sku=$item.status}|ConvertTo-Json -Compress|Add-Content "$out/visible.jsonl"
    }
}
foreach($case in $cases | Where-Object {$_.mode -notlike 'offline-*'}){
    $id=$case.id
    $body=@{requestId="before-$id";items=@(@{skuId=$id;quantity=1})}
    if($case.mode -ne 'single'){
        $case.order=(Lab-Post $lab '/product-orders/confirm' $fixture.tokens[0] $body).orderId
    }
    Warm-Case $case
    if($case.mode -eq 'single'){
        $response=Lab-Api $lab "/publisher/sessions/$($case.session)/cancel" $publisher @{requestId="session-$id";reason='single'} -B
        Assert-Lab ($response.status -eq 202) 'Single session cancellation'
        Confirm-Visible $id $id
        Assert-Lab ((Read-Public "/activities/$id/products").body.productId -eq $id) 'Single session hid list'
        Confirm-Visible $fixture.productId $fixture.skuA
        continue
    }
    $case.accepted=Cancel-Whole $id
    Confirm-Hidden $id $id $id "$($case.mode)-immediate" $case.accepted
    $pay=Lab-Api $lab "/product-orders/$($case.order)/pay" $fixture.tokens[0] @{}
    $body.requestId="after-$id"
    $create=Lab-Api $lab '/product-orders/confirm' $fixture.tokens[0] $body -B
    @{activity=$id;order=$case.order;pay=$pay.status;payCode=$pay.body.code;create=$create.status;createCode=$create.body.code}|
        ConvertTo-Json -Compress|Add-Content "$out/transactions.jsonl"
    Assert-Lab ($pay.status -eq 409 -and $pay.body.code -eq 'PRODUCT_ACTIVITY_UNAVAILABLE' -and $create.status -in 403,409) 'Unexpected post-cancel transaction'
    Confirm-Hidden $id $id $id "$($case.mode)-within-ttl" $case.accepted
    Assert-Lab (([DateTimeOffset]::UtcNow-[DateTimeOffset]::Parse($case.accepted)).TotalSeconds -lt 30) 'TTL window missed'
}
$offline=@($cases|Where-Object mode -like 'offline-*')
foreach($case in $offline){Warm-Case $case}
try{
    [void](Lab-Compose $lab @('stop','redis'))
    foreach($case in $offline){
        $id=$case.id
        $case.accepted=Cancel-Whole $id
        Confirm-Hidden $id $id $id $case.mode $case.accepted
    }
    Confirm-Visible $fixture.productId $fixture.skuA
}finally{
    [void](Lab-Compose $lab @('start','redis'))
}
Wait-Lab 'Redis recovery' { (Lab-Compose $lab @('exec','-T','redis','redis-cli','PING')).Trim() -eq 'PONG' } 60
foreach($case in $offline){
    $id=$case.id
    Confirm-Hidden $id $id $id "$($case.mode)-recovered" $case.accepted
}
Save-Lab "$out/cases.json" $cases.ToArray()
Wait-Lab 'positive cache TTL elapsed' {([DateTimeOffset]::UtcNow-[DateTimeOffset]::Parse($offline[-1].accepted)).TotalSeconds -ge 36} 60
foreach($case in $cases){
    $id=$case.id
    if($case.mode -eq 'single'){Confirm-Visible $id $id;continue}
    Confirm-Hidden $id $id $id "$($case.mode)-expired" $case.accepted
}
Wait-Lab 'all cancellation batches processed' { (Lab-Sql $lab "SELECT COUNT(*) FROM cancellation_batch WHERE status='COMPLETED';") -eq '70' } 300
Wait-Lab 'all cleanup cursors and deliveries committed' {
    (Lab-Sql $lab "SELECT COUNT(*) FROM activity_product_cache_cleanup WHERE completed_at IS NOT NULL;") -eq '60' -and
    (Lab-Sql $lab "SELECT COUNT(*) FROM cache_invalidation_task WHERE completed_at IS NULL;") -eq '0'
} 300
Assert-Lab ((Lab-Sql $lab "SELECT COUNT(*) FROM cache_invalidation_task WHERE cache_identity LIKE 'las:product:%';") -eq '60') 'Wrong number of product tasks'
Assert-Lab ((Lab-Sql $lab "SELECT COUNT(*) FROM activity_session WHERE activity_id BETWEEN 310040 AND 310049 AND status='SCHEDULED';") -eq '10') 'Wrong remaining sessions'
Assert-Lab ((Lab-Sql $lab "SELECT COUNT(*) FROM product_order WHERE paid_at IS NOT NULL;") -eq '0') 'Unexpected payments'
Assert-Lab ((Lab-Sql $lab "SELECT COUNT(*) FROM sku WHERE remains_stock<>total_stock;") -eq '0') 'Unexpected stock change'
Lab-Reconcile $lab "$out/after"
Write-Output 'PASS 70 cancellations, both nodes, 40 purchase cutoffs, 60 product cleanup tasks'
