# =============================================================================
# LocationInfo 端到端场景测试（全自动，无需人工配置）
#
#   pwsh -File tools/e2e/run-e2e.ps1                # 全部场景
#   pwsh -File tools/e2e/run-e2e.ps1 -Scenario 2    # 只跑场景 2
#   pwsh -File tools/e2e/run-e2e.ps1 -SkipBuild     # 用已构建的包
#
# 场景：1 基础定位 / 2 定位多通道 / 3 Wi-Fi / 4 蓝牙 / 5 基站 / 6 NFC / 7 关闭模拟应放行真实值
# 退出码：0 全部通过，1 有失败
# =============================================================================
param(
    [string]$Serial = "emulator-5554",
    [int]$Scenario = 0,
    [switch]$SkipBuild,
    [switch]$SkipInstall
)

$ErrorActionPreference = "Stop"
Set-Location (Split-Path -Parent (Split-Path -Parent $PSScriptRoot))

function Say($m) { Write-Host "[e2e] $m" }
function Adb { & adb -s $Serial @args 2>&1 }
function Gradle {
    # 默认用仓库自带 wrapper；本机独立安装的 Gradle 用 $env:GRADLE_BIN 覆盖
    $bin = if ($env:GRADLE_BIN) { $env:GRADLE_BIN } else { Join-Path (Get-Location) "gradlew.bat" }
    & $bin --no-daemon @args 2>&1
}

$FAKE_LAT = 31.2304
$FAKE_LON = 121.4737
$results = New-Object System.Collections.ArrayList

function New-Config([string]$name, [bool]$wifiOn, [bool]$bleOn, [bool]$nfcOn, [bool]$cellOn) {
    $cfg = [ordered]@{
        updatedAt = 0
        mode = "APP_HOOK"
        simulationEnabled = $true
        playing = $true
        gnssSimulation = $true
        satelliteCount = 18
        location = [ordered]@{
            latitude = $FAKE_LAT; longitude = $FAKE_LON; altitude = 12.0; accuracy = 3.0
            speed = 0.0; bearing = 0.0; coordinateSystem = "WGS84"; provider = "gps"
            randomOffset = $false; randomOffsetMeters = 0.0; altitudeRandom = $false
        }
        wifi = [ordered]@{ enabled = $wifiOn; profileId = "w1"; keepRealScanResults = $false; simulateConnection = $true }
        wifiProfiles = @([ordered]@{
            id = "w1"; name = "probe-wifi"; connectedSsid = "LI_FAKE"; wifiEnabled = $true
            aps = @([ordered]@{
                ssid = "LI_FAKE"; bssid = "02:11:22:33:44:55"; level = -35; frequency = 2412
                connected = $true; hidden = $false; capabilities = "[WPA2-PSK-CCMP]"
                ipAddress = "192.168.1.100"; linkSpeed = 433
            })
        })
        ble = [ordered]@{ enabled = $bleOn; profileId = "b1"; keepRealScanResults = $false }
        bleProfiles = @([ordered]@{
            id = "b1"; name = "probe-ble"; advertiseName = "LI_BLE"
            advertiseServiceUuid = "0000FFF0-0000-1000-8000-00805F9B34FB"; advertising = $false
            devices = @([ordered]@{
                name = "LI_BLE"; address = "02:AA:BB:CC:DD:EE"; rssi = -40; deviceType = 2
                bonded = $true; connectable = $true; manufacturerId = "004C"
                manufacturerData = ""; txPower = 0
                serviceUuids = @("0000FFF0-0000-1000-8000-00805F9B34FB"); deviceClass = "00240404"
            })
        })
        nfc = [ordered]@{ enabled = $nfcOn; profileId = "n1"; autoReplay = $true }
        nfcProfiles = @([ordered]@{
            id = "n1"; name = "probe-nfc"; repeatIntervalMs = 1000
            tag = [ordered]@{
                idHex = "04A1B2C3D4E5F6"; techList = @("Ndef", "NfcA"); writable = $true; maxSize = 1024
                records = @([ordered]@{ tnf = 1; type = "T"; payload = "LI_FAKE"; payloadIsHex = $false })
            }
        })
        cellular = [ordered]@{
            enabled = $cellOn; activeProfileId = "c1"; followLocation = $false
            signalJitter = $false; useDatabase = $false; databaseId = ""; databasePath = ""
        }
        cellularProfiles = @([ordered]@{
            id = "c1"; name = "probe-cell"; operatorName = "LI_FAKE"; simOperator = "46000"
            networkType = "LTE"; source = "manual"
            serving = [ordered]@{
                mcc = 460; mnc = 0; area = 1000; cellId = 12345; pci = 7; dbm = -85
                type = "LTE"; registered = $true; arfcn = 1850; band = 3
            }
            neighbors = @()
        })
        scope = [ordered]@{ packages = @("com.locationinfo.probe"); overrides = [ordered]@{}; hookAllApps = $false; excludeSystemApps = $true }
        favorites = @(); savedRoutes = @()
        map = [ordered]@{ tileSource = "OSM"; provider = "OSM"; amapAppKey = ""; amapWebKey = ""; baiduAk = ""; googleKey = "" }
        logLevel = 2; externalControl = $true; onboarded = $true
        appearance = [ordered]@{
            themeMode = "SYSTEM"; topBarStyle = "BLUR"; bottomBarStyle = "HYPER_OS4"; blurEnabled = $true
            predictiveBackEnabled = $true; uiScale = 1.0; keyColorHex = ""; colorSpec = "Spec2021"; paletteStyle = "TonalSpot"
        }
        route = [ordered]@{ planId = ""; playing = $false; paused = $false; distanceMeters = 0.0; totalMeters = 0.0; segmentIndex = 0; laps = 0; speedMps = 1.4; mode = "AUTO" }
        routePlan = [ordered]@{ id = ""; name = "e2e"; points = @(); speedMps = 1.4; loop = $false; loopCount = 0; naturalSpeed = $true; smoothing = $true; mode = "AUTO"; startIndex = 0 }
    }
    return ($cfg | ConvertTo-Json -Depth 12 -Compress)
}

