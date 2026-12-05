const LABELS: Record<string, string> = {
  confluence: "Confluence",
  gdrive: "Google Drive",
  jira: "Jira",
  slack: "Slack",
  github: "GitHub",
  kayzen: "Sample data",
  "gitlab-handbook": "GitLab Handbook",
};

/** The connector type behind a source: a workspace's second Jira site is "jira.eu". */
export function sourceType(source: string) {
  const dot = source.indexOf(".");
  return dot < 0 ? source : source.slice(0, dot);
}

export function sourceLabel(source: string) {
  const type = sourceType(source);
  const label = LABELS[type] ?? type;
  return type === source ? label : `${label} (${source.slice(type.length + 1)})`;
}

/** What kind of thing a document is, from its type: drives the icon and the label on source chips. */
export function documentKind(docType?: string | null): "page" | "ticket" | "chat" | "file" {
  if (!docType) return "page";
  if (docType === "ticket" || docType === "issue") return "ticket";
  if (docType.includes("chat") || docType === "message" || docType === "thread") return "chat";
  if (docType === "file" || docType === "pdf" || docType === "spreadsheet") return "file";
  return "page";
}
