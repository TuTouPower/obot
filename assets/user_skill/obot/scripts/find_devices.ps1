# 零依赖发现欧宝设备：mDNS (_obot._tcp, UDP 多播 best-effort) + 同网段 /24 HTTP 探活双通道合并。
# 仅 Windows 10/11 内置 PowerShell 5.1+/7+ 与 .NET 标准库，零外部依赖。
# 用法: .\find_devices.ps1 [-Simulate|--simulate] [-Subnet 192.168.1.0/24] [-Port 8765] [-TimeoutMs 450] [-Cache PATH]

$Simulate = $false
$Subnet = $null
$Port = 8765
$TimeoutMs = 450
$Cache = $null

$argIndex = 0
while ($argIndex -lt $args.Count) {
    $arg = $args[$argIndex]
    switch -Regex ($arg) {
        '^(-Simulate|--simulate)$' { $Simulate = $true }
        '^(-Subnet|--subnet)$' { $argIndex++; $Subnet = $args[$argIndex] }
        '^(-Port|--port)$' { $argIndex++; $Port = [int]$args[$argIndex] }
        '^(-TimeoutMs|--timeout-ms)$' { $argIndex++; $TimeoutMs = [int]$args[$argIndex] }
        '^(-Cache|--cache)$' { $argIndex++; $Cache = $args[$argIndex] }
        default { Write-Warning "unknown arg: $arg" }
    }
    $argIndex++
}

if (-not $Cache) {
    $homeDir = if ($env:USERPROFILE) { $env:USERPROFILE } else { $HOME }
    $Cache = Join-Path $homeDir ".obot\devices.json"
}

function ConvertTo-JsonArray {
    param([object[]]$InputItems)
    if (-not $InputItems -or $InputItems.Count -eq 0) { return "[]" }
    return (ConvertTo-Json -InputObject @($InputItems) -Depth 5)
}

function New-DeviceObject {
    param($Health, [string]$BaseUrl, [string]$Source)
    $boardName = ""
    $deviceId = ""
    $deviceName = ""
    $edition = "standalone"
    $busy = $false
    $link = "none"
    if ($Health) {
        $names = @($Health.PSObject.Properties.Name)
        if ($names -contains "device_id" -and $Health.device_id) { $deviceId = [string]$Health.device_id }
        if ($names -contains "device_name" -and $Health.device_name) { $deviceName = [string]$Health.device_name }
        if ($names -contains "edition" -and $Health.edition) { $edition = [string]$Health.edition }
        if ($names -contains "busy") { $busy = [bool]$Health.busy }
        if ($names -contains "peripheral_link" -and $Health.peripheral_link) { $link = [string]$Health.peripheral_link }
        if ($names -contains "board_name" -and $Health.board_name) {
            $boardName = [string]$Health.board_name
        } elseif ($names -contains "board_id" -and $Health.board_id) {
            $boardName = [string]$Health.board_id
        }
    }
    return [ordered]@{
        device_id = $deviceId
        device_name = $deviceName
        base_url = $BaseUrl
        edition = $edition
        busy = $busy
        peripheral_link = $link
        board_name = $boardName
        discovery_source = $Source
    }
}

function Set-MissingDeviceField {
    param($Device, [string]$Key, [string]$Value)
    if (-not $Value) { return }
    $current = [string]$Device[$Key]
    if (-not $current -or $current -eq "none") {
        $Device[$Key] = $Value
    }
}

function Complete-DeviceFromTarget {
    param($Device, $Target)
    Set-MissingDeviceField -Device $Device -Key "board_name" -Value $Target.BoardName
    Set-MissingDeviceField -Device $Device -Key "peripheral_link" -Value $Target.Link
    Set-MissingDeviceField -Device $Device -Key "device_name" -Value $Target.DeviceName
    Set-MissingDeviceField -Device $Device -Key "device_id" -Value $Target.DeviceId
    Set-MissingDeviceField -Device $Device -Key "edition" -Value $Target.Edition
}

if ($Simulate) {
    $sample = @(
        @{ device_id = "sample-device-001"; device_name = "MEIZU20-0001"; base_url = "http://192.168.1.101:8765"; edition = "standalone"; busy = $false; peripheral_link = "ble_gatt"; board_name = "obot-l6cLxTXx"; discovery_source = "simulate" },
        @{ device_id = "sample-device-002"; device_name = "MEIZU20-0002"; base_url = "http://192.168.1.102:8765"; edition = "standalone"; busy = $true; peripheral_link = "usb_cdc"; board_name = "obot-005B1250"; discovery_source = "simulate" }
    )
    Write-Output (ConvertTo-JsonArray @($sample))
    return
}

