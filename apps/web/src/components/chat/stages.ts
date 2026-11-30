/** What the chat says while an answer is on its way, before the agent reports its own steps. */
export const STAGES: Record<string, string> = {
  retrieving: "Searching your company's sources…",
  generating: "Writing an answer from what it found…",
};
