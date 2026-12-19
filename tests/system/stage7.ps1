param([Parameter(Mandatory)][string]$RunDirectory,[Parameter(Mandatory)][ValidatePattern('^[a-z0-9]+$')][string]$Group)
. (Join-Path $PSScriptRoot 'common.ps1')
$lab=Open-Lab $RunDirectory
Assert-Lab ($lab.context.project -eq ('lasday28-'+(Split-Path $lab.directory -Leaf)) -and
    $lab.settings.MYSQL_DATABASE -eq 'day28_validation') 'Only Day 28 experiments'
$dest=Join-Path $lab.directory $Group
Assert-Lab (!(Test-Path $dest)) 'Use a new group'
$env:OUTBOX_ADMISSION_MAX_PENDING='2'
try {
    [void](Lab-Compose $lab @('up','--no-start','--no-deps','--pull','never','--no-build','app-a','app-b'))
    & (Join-Path $RepoRoot 'tests/load/reset/reset.ps1') -RunDirectory $RunDirectory
    & (Join-Path $RepoRoot 'tests/load/fixtures/prepare.ps1') -RunDirectory $RunDirectory -OutputDirectory $dest -Scenario FAULT
    Save-Lab "$dest/ports.json" @{a=$lab.settings.APP_A_PORT;b=$lab.settings.APP_B_PORT;project=$lab.context.project;revision=$lab.context.sourceCommit}
    python -B (Join-Path $PSScriptRoot 'probe-routing.py') $dest
    if($LASTEXITCODE){throw 'Routing experiment failed'}
    # Restore the normal limit before measuring shutdown. Two transient events are common on healthy nodes.
    Remove-Item Env:OUTBOX_ADMISSION_MAX_PENDING
    [void](Lab-Compose $lab @('up','-d','--no-deps','--pull','never','--no-build','app-a','app-b'))
    python -B (Join-Path $PSScriptRoot 'probe-routing.py') $dest shutdown
    if($LASTEXITCODE){throw 'Shutdown experiment failed'}
    Lab-Reconcile $lab "$dest/final"
}finally{
    Remove-Item Env:OUTBOX_ADMISSION_MAX_PENDING -ErrorAction SilentlyContinue
    [void](Lab-Compose $lab @('up','-d','--pull','never','--no-build','mysql','redis','rabbitmq'))
    [void](Lab-Compose $lab @('up','-d','--no-deps','--pull','never','--no-build','app-a','app-b'))
}
