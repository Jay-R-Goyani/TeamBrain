/** How close to the end (in px) still counts as "reading the latest": the chat keeps following there. */
export const FOLLOW_THRESHOLD = 120;

/** True when a scrolled box shows its end, give or take the threshold. */
export function isNearBottom(el: { scrollTop: number; scrollHeight: number; clientHeight: number }, threshold = FOLLOW_THRESHOLD) {
  return el.scrollHeight - el.scrollTop - el.clientHeight <= threshold;
}
