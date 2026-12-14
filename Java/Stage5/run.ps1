$ErrorActionPreference = 'Stop'
$shopArguments = $args
Push-Location $PSScriptRoot
try {
    $jar = $env:SHOP_JDBC_JAR
    if (!$jar -or !(Test-Path -LiteralPath $jar -PathType Leaf)) {
        throw 'Set SHOP_JDBC_JAR to the absolute path of the PostgreSQL JDBC jar.'
    }
    $jar = (Resolve-Path -LiteralPath $jar).Path
    $classes = (New-Item -ItemType Directory -Force 'out').FullName
    $sources = Get-ChildItem -LiteralPath 'src','tests' -Filter '*.java' -File | Select-Object -ExpandProperty FullName
    & javac --release 11 -Xlint:all -Werror -encoding UTF-8 -d $classes @sources
    if ($LASTEXITCODE) { exit $LASTEXITCODE }
    $classpath = "$classes;$jar"
    if ($shopArguments.Count -eq 1 -and $shopArguments[0] -eq 'test') {
        & java -cp $classpath ShopChecks
        if ($LASTEXITCODE) { exit $LASTEXITCODE }
        & java -cp $classpath PostgresChecks
    } else {
        & java -cp $classpath ShopCli @shopArguments
    }
    exit $LASTEXITCODE
} finally {
    Pop-Location
}
