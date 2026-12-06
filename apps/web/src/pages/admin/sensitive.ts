import type { SensitiveFinding } from "@/api/workspace";

const NAMES: Record<string, [string, string]> = {
  private_key: ["private key", "private keys"],
  aws_access_key_id: ["AWS access key", "AWS access keys"],
  aws_secret_access_key: ["AWS secret key", "AWS secret keys"],
  github_token: ["GitHub token", "GitHub tokens"],
  slack_token: ["Slack token", "Slack tokens"],
  slack_webhook_url: ["Slack webhook", "Slack webhooks"],
  google_api_key: ["Google API key", "Google API keys"],
  jwt: ["access token (JWT)", "access tokens (JWT)"],
  secret_assignment: ["password or API key", "passwords or API keys"],
  credit_card: ["card number", "card numbers"],
  iban: ["IBAN", "IBANs"],
  aadhaar: ["Aadhaar number", "Aadhaar numbers"],
  indian_pan: ["PAN", "PANs"],
  us_ssn: ["Social Security number", "Social Security numbers"],
  email: ["email address", "email addresses"],
  phone: ["phone number", "phone numbers"],
};

/** "2 AWS access keys"; unknown (plugin) types fall back to their name. */
export function findingLabel(f: Pick<SensitiveFinding, "type" | "count">) {
  const [one, many] = NAMES[f.type] ?? [f.type.replaceAll("_", " "), f.type.replaceAll("_", " ")];
  return `${f.count} ${f.count === 1 ? one : many}`;
}
