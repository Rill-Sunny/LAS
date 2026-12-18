$ErrorActionPreference='Stop'
. (Join-Path $PSScriptRoot 'outcomes.ps1')
function Confirm-Detected([scriptblock]$action,[string]$expected){
    try { & $action }
    catch { if($_.Exception.Message -notmatch $expected){throw}; Write-Output "DETECTED $expected"; return }
    throw "Injection escaped detection: $expected"
}

Test-ResponseTotals @{success=1;business=1;technical=1;unknown=1;capacity=1;rateLimit=1} 5
Confirm-Detected {Test-ResponseTotals @{success=1;business=2;technical=0;unknown=0} 2} 'Attempt accounting mismatch'
$work=@([pscustomobject]@{buyerId=7;zoneId=9;orders=@(11,12)})
$calls=@(
    [pscustomobject]@{path='/ticket-orders/11/pay';index=0;orderId=11;kind='success'},
    [pscustomobject]@{path='/ticket-orders/12/pay';index=0;kind='business';code='PURCHASE_LIMIT_EXCEEDED'}
)
$rows=@(
    [pscustomobject]@{id=11;buyer=7;zone=9;status='PAID';quota=3;tickets=3},
    [pscustomobject]@{id=12;buyer=7;zone=9;status='PENDING_PAYMENT';quota=3;tickets=0}
)
Test-QuotaLedger @(Get-QuotaLedger $work $calls $rows)
$rows[0].buyer=8
Confirm-Detected {Test-QuotaLedger @(Get-QuotaLedger $work $calls $rows)} 'S04 buyer/order/response mismatch'
$rows[0].buyer=7
$calls[0].kind='technical'
$ledger=@(Get-QuotaLedger $work $calls $rows)
if($ledger[0].orders[0].resolution -ne 'committed' -or $ledger[0].passed){throw 'A later commit must not erase an HTTP error'}
Write-Output 'PASS response accounting, account identity and unknown commit reconciliation'