function Get-LocalSubnetBase {
    if ($Subnet) {
        $parts = ($Subnet -split '/')[0] -split '\.'
        return "{0}.{1}.{2}" -f $parts[0], $parts[1], $parts[2]
    }
    try {
        $ip = $null
        $defaultRoute = Get-NetRoute -AddressFamily IPv4 -DestinationPrefix "0.0.0.0/0" -ErrorAction Stop |
            Sort-Object RouteMetric | Select-Object -First 1
        if ($defaultRoute) {
            $ip = Get-NetIPAddress -InterfaceIndex $defaultRoute.InterfaceIndex -AddressFamily IPv4 -ErrorAction Stop |
                Where-Object { $_.IPAddress -notlike "169.254.*" } |
                Select-Object -First 1 -ExpandProperty IPAddress
        }
        if (-not $ip) {
            $ip = Get-NetIPAddress -AddressFamily IPv4 -ErrorAction Stop |
                Where-Object { $_.IPAddress -notlike "127.*" -and $_.IPAddress -notlike "169.254.*" } |
                Select-Object -First 1 -ExpandProperty IPAddress
        }
        if ($ip) {
            $parts = $ip -split '\.'
            return "{0}.{1}.{2}" -f $parts[0], $parts[1], $parts[2]
        }
    } catch { }
    return "192.168.1"
}

function Read-DnsName {
    param([byte[]]$Data, [ref]$Offset, [int]$Depth = 0)
    if ($Depth -gt 20) { throw "DNS name compression loop" }
    $parts = @()
    $jumped = $false
    $end = $Offset.Value
    while ($true) {
        if ($Offset.Value -lt 0 -or $Offset.Value -ge $Data.Length) { throw "DNS name out of range" }
        $length = [int]$Data[$Offset.Value]
        if ($length -eq 0) {
            if (-not $jumped) { $end = $Offset.Value + 1 }
            break
        }
        if (($length -band 0xC0) -eq 0xC0) {
            if ($Offset.Value + 1 -ge $Data.Length) { throw "DNS pointer out of range" }
            $pointer = (($length -band 0x3F) -shl 8) -bor [int]$Data[$Offset.Value + 1]
            $subOffset = $pointer
            $sub = Read-DnsName -Data $Data -Offset ([ref]$subOffset) -Depth ($Depth + 1)
            if ($sub) { $parts += $sub }
            if (-not $jumped) { $end = $Offset.Value + 2 }
            break
        }
        $Offset.Value++
        if ($Offset.Value + $length -gt $Data.Length) { throw "DNS label out of range" }
        $parts += [System.Text.Encoding]::UTF8.GetString($Data, $Offset.Value, $length)
        $Offset.Value += $length
    }
    $Offset.Value = $end
    return ($parts -join ".")
}

function Read-MdnsTxt {
    param([byte[]]$Data, [int]$Start, [int]$Length)
    $items = @{}
    $pos = $Start
    $end = $Start + $Length
    while ($pos -lt $end -and $pos -lt $Data.Length) {
        $len = [int]$Data[$pos]
        $pos++
        if ($len -eq 0) { continue }
        if ($pos + $len -gt $end -or $pos + $len -gt $Data.Length) { break }
        $text = [System.Text.Encoding]::UTF8.GetString($Data, $pos, $len)
        $pos += $len
        $eq = $text.IndexOf('=')
        if ($eq -gt 0) {
            $items[$text.Substring(0, $eq)] = $text.Substring($eq + 1)
        }
    }
    return $items
}

