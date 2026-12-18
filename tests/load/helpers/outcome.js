// A status alone must never turn an unrecognized failure into a controlled refusal.
export function outcome(status, code, allowed409, validBody) {
  if (status >= 200 && status < 300 && validBody) return 'success';
  if (status === 409 && allowed409.includes(code)) return 'business';
  if (status === 429 && code === 'RATE_LIMITED') return 'rateLimit';
  if (status === 503 && code === 'CAPACITY_REJECTED') return 'capacity';
  return 'technical';
}
