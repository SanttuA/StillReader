param([string]$Apk)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$androidNamespace = 'http://schemas.android.com/apk/res/android'
$package = 'io.github.santtua.stillreader'
$launcher = "$package.MainActivity"
$renderers = @("$package.PdfRenderService", "$package.EpubRenderService")
$documentTypes = @('application/pdf', 'application/epub+zip')
if (-not $Apk) {
    $Apk = "$root/app/build/outputs/apk/release/app-release-unsigned.apk"
}

function Get-AndroidAttribute($Node, [string]$Name) {
    return $Node.GetAttribute($Name, $androidNamespace)
}

function Assert-SameSet([string[]]$Actual, [string[]]$Expected, [string]$Message) {
    if ($Actual.Count -ne $Expected.Count -or
        @(Compare-Object -CaseSensitive ($Actual | Sort-Object) ($Expected | Sort-Object)).Count -ne 0) {
        throw $Message
    }
}

function Assert-LaunchFilters($Activity) {
    $filters = @($Activity.SelectNodes('intent-filter'))
    if ($filters.Count -ne 2) { throw 'The launcher has unexpected intent filters.' }
    $seen = @{}
    foreach ($filter in $filters) {
        $actions = @($filter.SelectNodes('action'))
        $categories = @($filter.SelectNodes('category'))
        $data = @($filter.SelectNodes('data'))
        if ($actions.Count -ne 1 -or $categories.Count -ne 1) {
            throw 'A launcher intent filter has an unexpected action or category.'
        }
        $action = Get-AndroidAttribute $actions[0] 'name'
        $category = Get-AndroidAttribute $categories[0] 'name'
        if ($seen.ContainsKey($action)) { throw 'A launcher intent filter is duplicated.' }
        $seen[$action] = $true
        if ($action -ceq 'android.intent.action.MAIN') {
            if ($category -cne 'android.intent.category.LAUNCHER' -or $data.Count -ne 0) {
                throw 'The launcher filter has unexpected data.'
            }
        } elseif ($action -ceq 'android.intent.action.VIEW') {
            if ($category -cne 'android.intent.category.DEFAULT' -or
                @($data | Where-Object { (Get-AndroidAttribute $_ 'scheme') -cne 'content' }).Count -ne 0 -or
                @($data | Where-Object { $_.Attributes.Count -ne 2 }).Count -ne 0) {
                throw 'The external document filter is broader than the approved content URI filter.'
            }
            Assert-SameSet @($data | ForEach-Object { Get-AndroidAttribute $_ 'mimeType' }) $documentTypes `
                'The external document filter accepts unexpected MIME types.'
        } else {
            throw 'Found an unexpected launcher action.'
        }
    }
}

$mergedManifests = @(
    "$root/app/build/intermediates/merged_manifest/release/processReleaseMainManifest/AndroidManifest.xml",
    "$root/app/build/intermediates/merged_manifests/release/processReleaseManifest/AndroidManifest.xml"
) | Where-Object { Test-Path -LiteralPath $_ -PathType Leaf }
if (@($mergedManifests).Count -eq 0) { throw 'The merged release manifest is missing.' }

foreach ($path in $mergedManifests) {
    [xml]$manifest = Get-Content -LiteralPath $path -Raw
    if ($manifest.DocumentElement.GetAttribute('package') -cne $package -or
        $manifest.SelectNodes('/manifest/*[starts-with(local-name(), "uses-permission") or local-name()="permission"]').Count -ne 0) {
        throw 'The merged release manifest has an unexpected package or permission.'
    }
    $application = $manifest.SelectSingleNode('/manifest/application')
    if ((Get-AndroidAttribute $application 'allowBackup') -cne 'false' -or
        (Get-AndroidAttribute $application 'debuggable') -eq 'true') {
        throw 'The merged release manifest has an unexpected backup or debug setting.'
    }
    $components = @($application.SelectNodes('activity|activity-alias|service|receiver|provider'))
    $activity = @($components | Where-Object { $_.LocalName -ceq 'activity' })
    $services = @($components | Where-Object { $_.LocalName -ceq 'service' })
    if ($components.Count -ne 3 -or $activity.Count -ne 1 -or $services.Count -ne 2 -or
        (Get-AndroidAttribute $activity[0] 'name') -cne $launcher -or
        (Get-AndroidAttribute $activity[0] 'exported') -cne 'true') {
        throw 'The merged release manifest has an unexpected launcher or component set.'
    }
    Assert-SameSet @($services | ForEach-Object { Get-AndroidAttribute $_ 'name' }) $renderers `
        'The merged release manifest has unexpected renderer services.'
    foreach ($service in $services) {
        if ((Get-AndroidAttribute $service 'exported') -cne 'false' -or
            (Get-AndroidAttribute $service 'isolatedProcess') -cne 'true' -or
            $service.SelectNodes('intent-filter').Count -ne 0) {
            throw 'A merged renderer service is exported, not isolated, or has an intent filter.'
        }
    }
    Assert-LaunchFilters $activity[0]
}

$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { $env:ANDROID_SDK_ROOT }
if (-not $sdk) { throw 'Set ANDROID_HOME to the Android SDK installation.' }
$aapt = "$sdk/build-tools/36.0.0/aapt"
if ($env:OS -eq 'Windows_NT') { $aapt += '.exe' }
if (-not (Test-Path -LiteralPath $Apk -PathType Leaf)) { throw 'The release APK is missing.' }

$permissions = & $aapt dump permissions $Apk
if ($LASTEXITCODE -ne 0 -or $permissions -cnotcontains "package: $package" -or
    @($permissions | Where-Object { $_ -match '^(uses-)?permission' }).Count -ne 0) {
    throw 'The release APK permission check failed.'
}
$tree = & $aapt dump xmltree $Apk AndroidManifest.xml
if ($LASTEXITCODE -ne 0) { throw 'Could not decode the packaged Android manifest.' }
$components = @($tree | Where-Object { $_ -match '^\s*E: (activity|activity-alias|service|receiver|provider)\s' })
$xmlTree = $tree -join "`n"
$activity = [regex]::Match($xmlTree, '(?m)^ {6}E: activity [^\n]*\n(?: {8,}[^\n]*\n?)*').Value
$services = @([regex]::Matches($xmlTree, '(?m)^ {6}E: service [^\n]*\n(?: {8,}[^\n]*\n?)*') | ForEach-Object { $_.Value })
$mimeTypes = @([regex]::Matches($activity, 'android:mimeType\(0x[0-9a-f]+\)="([^"]*)"') | ForEach-Object { $_.Groups[1].Value })
if ($components.Count -ne 3 -or $services.Count -ne 2 -or
    $activity -cnotmatch ('android:name\(0x[0-9a-f]+\)="' + [regex]::Escape($launcher) + '"') -or
    $activity -notmatch 'android:exported\(0x[0-9a-f]+\)=\(type 0x12\)0xffffffff' -or
    $activity -notmatch 'android:scheme\(0x[0-9a-f]+\)="content"' -or
    -not ($tree -match 'android:allowBackup\(0x[0-9a-f]+\)=\(type 0x12\)0x0\b') -or
    ($tree -match 'android:debuggable\(0x[0-9a-f]+\)=\(type 0x12\)0xffffffff')) {
    throw 'The packaged release manifest differs from the approved launcher or renderer settings.'
}
Assert-SameSet $mimeTypes $documentTypes 'The packaged launcher accepts unexpected MIME types.'
$serviceNames = @()
foreach ($service in $services) {
    $name = [regex]::Match($service, 'android:name\(0x[0-9a-f]+\)="([^"]*)"').Groups[1].Value
    $serviceNames += $name
    if ($service -notmatch 'android:exported\(0x[0-9a-f]+\)=\(type 0x12\)0x0\b' -or
        $service -notmatch 'android:isolatedProcess\(0x[0-9a-f]+\)=\(type 0x12\)0xffffffff' -or
        $service -match 'E: intent-filter') {
        throw 'A packaged renderer service is exported, not isolated, or has an intent filter.'
    }
}
Assert-SameSet $serviceNames $renderers 'The packaged manifest has unexpected renderer services.'

Write-Output 'The merged release manifest and APK request zero permissions and expose only the launcher. The PDF and EPUB renderers are private and isolated.'
