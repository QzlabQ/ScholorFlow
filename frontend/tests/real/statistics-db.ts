import { execFileSync } from 'node:child_process'
import { readFileSync } from 'node:fs'
import { expect, type APIRequestContext } from '@playwright/test'
import type { components } from '../../src/api/generated/schema'

type Schema = components['schemas']
export type Scope = {
  year?: number
  institution?: string
  domain?: string
  type?: 'paper' | 'project' | 'award'
}

const database = 'scholar_statistics_102'
export const id = (n: number) => '10200000-0000-4000-8000-' + String(n).padStart(12, '0')

function sql(statement: string, scope: Scope = {}) {
  if (
    process.env.PGDATABASE !== database ||
    process.env.PGHOST !== '127.0.0.1' ||
    !process.env.PGPORT
  )
    throw new Error('请先配置本机 E2E-08 专用测试库，禁止连接开发库或演示库')
  return execFileSync(
    'psql',
    [
      '-XqAtw',
      '-h',
      '127.0.0.1',
      '-d',
      database,
      '-v',
      'ON_ERROR_STOP=1',
      '-v',
      'scope=' + JSON.stringify(scope),
      '-f',
      '-',
    ],
    {
      env: { ...process.env, PGHOSTADDR: '127.0.0.1', PGCLIENTENCODING: 'UTF8' },
      encoding: 'utf8',
      input: 'SET search_path = scholar, pg_catalog;\n' + statement,
    },
  ).trim()
}

export async function prepare(request: APIRequestContext) {
  // 先读后写。核对同一公开版本及其精确更新时间，避免网页和 psql 使用不同的库。
  const response = await request.get('/api/v1/statistics?dimensions=year&metric=achievement_count')
  expect(response.ok()).toBeTruthy()
  const stats: Schema['Statistics'] = await response.json()
  const state = sql(`SELECT version, floor(extract(epoch FROM updated_at) * 1000),
    (SELECT count(*) FROM public_work) FROM cache_epoch WHERE namespace='public'`)
  expect(state, '请确认网站与 psql 连接的是同一独立测试库').toBe(
    [stats.data_version, Date.parse(stats.updated_at), stats.sample_count].join('|'),
  )
  if (sql('SELECT count(*) FROM achievement') === '0') {
    sql(readFileSync(new URL('./statistics-fixture.sql', import.meta.url), 'utf8'))
  }
  const sample = [301, 302, 303].map(id)
  expect(
    sql('SELECT id FROM achievement ORDER BY id').split(/\r?\n/),
    '测试库中存在其他成果',
  ).toEqual(sample)
  expect(
    sql('SELECT id FROM public_work ORDER BY id').split(/\r?\n/),
    '样本公开范围异常，请核对上次操作是否中断，不要在此库继续写入',
  ).toEqual(sample)
  expect(
    sql(`SELECT count(DISTINCT source_id) FROM achievement_source a
    JOIN source_record r ON r.id=a.record_id JOIN data_source s ON s.id=r.source_id
    WHERE achievement_id='${id(301)}' AND s.source_name IN ('issue102-1','issue102-2')`),
  ).toBe('2')
}

export function setPaperVisible(visible: boolean) {
  sql(`BEGIN;
    SELECT set_config('sf.request_id', gen_random_uuid()::text, true),
           set_config('sf.system_actor', 'issue102-fixture', true),
           set_config('sf.reason', 'E2E-08 cache invalidation', true);
    UPDATE achievement SET visibility='${visible ? 'public' : 'private'}',
           record_version=record_version+1 WHERE id='${id(301)}';
    COMMIT;`)
}

export type Facts = {
  version: number
  works: number
  scholars: number
  years: [number, number, number][]
  ranks: Schema['Ranking']['items']
  papers: number
  edges: Schema['Network']['edges']
}

const query = readFileSync(new URL('./statistics-facts.sql', import.meta.url), 'utf8')

export function facts(scope: Scope): Facts {
  return JSON.parse(sql(query, scope))
}
