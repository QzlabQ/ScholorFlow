import { expect, test } from '@playwright/test'

if (process.env.SF_E2E_EDGE) test.use({ channel: 'msedge' })

test.skip(!process.env.VITE_API_MOCK, '统计固定样本用例需要模拟响应')

test('E2E-08 合作关系图、学者筛选与空结果', async ({ page, baseURL }) => {
  await page.goto(new URL('/statistics', baseURL ?? 'http://127.0.0.1:5173').href)
  const section = page.getByRole('region', { name: '论文合作关系' })
  const detail = section.getByRole('table', { name: '合作关系明细' })
  await expect(detail).toBeVisible()
  await expect(detail.getByRole('row')).toHaveCount(2)
  await expect(detail).toContainText('林晓宁')
  await expect(detail).toContainText('陈之远')
  await expect(detail).toContainText('1 篇')
  await expect(section.locator('svg')).toBeVisible()

  await section.getByLabel('学者节点').selectOption('00000000-0000-4000-8000-000000000011')
  await expect(section.getByText('仅展示与所选学者直接相连的关系。')).toBeVisible()
  await expect(detail).toContainText('1 篇')

  await section.getByLabel('最低合作次数').fill('2')
  await expect(section.getByText(/当前范围没有符合条件的合作关系/)).toBeVisible()
  await expect(detail).toHaveCount(0)

  await section.getByLabel('最低合作次数').fill('1')
  await expect(detail).toBeVisible()
})
