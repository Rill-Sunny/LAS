param([Parameter(Mandatory)][string]$RunDirectory)
. (Join-Path $PSScriptRoot '../system/common.ps1')
$lab=Open-Lab $RunDirectory
Assert-Lab ($lab.context.day -eq 30 -and (Lab-Sql $lab 'SELECT DATABASE()') -eq 'day30_validation') 'Day 30 demo only'
$demo=(Get-ChildItem $RunDirectory -Directory -Filter 'demo-*'|Where-Object {Test-Path "$($_.FullName)/result.json"}|Sort-Object Name|Select-Object -Last 1).FullName
$actors=Get-Content "$demo/variables.private.json" -Raw|ConvertFrom-Json -AsHashtable
$contract=Get-Content (Join-Path $PSScriptRoot 'openapi.contract.json') -Raw|ConvertFrom-Json -AsHashtable
$checks=[Collections.Generic.List[object]]::new()
function Check-Route($actor,$route,$expected,$errorCode='',$role=''){
    $path=$route.Replace('{taskId}','999999999')
    $token=if($actor -ne 'anonymous'){$actors[$actor+'_token']}else{''}
    $result=Lab-Api $lab $path $token -method GET -B
    $op=$contract.paths[$route].get
    Assert-Lab ($result.status -eq $expected -and $op -and ($op.responses["$expected"] -or $op.responses.default)) "$actor $path HTTP $($result.status)"
    if($role){Assert-Lab ($result.body.role -eq $role) 'role mismatch'}
    if($errorCode){Assert-Lab ($result.body.code -eq $errorCode -and $result.body.message) 'invalid security error'}
    $checks.Add(@{actor=$actor;path=$path;status=$result.status;role=$role;errorCode=$errorCode;access=$op.'x-required-role'})
}
Check-Route anonymous '/activities' 200
Check-Route anonymous '/users/me' 401 UNAUTHORIZED
Check-Route buyerA '/users/me' 200 '' USER
Check-Route publisherA '/users/me' 200 '' PUBLISHER
Check-Route admin '/users/me' 200 '' ADMIN
$task='/admin/ticket-qualification-after-sale-tasks/{taskId}'
Check-Route buyerA $task 403 FORBIDDEN
Check-Route publisherA $task 403 FORBIDDEN
Check-Route admin $task 404
$id=[long]$actors.buyerC_id
Assert-Lab ((Lab-Sql $lab "SELECT COUNT(*) FROM app_user WHERE id=$id AND role='USER' AND status='ACTIVE'") -eq '1') 'wrong demo account'
try{
    [void](Lab-Sql $lab "UPDATE app_user SET status='DISABLED' WHERE id=$id")
    Check-Route buyerC '/users/me' 401 UNAUTHORIZED
}finally{[void](Lab-Sql $lab "UPDATE app_user SET status='ACTIVE' WHERE id=$id")}
Check-Route buyerC '/users/me' 200 '' USER
Save-Lab "$demo/roles.json" $checks.ToArray()
Write-Output "HTTP checks passed $($checks.Count)"
