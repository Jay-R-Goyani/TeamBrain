/** The TeamBrain mark (same as the favicon). */
export function Logo({ className }: { className?: string }) {
  return (
    <svg viewBox="0 0 32 32" aria-hidden className={className}>
      <rect width="32" height="32" rx="9" fill="#4338CA" />
      <path d="M9 11h14M16 11v12" stroke="#fff" strokeWidth="3" strokeLinecap="round" />
      <circle cx="23" cy="22" r="2.5" fill="#fff" />
    </svg>
  );
}