function Parse-MdnsPacket {
    param([byte[]]$Data)
    $result = @{ Ptr = @{}; Srv = @{}; Txt = @{}; Addr = @{} }
    if (-not $Data -or $Data.Length -lt 12) { return $result }
    try {
        $qd = ([int]$Data[4] -shl 8) -bor [int]$Data[5]
        $an = ([int]$Data[6] -shl 8) -bor [int]$Data[7]
        $ns = ([int]$Data[8] -shl 8) -bor [int]$Data[9]
        $ar = ([int]$Data[10] -shl 8) -bor [int]$Data[11]
        $pos = 12
        for ($i = 0; $i -lt $qd; $i++) {
            [void](Read-DnsName -Data $Data -Offset ([ref]$pos))
            if ($pos + 4 -gt $Data.Length) { return $result }
            $pos += 4
        }
        $records = $an + $ns + $ar
        for ($i = 0; $i -lt $records; $i++) {
            if ($pos -ge $Data.Length) { break }
            $name = Read-DnsName -Data $Data -Offset ([ref]$pos)
            if ($pos + 10 -gt $Data.Length) { break }
            $rtype = ([int]$Data[$pos] -shl 8) -bor [int]$Data[$pos + 1]
            $rdlen = ([int]$Data[$pos + 8] -shl 8) -bor [int]$Data[$pos + 9]
            $pos += 10
            $rdataStart = $pos
            if ($rdataStart + $rdlen -gt $Data.Length) { break }
            $key = $name.ToLowerInvariant()
            if ($rtype -eq 12) {
                $namePos = $rdataStart
                $target = Read-DnsName -Data $Data -Offset ([ref]$namePos)
                if ($target) {
                    if (-not $result.Ptr.ContainsKey($key)) { $result.Ptr[$key] = @() }
                    if ($result.Ptr[$key] -notcontains $target) { $result.Ptr[$key] += $target }
                }
            } elseif ($rtype -eq 33) {
                if ($rdlen -ge 7) {
                    $priority = ([int]$Data[$rdataStart] -shl 8) -bor [int]$Data[$rdataStart + 1]
                    $weight = ([int]$Data[$rdataStart + 2] -shl 8) -bor [int]$Data[$rdataStart + 3]
                    $srvPort = ([int]$Data[$rdataStart + 4] -shl 8) -bor [int]$Data[$rdataStart + 5]
                    $namePos = $rdataStart + 6
                    $target = Read-DnsName -Data $Data -Offset ([ref]$namePos)
                    if ($target) {
                        $result.Srv[$key] = @{ Priority = $priority; Weight = $weight; Port = $srvPort; Target = $target }
                    }
                }
            } elseif ($rtype -eq 16) {
                $result.Txt[$key] = Read-MdnsTxt -Data $Data -Start $rdataStart -Length $rdlen
            } elseif ($rtype -eq 1) {
                if ($rdlen -eq 4) {
                    $ip = "{0}.{1}.{2}.{3}" -f [int]$Data[$rdataStart], [int]$Data[$rdataStart + 1], [int]$Data[$rdataStart + 2], [int]$Data[$rdataStart + 3]
                    $result.Addr[$key] = $ip
                }
            }
            # Advance by the declared RDLENGTH from the RData start only:
            # name decompression inside PTR/SRV must never shift the next record.
            $pos = $rdataStart + $rdlen
        }
    } catch {
        Write-Warning ("mDNS 报文解析失败，已忽略该报文: " + $_.Exception.Message)
    }
    return $result
}

