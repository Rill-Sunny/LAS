param([Parameter(Mandatory)][ValidatePattern('^[a-f0-9]{40}$')][string]$Revision,
    [Parameter(Mandatory)][string]$Destination,[string]$MavenCommand='mvn')
. (Join-Path $PSScriptRoot '../system/common.ps1')
$dest=[IO.Path]::GetFullPath($Destination)
Assert-Lab (!(Test-Path $dest)) 'Use an empty new destination'
$tag='las-backend:rc-'+$Revision.Substring(0,12)
git clone --no-local --no-checkout -c core.longpaths=true -c core.autocrlf=false $RepoRoot $dest
Assert-Lab ($LASTEXITCODE -eq 0) 'Local clean clone failed'
Push-Location $dest
try{
    git checkout -q --detach $Revision
    Assert-Lab ($LASTEXITCODE -eq 0 -and (git rev-parse HEAD) -eq $Revision -and !(git status --porcelain)) 'Checkout mismatch'
    $out=[IO.Directory]::CreateDirectory((Join-Path $dest 'qa/verification/candidate')).FullName
    & $MavenCommand -o -B '-Dtest=ReleaseApiContractTest' '-Drelease.classpath=true' test *> "$out/contract.log"
    Assert-Lab ($LASTEXITCODE -eq 0) 'Contract verification failed'
    & ./deploy/scripts/build-image.ps1 -MavenCommand $MavenCommand -Image $tag -SourceCommit $Revision *> "$out/package.log"
    $jar='target/limited-activities-system-1.0.0.jar'
    $sha=(Get-FileHash $jar).Hash.ToLowerInvariant()
    $image=(docker image inspect $tag|ConvertFrom-Json)[0]
    Assert-Lab ($image.Config.Labels.'org.opencontainers.image.revision' -eq $Revision) 'Revision mismatch'
    $inside=docker run --rm --network none --pull never --entrypoint sha256sum $image.Id /app/app.jar
    Assert-Lab ($LASTEXITCODE -eq 0 -and ($inside -split ' ')[0] -eq $sha) 'Packaged JAR differs'
    python -B tests/release/audit.py --commit $Revision --output "$out/audit.json" --jar $jar
    Assert-Lab ($LASTEXITCODE -eq 0 -and !(git status --porcelain)) 'Artifact or checkout audit failed'
    Save-Lab "$out/build.json" @{revision=$Revision;image=$tag;id=$image.Id;jar=$sha;clean=$true}
}finally{Pop-Location}
