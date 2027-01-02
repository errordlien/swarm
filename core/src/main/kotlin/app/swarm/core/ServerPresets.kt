package app.swarm.core

import okhttp3.HttpUrl.Companion.toHttpUrl

/** How a server knows who's asking. */
enum class ServerAccess { OPEN, KEY, SIGN_IN, OWN_APP }

/** A tool server run or published by the company whose service it is, or a service Swarm brings the tools for. */
data class ServerPreset(
    val id: String,
    val name: String,
    /** Null when it's at the person's own address. */
    val url: String?,
    val access: ServerAccess,
    val about: String,
    /** What to do first. For [ServerAccess.OWN_APP], how to register an app of your own. */
    val setup: String = "",
    val help: String? = null,
    val example: String = "",
    /** Swarm's own registration with the service, so nobody has to make one. */
    val app: OwnClient? = null,
    /** What signing in with [app] takes. */
    val ready: String = "",
    /** What a workplace's admin approves for [app]. */
    val approval: List<String> = emptyList(),
    /** Someone may have more than one: two homes, or a work and a personal account. */
    val many: Boolean = url == null,
    /** It can read shared mailboxes too, once the person names them. */
    val mailboxes: Boolean = false,
    /** It can do more than read, as far as the person turns that on. */
    val parts: Boolean = false,
    /** Apps registered there come with a secret. */
    val secret: Boolean = false,
    /** Where the browser comes back to, if that has to be registered beforehand. */
    internal val port: Int = 0,
    /** What to ask for, where the service would otherwise have Swarm ask for everything there is. */
    internal val scopes: List<String> = emptyList(),
    /** What the sign-in page needs to be told besides. */
    internal val extras: Map<String, String> = emptyMap(),
    /** Services that share one registered app. */
    val family: String? = null,
)

private const val GOOGLE_PORT = 47814
private const val GOOGLE_STEPS = "Google wants you to make your own key to your account first. It takes a few minutes, and Gmail and Calendar can share it. Open Google's setup page, add http://localhost:$GOOGLE_PORT as the redirect URI, accept and continue. Then put the client ID and secret it gives you here."
/** Turns on everything needed, in the person's own account and for only them. */
private const val GOOGLE_SETUP = "https://console.cloud.google.com/auth/overview/personal?apis=ws,wsmcp,tasksmcp&clientType=web&isAgent=true"
/** Or it signs the person out after an hour. */
private val GOOGLE_EXTRAS = mapOf("access_type" to "offline", "prompt" to "select_account consent")
private fun google(vararg scopes: String) = scopes.map { "https://www.googleapis.com/auth/$it" }

/**
 * The ids of Swarm's apps at Microsoft, made by scripts/register-microsoft-apps.ps1.
 * They aren't secret: every sign-in shows them. Until one is filled in, people
 * register an app themselves. They're apart so each asks only for what it needs.
 */
internal object MicrosoftApps {
    const val FILES_AND_MAIL = ""
    const val ADMIN = ""
    const val WORK_IQ = ""
}

private fun app(id: String, tenant: String) = if (id.isEmpty()) null else OwnClient(id, tenant)

/** Only looking, across what Microsoft's admin server covers. It can ask an admin for more when it needs it. */
private val ADMIN_READS = listOf(
    "User.Read.All", "Group.Read.All", "Application.Read.All", "Policy.Read.All", "RoleManagement.Read.Directory", "AuditLog.Read.All", "Organization.Read.All",
    "DeviceManagementManagedDevices.Read.All", "DeviceManagementConfiguration.Read.All",
)

/** Checked against each company's own documentation on 30 December 2026. */
private val SLACK_SCOPES = listOf(
    "search:read.public", "search:read.private", "search:read.im", "search:read.mpim", "search:read.files", "search:read.users",
    "channels:history", "groups:history", "im:history", "mpim:history", "channels:read", "groups:read", "im:read", "mpim:read", "users:read", "files:read", "chat:write",
)