function Get-MdnsTargets {
    $targets = @()
    try {
        $queryName = "_obot._tcp.local"
        $nameBytes = @()
        foreach ($label in $queryName.Split(".")) {
            $nameBytes += [byte]$label.Length
            $nameBytes += [System.Text.Encoding]::ASCII.GetBytes($label)
        }
        $nameBytes += [byte]0
        $packet = [System.Collections.Generic.List[byte]]::new()
        $packet.AddRange([byte[]](0,0, 0,0, 0,1, 0,0, 0,0, 0,0))
        $packet.AddRange($nameBytes)
        $packet.AddRange([byte[]](0,12, 0,1))
        $udp = [System.Net.Sockets.UdpClient]::new()
        $udp.Client.SetSocketOption([System.Net.Sockets.SocketOptionLevel]::Socket, [System.Net.Sockets.SocketOptionName]::ReuseAddress, $true)
        $udp.Client.Bind([System.Net.IPEndPoint]::new([System.Net.IPAddress]::Any, 5353))
        $udp.ReceiveTimeout = 300
        $endpoint = [System.Net.IPEndPoint]::new([System.Net.IPAddress]::Parse("224.0.0.251"), 5353)
        [void]$udp.Send($packet.ToArray(), $packet.Count, $endpoint)
        $deadline = [DateTime]::UtcNow.AddSeconds(1.5)
        $ptrs = @{}
        $srvs = @{}
        $txts = @{}
        $addrs = @{}
        while ([DateTime]::UtcNow -lt $deadline) {
            try {
                $data = $udp.Receive([ref]$endpoint)
            } catch { continue }
            $parsed = Parse-MdnsPacket -Data $data
            foreach ($k in $parsed.Ptr.Keys) {
                if (-not $ptrs.ContainsKey($k)) { $ptrs[$k] = @() }
                foreach ($v in @($parsed.Ptr[$k])) {
                    if ($ptrs[$k] -notcontains $v) { $ptrs[$k] += $v }
                }
            }
            foreach ($k in $parsed.Srv.Keys) { $srvs[$k] = $parsed.Srv[$k] }
            foreach ($k in $parsed.Txt.Keys) { $txts[$k] = $parsed.Txt[$k] }
            foreach ($k in $parsed.Addr.Keys) { $addrs[$k] = $parsed.Addr[$k] }
        }
        $udp.Close()

        $browseKey = "_obot._tcp.local"
        $instances = @()
        if ($ptrs.ContainsKey($browseKey)) { $instances = @($ptrs[$browseKey]) }
        if ($instances.Count -eq 0) {
            foreach ($k in $srvs.Keys) {
                if ($k -like "*._obot._tcp.local") { $instances += $k }
            }
        }
        foreach ($targetName in @($instances | Select-Object -Unique)) {
            $key = $targetName.ToLowerInvariant()
            $srv = $null
            if ($srvs.ContainsKey($key)) { $srv = $srvs[$key] }
            if (-not $srv) { continue }
            $txt = @{}
            if ($txts.ContainsKey($key)) { $txt = $txts[$key] }
            $hostName = [string]$srv.Target
            if (-not $hostName) { continue }
            $ip = ""
            $addrKey = $hostName.ToLowerInvariant()
            if ($addrs.ContainsKey($addrKey)) {
                $ip = [string]$addrs[$addrKey]
            } else {
                try {
                    foreach ($addr in [System.Net.Dns]::GetHostAddresses($hostName)) {
                        if ($addr.AddressFamily -eq [System.Net.Sockets.AddressFamily]::InterNetwork) {
                            $ip = $addr.ToString()
                            break
                        }
                    }
                } catch { }
            }
            if (-not $ip) { $ip = $hostName.TrimEnd(".") }
            $srvPort = [int]$srv.Port
            if ($txt.ContainsKey("port")) {
                try {
                    $txtPort = [int]$txt["port"]
                    if ($txtPort -gt 0 -and $txtPort -lt 65536) { $srvPort = $txtPort }
                } catch { }
            }
            $instanceName = $targetName -replace '\._obot\._tcp\.local\.?$', ''
            $deviceId = ""
            $deviceName = ""
            $edition = "standalone"
            $link = "none"
            $boardName = ""
            if ($txt.ContainsKey("device_id")) { $deviceId = [string]$txt["device_id"] }
            if ($txt.ContainsKey("device_name") -and $txt["device_name"]) { $deviceName = [string]$txt["device_name"] }
            if (-not $deviceName) { $deviceName = $instanceName }
            if ($txt.ContainsKey("edition") -and $txt["edition"]) { $edition = [string]$txt["edition"] }
            if ($txt.ContainsKey("link") -and $txt["link"]) { $link = [string]$txt["link"] }
            if ($txt.ContainsKey("peripheral") -and $txt["peripheral"] -and [string]$txt["peripheral"] -ne "none") {
                $boardName = [string]$txt["peripheral"]
            }
            $targets += [pscustomobject]@{
                Ip = $ip
                Host = $hostName
                Port = $srvPort
                Instance = $instanceName
                DeviceId = $deviceId
                DeviceName = $deviceName
                Edition = $edition
                Link = $link
                BoardName = $boardName
            }
        }
    } catch {
        Write-Warning ("mDNS 查询失败，已回退到 HTTP 探活: " + $_.Exception.Message)
    }
    return $targets
}

$found = [ordered]@{}
function Add-Device {
    param($Device)
    $key = [string]$Device["device_id"]
    if (-not $key) { $key = [string]$Device["base_url"] }
    if ($found.Contains($key)) {
        $existing = $found[$key]
        Set-MissingDeviceField -Device $Device -Key "device_id" -Value ([string]$existing["device_id"])
        Set-MissingDeviceField -Device $Device -Key "device_name" -Value ([string]$existing["device_name"])
        Set-MissingDeviceField -Device $Device -Key "board_name" -Value ([string]$existing["board_name"])
        Set-MissingDeviceField -Device $Device -Key "peripheral_link" -Value ([string]$existing["peripheral_link"])
        Set-MissingDeviceField -Device $Device -Key "edition" -Value ([string]$existing["edition"])
        $srcOld = [string]$existing["discovery_source"]
        $srcNew = [string]$Device["discovery_source"]
        if ($srcOld -eq "mdns+probe" -or $srcNew -eq "mdns+probe" -or (($srcOld -eq "mdns" -and $srcNew -eq "probe") -or ($srcOld -eq "probe" -and $srcNew -eq "mdns"))) {
            $Device["discovery_source"] = "mdns+probe"
        } elseif ($srcOld -and $srcNew -and $srcOld -ne $srcNew) {
            $Device["discovery_source"] = "mdns+probe"
        }
    }
    $found[$key] = $Device
}

