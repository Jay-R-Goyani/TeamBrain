package com.teambrain.admin.internal;

import java.util.ArrayList;
import java.util.List;

/**
 * The sources a workspace admin can connect, as the web app shows them. The fields are exactly what
 * each connector's factory validates (config) or requires as secrets, per auth mode; values of
 * {@code secret} fields are stored encrypted and never returned.
 */
final class Integrations {

    static final String KAYZEN = "kayzen";
    static final String HANDBOOK = "gitlab-handbook";

    private Integrations() {
    }

    /**
     * {@code type}: text, list (the value is a JSON array) or select (one of {@code options}).
     * {@code mode}: the auth mode the field belongs to, or null when it applies to every mode.
     * Secret fields go in the request's secrets, everything else in its config.
     */
    record Field(String key, String label, String type, boolean required, boolean secret, String help,
            String placeholder, String mode, List<String> options) {

        static Field text(String key, String label, boolean required, String help, String placeholder, String mode) {
            return new Field(key, label, "text", required, false, help, placeholder, mode, null);
        }

        static Field secret(String key, String label, String help, String mode) {
            return new Field(key, label, "text", true, true, help, null, mode, null);
        }

        static Field select(String key, String label, String help, List<String> options) {
            return new Field(key, label, "select", false, false, help, null, null, options);
        }

        static Field list(String key, String label, String help, String placeholder) {
            return new Field(key, label, "list", false, false, help, placeholder, null, null);
        }
    }

    /** {@code status}: available, unavailable (not on this server or workspace) or coming_soon. */
    record Integration(String type, String name, String description, String status, List<String> authModes,
            List<Field> fields, String docsUrl) {

        Integration withFields(Field... more) {
            var all = new ArrayList<>(fields);
            all.addAll(List.of(more));
            return new Integration(type, name, description, status, authModes, List.copyOf(all), docsUrl);
        }
    }

    static List<Integration> catalog(boolean demoWorkspace, boolean handbookCloned) {
        return List.of(
                new Integration("gdrive", "Google Drive",
                        "Docs, Sheets, Slides and files from My Drive or a shared drive, with their sharing settings.",
                        "available", List.of("oauth"), List.of(
                                Field.text("clientId", "OAuth client ID", true,
                                        "From an OAuth client (Web application) in your Google Cloud project; add "
                                                + "TeamBrain's callback URL as an authorized redirect URI.",
                                        "1234567890-abc.apps.googleusercontent.com", null),
                                Field.secret("clientSecret", "OAuth client secret", null, null),
                                Field.select("corpus", "What to sync",
                                        "Files the authorizing account can see (user), or one shared drive (drive).",
                                        List.of("user", "drive")),
                                Field.text("driveId", "Shared drive ID", false,
                                        "Only when syncing one shared drive.", "0AF...", null)),
                        "https://developers.google.com/workspace/guides/create-credentials"),
                new Integration("slack", "Slack",
                        "Public channel conversations, and private channels the app is invited to if you opt in.",
                        "available", List.of("oauth", "token"), List.of(
                                Field.text("clientId", "Slack app client ID", true,
                                        "From your Slack app's Basic Information page.", "1234567890.1234567890",
                                        "oauth"),
                                Field.secret("clientSecret", "Slack app client secret", null, "oauth"),
                                Field.secret("botToken", "Bot token", "xoxb-… token of an installed app.", "token"),
                                Field.select("joinPublicChannels", "Read all public channels",
                                        "TeamBrain joins public channels itself (anyone in the workspace can read "
                                                + "them). Choose false to read only channels you invite the app to.",
                                        List.of("true", "false")),
                                Field.select("includePrivateChannels", "Include private channels the app is in",
                                        "Private channel messages stay visible only to that channel's members.",
                                        List.of("false", "true")),
                                Field.list("channels", "Only these channels", "Channel IDs; empty means all.",
                                        "C0123ABCD, C0456EFGH")),
                        "https://api.slack.com/authentication/oauth-v2"),
                atlassian("confluence", "Confluence", "Pages and blog posts with space permissions and page restrictions.",
                        Field.list("spaces", "Only these spaces", "Space keys; empty means all you can see.", "ENG, HR")),
                atlassian("jira", "Jira", "Issues and comments with project permissions and security levels.",
                        Field.list("projects", "Only these projects", "Project keys; empty means all.", "MOB, PAY"),
                        Field.select("applicationRoleAccess", "Issues open to all Jira users",
                                "\"tenant\" lets everyone in the workspace read issues Jira opens to all users.",
                                List.of("none", "tenant"))),
                new Integration(KAYZEN, "Kayzen Technology sample data",
                        "Generated pages, tickets and chat threads of a fictional company, with realistic people and "
                                + "permissions. For trying TeamBrain; not a real source.",
                        demoWorkspace ? "available" : "unavailable", List.of("none"), List.of(), null),
                new Integration(HANDBOOK, "GitLab Handbook",
                        "GitLab's public handbook from a clone on this server: public pages, readable by everyone.",
                        handbookCloned ? "available" : "unavailable", List.of("none"), List.of(),
                        "https://handbook.gitlab.com"),
                new Integration("github", "GitHub", "Repositories, issues and pull requests.", "coming_soon",
                        List.of(), List.of(), null));
    }

    private static Integration atlassian(String type, String name, String description, Field... extra) {
        return new Integration(type, name, description, "available", List.of("api_token", "oauth"), List.of(
                Field.text("siteUrl", "Site URL", true, null, "https://your-company.atlassian.net", null),
                Field.text("email", "Account email", true, "The account the API token belongs to.", "admin@company.com",
                        "api_token"),
                Field.secret("apiToken", "API token", "Create one at id.atlassian.com → Security → API tokens.",
                        "api_token"),
                Field.text("clientId", "OAuth 2.0 client ID", true, "From your app in the Atlassian developer console.",
                        null, "oauth"),
                Field.secret("clientSecret", "OAuth 2.0 client secret", null, "oauth")),
                "https://developer.atlassian.com/cloud/" + type + "/").withFields(extra);
    }
}