val serverPresets = listOf(
    ServerPreset("microsoft-learn", "Microsoft Learn", "https://learn.microsoft.com/api/mcp", ServerAccess.OPEN, "Search and read Microsoft's documentation and code samples."),
    ServerPreset(
        "microsoft-graph", "Microsoft 365", Microsoft365.URL, ServerAccess.OWN_APP, "Your Outlook mail, calendar and OneDrive files, and at work Teams and SharePoint. You choose what it may change. For work, school and personal accounts.",
        "Register an app in Microsoft Entra for any organisation and personal accounts, and add http://localhost under \"Mobile and desktop applications\". Leave the tenant ID empty, unless the app is only for one organisation. At work, an admin may have to approve it.",
        "https://learn.microsoft.com/en-us/entra/identity-platform/quickstart-register-app",
        app = app(MicrosoftApps.FILES_AND_MAIL, "common"),
        ready = "You'll sign in on Microsoft's own page, in your browser. At work, an admin may have to approve Swarm once first. Personal accounts don't need that.",
        approval = Microsoft365.SCOPES.map { "https://graph.microsoft.com/$it" }, many = true, mailboxes = true, parts = true,
    ),
    ServerPreset(
        "microsoft-365-admin", "Microsoft 365 Admin", "https://mcp.svc.cloud.microsoft/admin", ServerAccess.OWN_APP, "Look up users, groups, sign-ins, licences, policies and Intune devices in your organisation, through Microsoft's server for IT admins. It can't change anything from Swarm yet.",
        "Work accounts only. An admin registers an app in Microsoft Entra: add http://localhost under \"Mobile and desktop applications\", give it the delegated Microsoft Graph permissions MCP.Server.Access, User.Read and whichever others you need, like User.Read.All, then grant admin consent.",
        "https://learn.microsoft.com/en-us/graph/mcp-server/get-started",
        app = app(MicrosoftApps.ADMIN, "organizations"),
        ready = "Work accounts only. An admin has to approve it once for your organisation, before anyone signs in. You only see what your own admin roles allow.",
        approval = (listOf("MCP.Server.Access", "User.Read") + ADMIN_READS).map { "https://graph.microsoft.com/$it" },
    ),
    ServerPreset(
        "microsoft-365", "Microsoft 365 (WorkIQ)", "https://workiq.svc.cloud.microsoft/mcp", ServerAccess.OWN_APP, "Mail, calendar, files and Teams, through Microsoft's Work IQ.",
        "Work or school accounts only, and Microsoft bills your organisation for use. An admin has to turn on Work IQ, then register an app in Microsoft Entra: add http://localhost under \"Mobile and desktop applications\", and grant it the delegated permission WorkIQAgent.Ask.",
        "https://learn.microsoft.com/en-us/microsoft-365/copilot/extensibility/work-iq/claude",
        app = app(MicrosoftApps.WORK_IQ, "organizations"),
        ready = "Work or school accounts only, and Microsoft bills your organisation for use. An admin has to turn on Work IQ, then approve Swarm once.",
        approval = listOf("api://workiq.svc.cloud.microsoft/WorkIQAgent.Ask"),
    ),
    ServerPreset(
        "github", "GitHub", "https://api.githubcopilot.com/mcp/", ServerAccess.KEY, "Repositories, issues, pull requests and Actions.",
        "Make a personal access token on GitHub, with access to only what you want models to reach.", "https://github.com/settings/personal-access-tokens",
    ),
    ServerPreset(
        "home-assistant", "Home Assistant", null, ServerAccess.KEY, "See and control your smart home.",
        "Add the \"Model Context Protocol Server\" integration in Home Assistant, then make a long-lived access token at the bottom of your profile's Security tab.",
        "https://www.home-assistant.io/integrations/mcp_server/", "http://homeassistant.local:8123/api/mcp",
    ),
    ServerPreset(
        "gmail", "Gmail", "https://gmailmcp.googleapis.com/mcp/v1", ServerAccess.OWN_APP, "Search, read, draft, send and label mail in Gmail, through Google's own server.",
        GOOGLE_STEPS, GOOGLE_SETUP, many = true, secret = true, port = GOOGLE_PORT, scopes = google("gmail.readonly", "gmail.compose", "gmail.modify"), extras = GOOGLE_EXTRAS, family = "google",
    ),
    ServerPreset(
        "google-calendar", "Google Calendar", "https://calendarmcp.googleapis.com/mcp/v1", ServerAccess.OWN_APP, "See and change your Google calendars, through Google's own server.",
        GOOGLE_STEPS, GOOGLE_SETUP, many = true, secret = true, port = GOOGLE_PORT,
        scopes = google("calendar.calendarlist.readonly", "calendar.events.freebusy", "calendar.events.readonly", "calendar.events"), extras = GOOGLE_EXTRAS, family = "google",
    ),
    ServerPreset(
        "slack", "Slack", "https://mcp.slack.com/mcp", ServerAccess.OWN_APP, "Search and read Slack, and send messages as you, through Slack's own server.",
        "Slack only lets in apps made in your workspace, and its admin may have to approve yours. Make an app there. Under Agents, turn on the Slack MCP server. Under OAuth & Permissions, add http://localhost as a redirect URL, and these user token scopes: ${SLACK_SCOPES.joinToString()}. Then put the client ID and secret from Basic Information here.",
        "https://api.slack.com/apps", many = true, secret = true, scopes = SLACK_SCOPES, family = "slack",
    ),
    ServerPreset("terraform-registry", "Terraform", TerraformRegistry.URL, ServerAccess.OPEN, "Provider documentation, modules and policies from the public Terraform registry."),
    ServerPreset(
        "terraform", "Terraform (HCP)", "https://mcp.terraform.io/mcp", ServerAccess.KEY, "Your HCP Terraform workspaces, runs, variables and private registry.",
        "Needs a user or team API token from HCP Terraform. The free plan works. HashiCorp calls this a beta, not for production.", "https://developer.hashicorp.com/terraform/cloud-docs/integrations/mcp-server",
    ),
    ServerPreset("cloudflare", "Cloudflare", "https://mcp.cloudflare.com/mcp", ServerAccess.SIGN_IN, "Your Cloudflare account: DNS, Workers, storage and the rest."),
    ServerPreset("exa", "Exa web search", "https://mcp.exa.ai/mcp", ServerAccess.OPEN, "Search the web and read pages, through Exa. Free up to a daily limit, with no account. Exa sees what's searched for. You don't need it if your Honeycomb has search turned on."),
    ServerPreset("tavily", "Tavily web search", "https://mcp.tavily.com/mcp/", ServerAccess.SIGN_IN, "Search the web and read pages, through Tavily. Needs an account with them, and they see what's searched for."),
    ServerPreset("aws-knowledge", "AWS Knowledge", "https://knowledge-mcp.global.api.aws", ServerAccess.OPEN, "Search and read AWS documentation."),
    ServerPreset("gitlab", "GitLab", "https://gitlab.com/api/v4/mcp", ServerAccess.SIGN_IN, "Projects, issues and merge requests on GitLab.com."),
    ServerPreset("atlassian", "Atlassian", "https://mcp.atlassian.com/v2/mcp", ServerAccess.SIGN_IN, "Jira and Confluence."),
    ServerPreset("notion", "Notion", "https://mcp.notion.com/mcp", ServerAccess.SIGN_IN, "Search, read and write your Notion pages."),
    ServerPreset("linear", "Linear", "https://mcp.linear.app/mcp", ServerAccess.SIGN_IN, "Issues and projects."),
    ServerPreset("sentry", "Sentry", "https://mcp.sentry.dev/mcp", ServerAccess.SIGN_IN, "Errors and performance problems in your apps."),
    ServerPreset("hugging-face", "Hugging Face", "https://huggingface.co/mcp", ServerAccess.KEY, "Find models, datasets and Spaces.", "Make an access token on Hugging Face. Read access is enough for searching.", "https://huggingface.co/settings/tokens"),
    ServerPreset("stripe", "Stripe", "https://mcp.stripe.com", ServerAccess.SIGN_IN, "Payments, customers and invoices. It can move money, so keep it asking first. You'll sign in again every 14 days."),
)