function Apply-Config([string]$json) {
    $tmp = Join-Path $env:TEMP "li_e2e.json"
    Set-Content -Path $tmp -Value $json -Encoding UTF8 -NoNewline
    Adb push $tmp /data/local/tmp/li_e2e.json | Out-Null
    Adb shell am force-stop com.locationinfo.app | Out-Null
    Adb shell am broadcast -a com.locationinfo.app.action.APPLY_CONFIG -p com.locationinfo.app --es jsonPath /data/local/tmp/li_e2e.json | Out-Null
    Start-Sleep -Milliseconds 1200
    $ok = (Adb logcat -d -s LocationInfoApp) -join "`n"
    return ($ok -match "广播应用完整配置")
}

function Run-Probe {
    Adb logcat -c | Out-Null
    Adb shell am force-stop com.locationinfo.probe | Out-Null
    Adb shell am start -n com.locationinfo.probe/.ProbeActivity | Out-Null
    Start-Sleep -Seconds 9
    $out = (Adb logcat -d -s LIProbe) -join "`n"
    $line = ($out -split "`n" | Where-Object { $_ -match "REPORT " } | Select-Object -Last 1)
    if (-not $line) { return $null }
    return $line.Substring($line.IndexOf("{"))
}

function Add-Result([string]$scenario, [string]$case, [bool]$pass, [string]$detail) {
    [void]$results.Add([pscustomobject]@{ Scenario = $scenario; Case = $case; Pass = $pass; Detail = $detail })
}

# ---------------------------------------------------------------- 构建 / 安装
if (-not $SkipBuild) {
    Say "构建 app + probe（低内存模式）"
    Gradle :app:assembleRelease | Select-Object -Last 1 | Out-Null
    Gradle :probe:assembleDebug | Select-Object -Last 1 | Out-Null
}
if (-not $SkipInstall) {
    Say "安装 app / probe"
    Adb install -r "app/build/outputs/apk/release/app-release.apk" | Out-Null
    Adb install -r "probe/build/outputs/apk/debug/probe-debug.apk" | Out-Null
}
foreach ($p in @("ACCESS_FINE_LOCATION", "ACCESS_COARSE_LOCATION", "READ_PHONE_STATE", "BLUETOOTH_SCAN", "BLUETOOTH_CONNECT", "ACCESS_WIFI_STATE")) {
    Adb shell pm grant com.locationinfo.probe android.permission.$p | Out-Null
}

# ---------------------------------------------------------------- 场景定义
$scenarios = @(
    @{ Id = 1; Name = "基础定位";      Wifi = $false; Ble = $false; Nfc = $false; Cell = $false },
    @{ Id = 2; Name = "定位多通道";    Wifi = $false; Ble = $false; Nfc = $false; Cell = $false },
    @{ Id = 3; Name = "Wi-Fi";         Wifi = $true;  Ble = $false; Nfc = $false; Cell = $false },
    @{ Id = 4; Name = "蓝牙";          Wifi = $false; Ble = $true;  Nfc = $false; Cell = $false },
    @{ Id = 5; Name = "基站";          Wifi = $false; Ble = $false; Nfc = $false; Cell = $true },
    @{ Id = 6; Name = "NFC";           Wifi = $false; Ble = $false; Nfc = $true;  Cell = $false },
    @{ Id = 7; Name = "关闭模拟";      Wifi = $false; Ble = $false; Nfc = $false; Cell = $false; Off = $true }
)

