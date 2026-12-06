param(
    [Parameter(Mandatory=$true)][string]$Snapshot,
    [Parameter(Mandatory=$true)][string]$Log,
    [switch]$Offline
)

$ErrorActionPreference = 'Stop'
$dest = [System.IO.Path]::GetFullPath($Log)
$env:PULSEFLOW_TEST_DOCKER = 'true'
$methods = @(
    'httpKafkaClickOrderAttributionSummaryAndAgentCloseTheLoopWithoutSeededClicks',
    'concurrentDuplicateHttpEventsProduceOneFactAndOneMetric',
    'actualChannelSendPersistsTaskResultAndDuplicateConsumptionIsHarmless',
    'concurrentClaimsUseDatabaseContentAndSendOnlyOnce',
    'committedOrderOutboxRecoversRedisFailureAndDeduplicatesStableOrders'
)
$maven = @('-B','-ntp','-pl','pulseflow-boot','-am',"-Dit.test=MarketingClickPipelineIT#$($methods -join '+')",
    '-Dfailsafe.failIfNoSpecifiedTests=false','-Dsurefire.failIfNoSpecifiedTests=false','-Dtest=EventConsumerTest','verify')
if ($Offline) { $maven = @('-o') + $maven }

Push-Location $Snapshot
try {
    mvn @maven *> $dest
    $result = $LASTEXITCODE
    Get-Content $dest -Tail 22
    exit $result
} finally {
    Pop-Location
}
