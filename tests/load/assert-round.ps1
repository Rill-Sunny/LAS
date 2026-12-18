param([Parameter(Mandatory)][string]$RunDirectory,[Parameter(Mandatory)][string]$OutputDirectory)
. (Join-Path $PSScriptRoot '../system/common.ps1')
. (Join-Path $PSScriptRoot 'outcomes.ps1')
$lab=Open-Lab $RunDirectory
$fixture=Get-Content (Join-Path $OutputDirectory 'fixture.private.json') -Raw|ConvertFrom-Json
function Scalar([string]$sql){[long](Lab-Sql $lab $sql)}
$evidence=@{scenario=$fixture.scenario;checkedAt=[DateTimeOffset]::Now.ToString('o')}
$evidence.validTickets=Scalar "SELECT COUNT(*) FROM ticket WHERE status='VALID';"
$evidence.paidOrders=Scalar "SELECT COUNT(*) FROM ticket_order WHERE paid_at IS NOT NULL;"
$evidence.productPaid=Scalar "SELECT COUNT(*) FROM product_order WHERE paid_at IS NOT NULL;"
$evidence.refunds=Scalar "SELECT COUNT(*) FROM ticket_refund_request WHERE status='SUCCEEDED';"
$evidence.skuA=Scalar "SELECT remains_stock FROM sku WHERE sku_id=$($fixture.skuA);"
$evidence.skuB=Scalar "SELECT remains_stock FROM sku WHERE sku_id=$($fixture.skuB);"
try{
    $metrics=(Get-Content (Join-Path $OutputDirectory 'k6-summary.json') -Raw | ConvertFrom-Json).metrics
    $counts=Get-ResponseTotals $metrics
    $evidence.responses=$counts
    $sent=[long]$metrics.measured_requests.values.count
    Test-ResponseTotals $counts $sent
    if($fixture.scenario -ne 'S08'){
        $calls=@(Get-Content (Join-Path $OutputDirectory 'attempts.jsonl') | ForEach-Object { $_ | ConvertFrom-Json })
        $pair=$fixture.scenario -in @('S04','S06')
        Assert-Lab ($calls.Count -eq $sent -and $sent -eq $fixture.work.Count*(1+[int]$pair)) 'Missing or extra HTTP attempts'
        foreach($category in 'success','business','rateLimit','capacity','technical'){
            Assert-Lab (@($calls | Where-Object kind -eq $category).Count -eq $counts[$category]) "Wrong $category count"
        }
    }
    switch($fixture.scenario){
    'S01' {$evidence.reservations=Scalar "SELECT COUNT(*) FROM free_reservation WHERE status='ACTIVE';";Assert-Lab ($evidence.reservations -eq $fixture.capacity) 'Reservation winners differ from capacity'}
    {$_ -in @('S02','S03')} {Assert-Lab ($evidence.validTickets -eq $fixture.capacity) 'Paid ticket count differs from capacity'}
    'S04' {
        $sql=@'
SELECT JSON_OBJECT('id',o.order_id,'buyer',o.buyer_id,'zone',i.zone_id,'status',o.status,
 'quota',COALESCE(p.valid_count,0),'tickets',COUNT(t.ticket_id))
FROM ticket_order o JOIN ticket_order_item i ON i.order_id=o.order_id
LEFT JOIN user_session_purchase p ON p.user_id=o.buyer_id AND p.session_id=o.session_id
LEFT JOIN ticket t ON t.order_item_id=i.order_item_id AND t.status='VALID'
GROUP BY o.order_id,o.buyer_id,i.zone_id,o.status,p.valid_count ORDER BY o.order_id;
'@
        $rows=@((Lab-Sql $lab $sql) -split '\r?\n' | ForEach-Object { $_ | ConvertFrom-Json })
        $ledger=@(Get-QuotaLedger $fixture.work $calls $rows)
        ConvertTo-Json -InputObject $ledger -Depth 12 | Set-Content (Join-Path $OutputDirectory 'quota-ledger.json')
        $evidence.coveredBuyers=@($ledger | Where-Object wins -gt 0).Count
        $evidence.expectedBuyers=$fixture.work.Count
        $evidence.unknownAtSnapshot=@($ledger.orders | Where-Object resolution -eq 'unknown').Count
        Assert-Lab ($rows.Count -eq 2*$fixture.work.Count) 'Unexpected S04 order count'
        Test-QuotaLedger $ledger
        Assert-Lab ($evidence.validTickets -eq $fixture.work.Count*3) 'Session quota pairs must sell exactly three tickets per user'
    }
    'S05' {
        Assert-Lab ($evidence.skuA -eq 1000 -and $evidence.skuB -eq 0 -and $evidence.productPaid -eq 1) 'Multi-SKU inventory mismatch'
        $evidence.shortageClosures=Scalar "SELECT COUNT(*) FROM product_order WHERE status='CLOSED' AND closed_reason='OUT_OF_STOCK' AND paid_at IS NULL AND request_id LIKE 'multi-%';"
        Assert-Lab ($evidence.shortageClosures -eq 150 -and $counts.business -eq 150 -and
            (Scalar "SELECT COUNT(*) FROM product_order WHERE request_id='competitor' AND status='PAID';") -eq 1) 'Unexpected shortage resolution'
    }
    'S06' {
        $evidence.winningBuyers=Scalar "SELECT COUNT(*) FROM (SELECT buyer_id FROM product_order GROUP BY buyer_id HAVING COUNT(*)=2 AND SUM(status='PAID')=1) pairs_found;"
        Assert-Lab ($evidence.winningBuyers -eq $fixture.work.Count -and $evidence.productPaid -eq $fixture.work.Count -and
            $counts.success -eq $fixture.work.Count -and $counts.business -eq $fixture.work.Count -and
            (1500-$evidence.skuA-$evidence.skuB) -eq 2*$fixture.work.Count) 'Expected one paid order and two units per account'
    }
    'S07' {Assert-Lab ($evidence.paidOrders -eq 2 -and $evidence.validTickets -eq 1 -and $evidence.refunds -eq 1) 'Repeated payment/refund produced extra effects'}
    'S09' {Assert-Lab ($evidence.validTickets -eq 0 -and $evidence.refunds -eq 100) 'Cancellation did not refund all 100 tickets';Assert-Lab ((Scalar "SELECT COUNT(*) FROM cancellation_batch WHERE status='COMPLETED';") -eq 1) 'Cancellation did not converge'}
}}finally{
    Save-Lab (Join-Path $OutputDirectory 'business-result.json') $evidence
    Lab-Reconcile $lab (Join-Path $OutputDirectory 'after')
}
$evidence