if (-not ('System.Net.Http.HttpClient' -as [type])) {
    Add-Type -AssemblyName System.Net.Http
}

$client = [System.Net.Http.HttpClient]::new()
$client.Timeout = [TimeSpan]::FromMilliseconds([Math]::Max($TimeoutMs, 50))

function Probe-MdnsTargets {
    param([object[]]$Targets)
    $tasks = @()
    foreach ($target in @($Targets)) {
        if (-not $target -or -not $target.Ip -or $target.Port -le 0) { continue }
        $url = "http://$($target.Ip):$($target.Port)/v1/health"
        try {
            $task = $client.GetStringAsync($url)
            $tasks += [pscustomobject]@{ Target = $target; Url = $url; Task = $task }
        } catch { }
    }
    foreach ($item in $tasks) {
        $added = $false
        try {
            $body = $item.Task.GetAwaiter().GetResult()
            $health = $body | ConvertFrom-Json
            if ($health.service -eq "obot-open-api") {
                $device = New-DeviceObject -Health $health -BaseUrl $item.Url -Source "mdns"
                Complete-DeviceFromTarget -Device $device -Target $item.Target
                Add-Device $device
                $added = $true
            }
        } catch { }
        if (-not $added) {
            $target = $item.Target
            if ($target.DeviceId -or $target.DeviceName -or $target.Instance) {
                $fallback = [pscustomobject]@{
                    device_id = $target.DeviceId
                    device_name = $target.DeviceName
                    edition = $target.Edition
                    busy = $false
                    peripheral_link = $target.Link
                    board_name = $target.BoardName
                }
                $device = New-DeviceObject -Health $fallback -BaseUrl $item.Url -Source "mdns"
                Add-Device $device
            }
        }
    }
}

function Probe-Ips {
    param([string[]]$Ips, [string]$Source)
    $tasks = @()
    foreach ($ip in $Ips) {
        $url = "http://$ip`:$Port/v1/health"
        try {
            $task = $client.GetStringAsync($url)
            $tasks += [pscustomobject]@{ Ip = $ip; Url = $url; Task = $task }
        } catch { }
    }
    foreach ($item in $tasks) {
        try {
            $body = $item.Task.GetAwaiter().GetResult()
            $health = $body | ConvertFrom-Json
            if ($health.service -eq "obot-open-api") {
                Add-Device (New-DeviceObject -Health $health -BaseUrl $item.Url -Source $Source)
            }
        } catch { }
    }
}

$mdnsTargets = @(Get-MdnsTargets)
if ($mdnsTargets.Count -gt 0) { Probe-MdnsTargets -Targets $mdnsTargets }

$base = Get-LocalSubnetBase
# 全量 /24 探活包含 mDNS 已命中的地址：同设备会合并为 mdns+probe 并补齐 board_name。
$allIps = 1..254 | ForEach-Object { "$base.$_" }
Probe-Ips -Ips $allIps -Source "probe"

$devices = @($found.Values)
try {
    $cacheDir = Split-Path $Cache -Parent
    if ($cacheDir -and -not (Test-Path $cacheDir)) { New-Item -ItemType Directory -Force -Path $cacheDir | Out-Null }
    $merged = [ordered]@{}
    if (Test-Path $Cache) {
        try {
            foreach ($entry in (Get-Content $Cache -Raw | ConvertFrom-Json)) {
                $k = $entry.device_id
                if (-not $k) { $k = $entry.base_url }
                $merged[$k] = $entry
            }
        } catch { }
    }
    foreach ($device in $devices) {
        $k = $device["device_id"]
        if (-not $k) { $k = $device["base_url"] }
        $merged[$k] = $device
    }
    (ConvertTo-JsonArray @($merged.Values)) | Set-Content -Path $Cache -Encoding UTF8
} catch { }

Write-Output (ConvertTo-JsonArray $devices)
$client.Dispose()