foreach ($s in $scenarios) {
    if ($Scenario -ne 0 -and $Scenario -ne $s.Id) { continue }
    Say "场景 $($s.Id)：$($s.Name)"
    $json =
        if ($s.Off) {
            $c = New-Config $s.Name $false $false $false $false | ConvertFrom-Json
            $c.simulationEnabled = $false
            $c.playing = $false
            $c | ConvertTo-Json -Depth 12 -Compress
        } else {
            New-Config $s.Name $s.Wifi $s.Ble $s.Nfc $s.Cell
        }
    $applied = Apply-Config $json
    Add-Result $s.Name "配置下发" $applied "broadcast APPLY_CONFIG"
    $report = Run-Probe
    if (-not $report) {
        Add-Result $s.Name "probe 报告" $false "未收到 REPORT（probe 未启动或未被注入）"
        continue
    }
    $j = $report | ConvertFrom-Json
    $gps = $j.lastKnown.gps

    # 位置：所有场景都检查（关闭模拟时应为真实值）
    if ($s.Off) {
        $fake = ($gps -and [math]::Abs($gps.lat - $FAKE_LAT) -lt 1e-4)
        Add-Result $s.Name "关闭后应放行真实值" (-not $fake) "lat=$($gps.lat)"
    } else {
        Add-Result $s.Name "位置 lastKnown.gps" ($gps -and [math]::Abs($gps.lat - $FAKE_LAT) -lt 1e-4 -and [math]::Abs($gps.lon - $FAKE_LON) -lt 1e-4) "lat=$($gps.lat) lon=$($gps.lon)"
        Add-Result $s.Name "位置 mock 标记已抹除" ($gps -and -not $gps.mock) "mock=$($gps.mock)"
    }

    if ($s.Id -eq 2) {
        Add-Result $s.Name "getCurrentLocation" ($j.currentLocation -and [math]::Abs($j.currentLocation.lat - $FAKE_LAT) -lt 1e-4) "lat=$($j.currentLocation.lat)"
        $streamOk = ($j.stream | Where-Object { [math]::Abs($_.lat - $FAKE_LAT) -lt 1e-4 }).Count -gt 0
        Add-Result $s.Name "requestLocationUpdates 连续回调" $streamOk "stream=$($j.stream.Count) 帧"
        Add-Result $s.Name "GnssStatus 卫星回调已注册" ($j.gnssRegistered -eq $true) "registered=$($j.gnssRegistered) count=$($j.gnss.satellites)"
    }

    if ($s.Wifi) {
        Add-Result $s.Name "Wi-Fi SSID" ($j.wifi.ssid -eq '"LI_FAKE"') "ssid=$($j.wifi.ssid)"
        Add-Result $s.Name "Wi-Fi BSSID" ($j.wifi.bssid -eq "02:11:22:33:44:55") "bssid=$($j.wifi.bssid)"
        Add-Result $s.Name "Wi-Fi 扫描含 LI_FAKE" (($j.wifi.scan -join ",") -match "LI_FAKE") "scan=$($j.wifi.scan.Count) 条"
    }
    if ($s.Ble) {
        Add-Result $s.Name "蓝牙已配对含 LI_BLE" (($j.bluetooth.bonded -join ",") -match "LI_BLE") "bonded=$($j.bluetooth.bonded -join ';')"
        Add-Result $s.Name "BLE 扫描含 LI_BLE" (($j.bleScan -join ",") -match "LI_BLE") "bleScan=$($j.bleScan -join ';')"
    }
    if ($s.Cell) {
        Add-Result $s.Name "基站 cellId=12345" (($j.cells -join ",") -match "12345") "cells=$($j.cells.Count) 条"
    }
    if ($s.Nfc) {
        if ($j.nfc.adapter -eq $true) {
            Add-Result $s.Name "NFC 适配器可用" ($j.nfc.enabled -eq $true) "enabled=$($j.nfc.enabled)"
        } else {
            Add-Result $s.Name "NFC 适配器可用" $true "跳过：本机无 NFC 硬件（adapter=false）"
        }
    }
}

# ---------------------------------------------------------------- 汇总
$results | Format-Table -AutoSize Scenario, Case, Pass, Detail | Out-String -Width 200 | Write-Host
$failed = @($results | Where-Object { -not $_.Pass })
Say "结果：$($results.Count - $failed.Count)/$($results.Count) 通过"
if ($failed.Count -gt 0) {
    Say "失败项："
    $failed | ForEach-Object { Say "  【$($_.Scenario)】$($_.Case) → $($_.Detail)" }
    exit 1
}
exit 0
