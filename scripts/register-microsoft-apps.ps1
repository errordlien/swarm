<#
Registers Swarm's three apps with Microsoft, once, for everyone who uses Swarm.
Run it in PowerShell, signed in to the organisation that should own them:

    .\register-microsoft-apps.ps1

It makes no secrets, grants nothing and touches nothing else. Running it again
brings the same three apps up to date. It prints their ids, which go in
MicrosoftApps in core/src/main/kotlin/app/swarm/core/ServerPresets.kt.
#>
$ErrorActionPreference = 'Stop'

if (-not (Get-Module -ListAvailable Microsoft.Graph.Authentication)) {
    Install-Module Microsoft.Graph.Authentication -Scope CurrentUser -Repository PSGallery -Force
}
Connect-MgGraph -Scopes 'Application.ReadWrite.All' -ContextScope Process -NoWelcome
$context = Get-MgContext
Write-Host "Signed in as $($context.Account), organisation $($context.TenantId)."

function Get-Graph($path) { Invoke-MgGraphRequest -Method GET -Uri "https://graph.microsoft.com/v1.0/$path" -OutputType PSObject }

# Microsoft Graph's own list of permissions, so their ids don't have to be written here.
$graphId = '00000003-0000-0000-c000-000000000000'
$known = (Get-Graph "servicePrincipals(appId='$graphId')?`$select=oauth2PermissionScopes").oauth2PermissionScopes
function Get-Permissions($names) {
    foreach ($name in $names) {
        $scope = $known | Where-Object { $_.value -eq $name }
        if (-not $scope) { throw "Microsoft Graph has no permission called $name here." }
        @{ id = $scope.id; type = 'Scope' }
    }
}

$apps = @(
    @{
        name = 'Swarm'; key = 'FILES_AND_MAIL'; audience = 'AzureADandPersonalMicrosoftAccount'; resource = $graphId
        permissions = @(Get-Permissions @('User.Read', 'Mail.Read', 'Mail.Read.Shared', 'Calendars.Read', 'Files.Read', 'offline_access'))
    },
    @{
        name = 'Swarm Admin'; key = 'ADMIN'; audience = 'AzureADMultipleOrgs'; resource = $graphId
        permissions = @(Get-Permissions @(
            'MCP.Server.Access', 'User.Read', 'offline_access', 'User.Read.All', 'Group.Read.All', 'Application.Read.All', 'Policy.Read.All',
            'RoleManagement.Read.Directory', 'AuditLog.Read.All', 'Organization.Read.All', 'DeviceManagementManagedDevices.Read.All', 'DeviceManagementConfiguration.Read.All'))
    },
    @{
        # WorkIQAgent.Ask, by the ids in Microsoft's Work IQ quickstart.
        name = 'Swarm Work IQ'; key = 'WORK_IQ'; audience = 'AzureADMultipleOrgs'; resource = 'fdcc1f02-fc51-4226-8753-f668596af7f7'
        permissions = @(@{ id = '0b1715fd-f4bf-4c63-b16d-5be31f9847c2'; type = 'Scope' })
    }
)

$lines = foreach ($app in $apps) {
    $body = @{
        displayName = $app.name
        signInAudience = $app.audience
        # Something only installed apps use: there's no secret to leak, and Swarm proves each sign-in is its own.
        # Would allow signing in with a code typed on another device, which Swarm
        # never uses and phishers do.
        isFallbackPublicClient = $false
        publicClient = @{ redirectUris = @('http://localhost', 'https://login.microsoftonline.com/common/oauth2/nativeclient') }
        requiredResourceAccess = @(@{ resourceAppId = $app.resource; resourceAccess = $app.permissions })
        info = @{ supportUrl = 'https://github.com/errordlien/swarm/issues' }
        api = @{ requestedAccessTokenVersion = 2 }
        tags = @("swarm-app:$($app.key)")
    }
    $json = $body | ConvertTo-Json -Depth 6
    # By a tag only this script sets, so an unrelated app with the same name is left alone.
    $old = @((Get-Graph "applications?`$filter=tags/any(t:t eq 'swarm-app:$($app.key)')&`$select=id,appId").value)
    if ($old.Count -gt 0) {
        Invoke-MgGraphRequest -Method PATCH -Uri "https://graph.microsoft.com/v1.0/applications/$($old[0].id)" -Body $json -ContentType 'application/json' | Out-Null
        $id = $old[0].appId
    } else {
        $id = (Invoke-MgGraphRequest -Method POST -Uri 'https://graph.microsoft.com/v1.0/applications' -Body $json -ContentType 'application/json' -OutputType PSObject).appId
    }
    "$($app.key) = $id"
}
Disconnect-MgGraph | Out-Null
Write-Host "`nDone. These ids aren't secret. Send them to Claude to put in Swarm:"
$lines | ForEach-Object { Write-Host $_ }
