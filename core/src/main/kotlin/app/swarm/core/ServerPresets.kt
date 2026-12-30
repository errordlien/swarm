package app.swarm.core

/** How a server knows who's asking. */
enum class ServerAccess { OPEN, KEY, SIGN_IN, OWN_APP }

/** A tool server run or published by the company whose service it is. [url] is null when it's at the person's own address. */
data class ServerPreset(val id: String, val name: String, val url: String?, val access: ServerAccess, val about: String, val setup: String = "", val help: String? = null, val example: String = "")

/** Checked against each company's own documentation on 30 December 2026. */
val serverPresets = listOf(
    ServerPreset("microsoft-learn", "Microsoft Learn", "https://learn.microsoft.com/api/mcp", ServerAccess.OPEN, "Search and read Microsoft's documentation and code samples."),
    ServerPreset(
        "microsoft-365", "Microsoft 365", "https://workiq.svc.cloud.microsoft/mcp", ServerAccess.OWN_APP, "Mail, calendar, files and Teams, through Microsoft's Work IQ.",
        "Work or school accounts only, and Microsoft bills your organisation for use. An admin has to turn on Work IQ, then register an app in Microsoft Entra: add http://localhost under \"Mobile and desktop applications\", and grant it the delegated permission WorkIQAgent.Ask.",
        "https://learn.microsoft.com/en-us/microsoft-365/copilot/extensibility/work-iq/claude",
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
        "terraform", "Terraform", "https://mcp.terraform.io/mcp", ServerAccess.KEY, "Terraform's registry, and your HCP Terraform workspaces.",
        "Needs a user or team API token from HCP Terraform. The free plan works. HashiCorp calls this a beta, not for production.", "https://developer.hashicorp.com/terraform/cloud-docs/integrations/mcp-server",
    ),
    ServerPreset("cloudflare", "Cloudflare", "https://mcp.cloudflare.com/mcp", ServerAccess.SIGN_IN, "Your Cloudflare account: DNS, Workers, storage and the rest."),
    ServerPreset("aws-knowledge", "AWS Knowledge", "https://knowledge-mcp.global.api.aws", ServerAccess.OPEN, "Search and read AWS documentation."),
    ServerPreset("gitlab", "GitLab", "https://gitlab.com/api/v4/mcp", ServerAccess.SIGN_IN, "Projects, issues and merge requests on GitLab.com."),
    ServerPreset("atlassian", "Atlassian", "https://mcp.atlassian.com/v2/mcp", ServerAccess.SIGN_IN, "Jira and Confluence."),
    ServerPreset("notion", "Notion", "https://mcp.notion.com/mcp", ServerAccess.SIGN_IN, "Search, read and write your Notion pages."),
    ServerPreset("linear", "Linear", "https://mcp.linear.app/mcp", ServerAccess.SIGN_IN, "Issues and projects."),
    ServerPreset("sentry", "Sentry", "https://mcp.sentry.dev/mcp", ServerAccess.SIGN_IN, "Errors and performance problems in your apps."),
    ServerPreset("hugging-face", "Hugging Face", "https://huggingface.co/mcp", ServerAccess.KEY, "Find models, datasets and Spaces.", "Make an access token on Hugging Face. Read access is enough for searching.", "https://huggingface.co/settings/tokens"),
    ServerPreset("stripe", "Stripe", "https://mcp.stripe.com", ServerAccess.SIGN_IN, "Payments, customers and invoices. It can move money, so keep it asking first. You'll sign in again every 14 days."),
)
