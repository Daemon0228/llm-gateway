export const BATCH_POLL_INTERVAL = 1500

export function batchRetryDelay(failures: number) {
  return Math.min(30_000, BATCH_POLL_INTERVAL * 2 ** failures)
}

export function isTransientBatchStatus(status: number) {
  return status === 408 || status === 429 || (status >= 500 && status < 600)
}
