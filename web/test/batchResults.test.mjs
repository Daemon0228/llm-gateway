import assert from 'node:assert/strict'
import test from 'node:test'
import { answers, failedQuestions, mergePolledResults, resultsCsv } from '../src/batchResults.ts'

const request = (id, status, billingStatus, reply, costMicro = null) => ({
  requestId: id, status, billingStatus, costMicro, frozenMicro: null, attempts: 1, error: null,
  result: reply ? { choices: [{ message: { content: reply } }] } : null,
})
const job = { id: 'batch-a', total: 3, succeeded: 1, failed: 1, items: [
  request('a', 'SUCCEEDED', 'SETTLED', ' \t=2,"test"\nline', '9007199254740993'),
  request('b', 'FAILED', 'RELEASED'),
  request('c', 'CANCELLED', 'NONE'),
] }
const draft = { id: job.id, model: 'mock', questions: ['first private question', 'second', 'third'] }

test('export preserves micro amounts, quotes and newlines without including local questions', () => {
  const csv = resultsCsv(job)
  assert.ok(csv.startsWith('\uFEFF'))
  assert.ok(csv.includes('"9007199254740993"'))
  assert.ok(csv.includes('"\' \t=2,""test""\nline"'))
  assert.ok(csv.includes('"RELEASED","",""'))
  assert.ok(!csv.includes('private question'))
  for (const prefix of ['+', '-', '@', '\r', ' ＝']) {
    const data = resultsCsv({ items: [request('a', 'SUCCEEDED', 'SETTLED', prefix + 'value', '0')] })
    assert.ok(data.includes('"\'' + prefix + 'value"'))
  }
})

test('only a matching local draft can prefill terminal uncharged failures, preserving line order', () => {
  assert.deepEqual(failedQuestions(job, draft), ['second'])
  assert.equal(answers(job, draft)[1].sequence, 2)
  for (const other of [null, { ...draft, id: 'other' }, { ...draft, questions: ['one'] }]) {
    assert.deepEqual(failedQuestions(job, other), [])
    assert.equal(answers(job, other)[0].question, undefined)
  }
  const active = { ...job, items: [...job.items.slice(0, 2), request('z', 'RUNNING', 'RESERVED')] }
  assert.deepEqual(failedQuestions(active, draft), [])
  const charged = { ...job, items: job.items.map(item => ({ ...item, billingStatus: 'SETTLED' })) }
  assert.deepEqual(failedQuestions(charged, draft), [])
})

test('compact polls reuse only the matching response, never stale costs or another batch', () => {
  const update = { ...job, frozenMicro: '0', items: [
    request('b', 'FAILED', 'RELEASED'), request('a', 'SUCCEEDED', 'SETTLED', null, '7'),
  ] }
  const merged = mergePolledResults(job, update)
  assert.equal(merged.items[1].result, job.items[0].result)
  assert.equal(merged.items[1].costMicro, '7')
  assert.equal(merged.items[0].result, null)
  assert.equal(mergePolledResults(job, { ...update, id: 'other' }).items[1].result, null)
  assert.equal(mergePolledResults(job, { ...update, succeeded: 2 }).items[1].result, null)
  assert.equal(update.items[1].result, null)
})