/** Its tools are sorted in [GitHubCare]. */
internal const val GITHUB = "github"
/** Public documentation, with no account behind it, from companies that only see what's looked up. */
internal val DOCS = setOf("microsoft-learn", "terraform-registry", "aws-knowledge")

/** The ones that search the web. */
internal val SEARCHERS = setOf("exa", "tavily")

/** Whether an app registered for one also works for the other. */
internal fun sameFamily(a: ToolServer, b: ToolServer): Boolean {
    fun family(of: ToolServer) = serverPresets.firstOrNull { it.id == of.preset && it.url == of.url }?.family
    return family(a) != null && family(a) == family(b)
}

/** The app the person already registered for another service of [preset]'s. */
fun familyApp(preset: ServerPreset?, servers: List<ToolServer>): OwnClient? = preset?.family?.let { family ->
    servers.firstOrNull { s -> s.client != null && serverPresets.any { it.family == family && it.id == s.preset && it.url == s.url } }?.client
}

/** The preset's app of Swarm's own, but only at the address it was made for. */
internal fun sharedApp(server: ToolServer): OwnClient? = serverPresets.firstOrNull { it.id == server.preset && it.url == server.url }?.app

/** Where an admin approves [ServerPreset.app] for everyone in their organisation, with [shared] mailboxes and [parts] if someone wants them. */
fun approvalPage(preset: ServerPreset, shared: Boolean = false, parts: Set<MicrosoftPart> = emptySet()): String? = preset.app?.takeIf { preset.approval.isNotEmpty() }?.let { app ->
    // Microsoft's own blank page, for apps with no website to come back to.
    "https://login.microsoftonline.com/organizations/v2.0/adminconsent".toHttpUrl().newBuilder().addQueryParameter("client_id", app.id)
        .addQueryParameter("scope", (preset.approval + listOfNotNull("https://graph.microsoft.com/${Microsoft365.SHARED_MAIL}".takeIf { shared && preset.mailboxes }) + (if (preset.parts) parts.flatMap { it.scopes } else emptyList()).map { "https://graph.microsoft.com/$it" }).joinToString(" ")).addQueryParameter("redirect_uri", "https://login.microsoftonline.com/common/oauth2/nativeclient").build().toString()
}

/** These two had their names before there were others like them. */
internal fun ToolServer.named(): ToolServer = when {
    preset == "microsoft-365" && name == "Microsoft 365" -> copy(name = "Microsoft 365 (WorkIQ)")
    preset == "terraform" && name == "Terraform" -> copy(name = "Terraform (HCP)")
    else -> this
}
