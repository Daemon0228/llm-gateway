import assert from 'node:assert/strict'
import test from 'node:test'
import { batchRetryDelay, isTransientBatchStatus } from '../src/batchPolling.ts'

test('poll retries back off and cap at 30 seconds', () => {
  assert.deepEqual([1, 2, 3, 4, 5, 20].map(batchRetryDelay), [3000, 6000, 12000, 24000, 30000, 30000])
})

test('transient failures retry but invalid or unauthorized requests do not', () => {
  for (const status of [408, 429, 500, 502, 503, 504]) assert.equal(isTransientBatchStatus(status), true, String(status))
  for (const status of [200, 400, 401, 403, 404]) assert.equal(isTransientBatchStatus(status), false, String(status))
})
