$ErrorActionPreference = 'Stop'
$root = (Resolve-Path "$PSScriptRoot/../..").Path
Set-Location $root
$dir = Join-Path $root 'work/m2-legacy'
New-Item -ItemType Directory -Force $dir | Out-Null
$base = 'src/main/java/dev/daemon/gateway'
$files = 'billing/QuotaService.java','billing/QuotaRepository.java','config/GatewayException.java','model/QuotaReservation.java','model/UserAccount.java' | ForEach-Object { "$base/$_" }
git -c core.autocrlf=false archive --format=zip --output="$dir/legacy.zip" caea0f5 -- $files deploy/mysql/001_init.sql
if ($LASTEXITCODE) { throw 'History unavailable' }
Expand-Archive -LiteralPath "$dir/legacy.zip" -DestinationPath $dir -Force
foreach ($file in $files) {
    if ((git hash-object --no-filters "$dir/$file") -ne (git rev-parse "caea0f5:$file")) { throw "Source mismatch $file" }
}
$pom = (Get-Content -Raw gateway/pom.xml).Replace('</parent>', '<relativePath>../../pom.xml</relativePath></parent>')
Set-Content "$dir/pom.xml" $pom -Encoding utf8NoBOM
New-Item -ItemType Directory -Force "$dir/src/test/java","$dir/src/test/resources/db/migration" | Out-Null
Copy-Item "$PSScriptRoot/LegacyReserveTest.java" "$dir/src/test/java/" -Force
$sql = Get-Content -Raw "$dir/deploy/mysql/001_init.sql"
$sql.Substring($sql.IndexOf('CREATE TABLE')) | Set-Content "$dir/src/test/resources/db/migration/V1__legacy.sql" -Encoding utf8NoBOM
mvn -B -ntp -f "$dir/pom.xml" '-Dtest=LegacyReserveTest' test
if ($LASTEXITCODE) { throw 'Legacy experiment failed' }

