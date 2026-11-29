const LABELS: Record<string, string> = {
  confluence: "Confluence",
  gdrive: "Google Drive",
  jira: "Jira",
  slack: "Slack",
  github: "GitHub",
  kayzen: "Sample data",
  "gitlab-handbook": "GitLab Handbook",
};

export function sourceLabel(source: string) {
  return LABELS[source] ?? source;
}

/** What kind of thing a document is, from its type: drives the icon and the label on source chips. */
export function documentKind(docType?: string | null): "page" | "ticket" | "chat" | "file" {
  if (!docType) return "page";
  if (docType === "ticket" || docType === "issue") return "ticket";
  if (docType.includes("chat") || docType === "message" || docType === "thread") return "chat";
  if (docType === "file" || docType === "pdf" || docType === "spreadsheet") return "file";
  return "page";
}
