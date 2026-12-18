# Keep HTTP attempts independent of eventual database effects.
function Get-ResponseTotals($metrics) {
    $totals=[ordered]@{}
    foreach($name in 'success','business','rateLimit','capacity','technical','unknown'){
        $totals[$name]=[long]$metrics."responses_$name".values.count
    }
    $totals
}

function Test-ResponseTotals($counts,[long]$sent) {
    $classified=$counts.success+$counts.business+$counts.rateLimit+$counts.capacity+$counts.technical
    if($sent -le 0 -or $classified -ne $sent -or $counts.unknown -gt $counts.technical){
        throw "Attempt accounting mismatch: sent=$sent classified=$classified unknown=$($counts.unknown)"
    }
}

function Get-QuotaLedger($work,$attempts,$rows) {
    $byId=@{}
    foreach($row in $rows){ $byId[[string]$row.id]=$row }
    $byPath=@{}
    foreach($attempt in $attempts){ $byPath[$attempt.path]+=@($attempt) }
    for($i=0;$i -lt $work.Count;$i++){
        $buyer=$work[$i]
        $orders=foreach($id in $buyer.orders){
            $entry=$byId[[string]$id]
            $calls=@($byPath["/ticket-orders/$id/pay"] | Where-Object { $null -ne $_ })
            $paid=$entry.status -eq 'PAID'
            $matchesFixture=$null -ne $entry -and $entry.buyer -eq $buyer.buyerId -and $entry.zone -eq $buyer.zoneId
            $httpOk=$calls.Count -eq 1 -and $calls[0].index -eq $i -and $(
                if($paid){$calls[0].kind -eq 'success' -and $calls[0].orderId -eq $id}
                else{$calls[0].kind -eq 'business' -and $calls[0].code -eq 'PURCHASE_LIMIT_EXCEEDED'}
            )
            [pscustomobject]@{
                id=$id;status=$entry.status;validTickets=$entry.tickets;validCount=$entry.quota
                attempts=$calls
                resolution=if(-not $matchesFixture){'unknown'}elseif($paid){'committed'}else{'not_committed_at_snapshot'}
                consistent=$matchesFixture -and $entry.quota -eq 3 -and $entry.tickets -eq $(if($paid){3}else{0})
                responseMatches=$httpOk
            }
        }
        $wins=@($orders | Where-Object status -eq 'PAID').Count
        [pscustomobject]@{
            buyerId=$buyer.buyerId;orders=$orders;wins=$wins
            passed=$orders.Count -eq 2 -and $wins -eq 1 -and
                @($orders | Where-Object {-not $_.consistent -or -not $_.responseMatches}).Count -eq 0
        }
    }
}

function Test-QuotaLedger($ledger) {
    $bad=@($ledger | Where-Object {-not $_.passed})
    if($bad.Count){throw "S04 buyer/order/response mismatch: $($bad.Count) account(s), see quota-ledger.json"}
}
