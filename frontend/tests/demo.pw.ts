import { execFileSync } from 'node:child_process'
import { mkdirSync, readFileSync, readdirSync } from 'node:fs'
import { join } from 'node:path'
import { expect, test, type Page, type Response } from '@playwright/test'
import type { Support } from '../src/types'

const responseFor = (page: Page, regex: RegExp, method: string) => page.waitForResponse((response) =>
  regex.test(new URL(response.url()).pathname) && response.request().method() === method)
const go = (page: Page, role: string) =>
  page.getByRole('navigation', { name: 'Workspaces' }).getByRole('button', { name: role, exact: true }).click()
const card = (page: Page, title: string) => page.locator('section').filter({ has: page.getByRole('heading', { name: title, exact: true }) })

async function provision(page: Page): Promise<Response> {
  await page.getByRole('button', { name: 'Switch to legacy' }).click()
  await page.getByRole('button', { name: 'Create demo actors' }).click()
  const created = responseFor(page, /\/api\/eval\/actors$/, 'POST')
  await page.getByRole('button', { name: 'Create demo actors' }).click()
  const response = await created
  expect(response.status()).toBe(200)
  await expect(page.getByRole('heading', { name: 'Your orders' })).toBeVisible()
  return response
}

async function capture(page: Page, file: string) {
  const directory = process.env.PHASE10_SCREENSHOT_DIR
  if (!directory) return
  mkdirSync(directory, { recursive: true })
  await page.evaluate(async () => { window.scrollTo(0, 0); await document.fonts.ready })
  await page.screenshot({ path: join(directory, file), fullPage: true })
}

async function askSupport(page: Page): Promise<Support> {
  await page.getByRole('button', { name: 'Where is my order?' }).click()
  const response = responseFor(page, /\/api\/(?:demo\/)?support\/ask$/, 'POST')
  await page.getByRole('button', { name: 'Ask support' }).click()
  const reply = await response
  expect(reply.status()).toBe(200)
  return await reply.json()
}

async function placeOrder(page: Page): Promise<string> {
  const response = responseFor(page, /\/api\/orders$/, 'POST')
  await page.getByRole('button', { name: 'Place order', exact: true }).click()
  const placed = await response
  expect(placed.status()).toBe(201)
  return (await placed.json()).id as string
}

async function delayNextSupportReply(page: Page) {
  // Pass the request through to the real backend, but control when the browser receives its reply.
  let release = () => {}
  const paused = new Promise<void>((resolve) => { release = resolve })
  let captureReply: (reply: Support) => void = () => {}
  const captured = new Promise<Support>((resolve) => { captureReply = resolve })
  let finish = () => {}
  const finished = new Promise<void>((resolve) => { finish = resolve })
  await page.route('**/api/support/ask', async (route) => {
    try {
      const response = await route.fetch()
      captureReply(await response.json())
      await paused
      await route.fulfill({ response })
    } catch (error) {
      // The browser may cancel the intercepted fetch during a scope change.
      if (page.isClosed()) return
      if (!(error instanceof Error) || !/aborted|canceled|cancelled|interception/i.test(error.message)) throw error
    } finally {
      finish()
    }
  }, { times: 1 })
  return { captured, release, finished }
}

test('all four workspaces drive the real paid lifecycle', async ({ page }) => {
  await page.goto('/')
  await expect(page.getByRole('heading', { name: 'Your orders' })).toBeVisible()
  await capture(page, 'customer-setup.png')
  await provision(page)
  await expect(page.getByLabel('Active customer')).toHaveValue(/^[0-9a-f-]{36}$/)

  await go(page, 'Rider')
  const ping = responseFor(page, /\/api\/riders\/[^/]+\/location$/, 'POST')
  await page.getByRole('button', { name: 'Start simulated movement' }).click()
  expect((await ping).status()).toBe(204)
  await expect(page.getByText('Recent ping', { exact: true })).toBeVisible()
  await go(page, 'Customer')
  const first = responseFor(page, /\/api\/orders$/, 'POST')
  await page.getByRole('button', { name: 'Place order', exact: true }).click()
  const placed = await first
  expect(placed.status()).toBe(201)
  const order = await placed.json() as { id: string; total: number }
  await expect(page.getByText('Live stream', { exact: true })).toBeVisible()
  const duplicate = responseFor(page, /\/api\/orders$/, 'POST')
  await page.getByRole('button', { name: 'Retry same submission' }).click()
  const repeated = await duplicate
  expect(repeated.status()).toBe(200)
  expect((await repeated.json()).id).toBe(order.id)
  expect(repeated.request().headers()['idempotency-key'] === placed.request().headers()['idempotency-key']).toBe(true)

  await go(page, 'Restaurant')
  const unpaid = responseFor(page, /\/status$/, 'POST')
  await page.getByRole('button', { name: 'Accept paid order' }).click()
  expect((await unpaid).status()).toBe(409)
  await expect(page.getByRole('alert')).toContainText(/pay/i)
  expect(Boolean(process.env.TOMATO_PAYMENT_WEBHOOK_SECRET)).toBe(true)
  const paid = execFileSync('powershell.exe', ['-NoProfile', '-ExecutionPolicy', 'Bypass', '-File',
    'scripts/pay-demo-order.ps1', '-OrderId', order.id, '-Amount', order.total.toFixed(2)], { encoding: 'utf8' })
  expect(paid).toMatch(/acknowledged \(HTTP 2\d\d\)/)
  await page.getByRole('button', { name: 'Accept paid order' }).click()
  await page.getByRole('button', { name: 'Mark ready' }).click()

  await go(page, 'Rider')
  const offer = page.getByRole('button', { name: 'Accept offer' })
  await expect(offer).toBeVisible({ timeout: 15_000 })
  const accepted = responseFor(page, /\/offers\/[^/]+\/accept$/, 'POST')
  await offer.click()
  expect((await (await accepted).json()).order_id).toBe(order.id)
  await expect(page.getByRole('button', { name: 'Mark picked up' })).toBeVisible()
  await go(page, 'Customer')
  const tracker = card(page, 'Live tracking')
  await expect(tracker.getByText('Fresh position', { exact: true })).toBeVisible()
  await expect(tracker.locator('[aria-current="step"]')).toContainText('Assigned')
  await expect(tracker.getByText(/\d+ (min|sec)$/)).toBeVisible()

  await go(page, 'Rider')
  await page.getByRole('button', { name: 'Mark picked up' }).click()
  await expect(page.getByRole('button', { name: 'Mark delivered' })).toBeVisible()
  await go(page, 'Customer')
  await expect(tracker.locator('[aria-current="step"]')).toContainText('Picked up')
  const marker = tracker.getByText(/^-?\d+\.\d{5}, -?\d+\.\d{5}$/)
  const initialPoint = await marker.textContent()
  await expect(marker).not.toHaveText(initialPoint!, { timeout: 9_000 })
  let supportCalls = 0
  page.on('request', (request) => {
    if (new URL(request.url()).pathname === '/api/support/ask') supportCalls++
  })
  const support = await askSupport(page)
  const supportPanel = card(page, 'Order support')
  const evidence = supportPanel.locator('time')
  await expect(supportPanel).toContainText('FALLBACK')
  await expect(supportPanel).toContainText(support.answer)
  await expect(supportPanel).toContainText('Delay reason')
  await expect(evidence).toHaveAttribute('datetime', support.evidence_at)
  const originalEvidence = await supportPanel.locator('dl').innerText()
  await capture(page, 'customer-live.png')

  await go(page, 'Rider')
  await page.getByRole('button', { name: 'Mark delivered' }).click()
  await expect(card(page, 'Assigned orders')).toContainText('Delivered')
  await go(page, 'Customer')
  await expect(tracker.locator('[aria-current="step"]')).toContainText('Delivered')
  await expect(tracker.getByText('Stream closed')).toBeVisible()
  await expect(supportPanel).toContainText('Historical response.')
  await expect(supportPanel).toContainText('Ask again for current information.')
  await expect(supportPanel).toContainText(support.answer)
  await expect(evidence).toHaveAttribute('datetime', support.evidence_at)
  await expect(supportPanel.locator('dl')).toHaveText(originalEvidence, { useInnerText: true })
  expect(supportCalls).toBe(1)
  await capture(page, 'customer-delivered.png')
  const currentSupport = await askSupport(page)
  expect(currentSupport.order_status).toBe('DELIVERED')
  await expect(supportPanel).toContainText(currentSupport.answer)
  await expect(evidence).toHaveAttribute('datetime', currentSupport.evidence_at)
  await expect(supportPanel.getByText('Historical response.')).toHaveCount(0)
  expect(supportCalls).toBe(2)

  await go(page, 'Admin')
  await page.getByLabel('Admin bearer token').fill('invalid-session')
  await page.getByRole('button', { name: 'Attach admin token' }).click()
  await expect(page.getByRole('alert')).toContainText('unexpired admin token')
  const adminToken = process.env.PHASE10_ADMIN_TOKEN
  expect(Boolean(adminToken)).toBe(true)
  await page.getByLabel('Admin bearer token').fill(adminToken!)
  await page.getByRole('button', { name: 'Attach admin token' }).click()
  await expect(card(page, 'Order inspection')).toContainText(order.id)
  await expect(card(page, 'Order inspection')).toContainText('Delivered')
  await expect(card(page, 'Backend health').getByText('UP', { exact: true })).toHaveCount(2)
  await expect(card(page, 'Phase 9 qualification')).toContainText('Historical run')

  let backgroundRequests = 0
  page.on('request', (request) => {
    if (/\/api\/riders\/[^/]+\/(offers|location)$/.test(new URL(request.url()).pathname)) backgroundRequests++
  })
  await go(page, 'Rider')
  await page.getByRole('button', { name: 'End rider session' }).click()
  await expect(page.getByText('No recent ping')).toBeVisible()
  const stoppedAt = backgroundRequests
  await page.waitForTimeout(5250)
  expect(backgroundRequests).toBe(stoppedAt)
  expect(await page.evaluate(() => localStorage.length + sessionStorage.length)).toBe(0)
})

for (const switchTo of ['another order', 'another customer'] as const) {
  test('a delayed support reply is discarded after switching to ' + switchTo, async ({ page }) => {
    await page.goto('/')
    await provision(page)
    const firstId = await placeOrder(page)
    const panel = card(page, 'Order support')
    let secondId: string
    if (switchTo === 'another order') {
      await page.getByRole('button', { name: 'Start a new order' }).click()
      await page.getByRole('button', { name: /Longer delivery/ }).click()
      secondId = await placeOrder(page)
      await page.getByRole('button', { name: 'Track order ' + firstId.slice(0, 8).toUpperCase() }).click()
    }

    const delayed = await delayNextSupportReply(page)
    try {
      await page.getByRole('button', { name: 'Where is my order?' }).click()
      await page.getByRole('button', { name: 'Ask support' }).click()
      expect((await delayed.captured).order_id).toBe(firstId)
      if (switchTo === 'another customer') {
        await page.getByLabel('Active customer').selectOption({ label: 'Customer 02' })
        secondId = await placeOrder(page)
      } else {
        await page.getByRole('button', { name: 'Track order ' + secondId!.slice(0, 8).toUpperCase() }).click()
      }
      const second = await askSupport(page)
      expect(second.order_id).toBe(secondId!)
      await expect(panel.locator('time')).toHaveAttribute('datetime', second.evidence_at)
      delayed.release()
      await delayed.finished
      await expect(panel.locator('time')).toHaveAttribute('datetime', second.evidence_at)
    } finally {
      delayed.release()
    }
  })
}

test('a delayed reply is historical on arrival if its order has been cancelled', async ({ page }) => {
  await page.goto('/')
  await provision(page)
  await placeOrder(page)
  const delayed = await delayNextSupportReply(page)
  try {
    await page.getByRole('button', { name: 'Where is my order?' }).click()
    await page.getByRole('button', { name: 'Ask support' }).click()
    const original = await delayed.captured
    expect(original.order_status).toBe('PLACED')
    await page.getByText(/Test payment for #/).click()
    await page.getByRole('button', { name: 'Cancel order' }).click()
    await expect(card(page, 'Live tracking').getByText('Stream closed')).toBeVisible()
    delayed.release()
    const panel = card(page, 'Order support')
    await expect(panel).toContainText('Historical response.')
    await expect(panel).toContainText(original.answer)
    await expect(panel.locator('time')).toHaveAttribute('datetime', original.evidence_at)
  } finally {
    delayed.release()
  }
})

test('role switching enforces ownership and expiry clears the session UI', async ({ page }) => {
  await page.clock.install()
  await page.goto('/')
  const response = await provision(page)
  const { customers } = await response.json() as { customers: { id: string; token: string }[] }
  const expiry = JSON.parse(Buffer.from(customers[0].token.split('.')[1], 'base64url').toString('utf8')).exp * 1000 as number
  const posted = responseFor(page, /\/api\/orders$/, 'POST')
  await page.getByRole('button', { name: 'Place order', exact: true }).click()
  const placed = await posted
  expect(placed.status()).toBe(201)
  const order = await placed.json() as { id: string }
  await expect(page.getByText('Live stream')).toBeVisible()
  await page.getByLabel('Active customer').selectOption(customers[1].id)
  await expect(page.getByText('No orders yet')).toBeVisible()
  const otherCustomerStatus = await page.evaluate(async ({ id, bearer }) => {
    const response = await fetch('/api/orders/' + id, { headers: { Authorization: 'Bearer ' + bearer } })
    return response.status
  }, { id: order.id, bearer: customers[1].token })
  expect(otherCustomerStatus).toBe(403)
  await page.getByLabel('Active customer').selectOption(customers[0].id)
  await expect(page.getByText('Live stream')).toBeVisible()
  const now = await page.evaluate(() => Date.now())
  await page.clock.fastForward(Math.max(1, expiry - now + 1000))
  await expect(page.getByRole('alert')).toContainText('expired or was rejected')
  await expect(page.getByRole('button', { name: 'Place order', exact: true })).toBeDisabled()
  await expect(page.getByText('Live stream')).toHaveCount(0)
})

test('mobile workspace fits the viewport', async ({ page }) => {
  await page.setViewportSize({ width: 390, height: 844 })
  await page.goto('/')
  await expect(page.getByRole('heading', { name: 'Your orders' })).toBeVisible()
  const fits = await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)
  expect(fits).toBe(true)
  await capture(page, 'customer-mobile.png')
})

async function openAdmission(page: Page) {
  await page.goto('/')
  await page.getByRole('button', { name: 'Enter invitation' }).click()
}

async function sendInvitation(page: Page) {
  const code = process.env.TOMATO_DEMO_ADMISSION_CODE
  expect(Boolean(code)).toBe(true)
  const field = page.getByLabel('Invitation code')
  await expect(field).toBeVisible()
  try { await field.fill(code!) } catch { throw new Error('Could not enter the disposable invitation.') }
  const response = responseFor(page, /\/api\/demo\/sessions$/, 'POST')
  await page.getByRole('button', { name: 'Start demo session' }).click()
  return await response
}

async function scopedActors(page: Page) {
  const response = responseFor(page, /\/api\/demo\/actors$/, 'POST')
  await page.getByRole('button', { name: 'Create demo actors' }).click()
  const created = await response
  expect(created.status()).toBe(201)
  await expect(page.getByRole('heading', { name: 'Your orders' })).toBeVisible()
  return await created.json() as { customers: { id: string; token: string }[] }
}

async function scopedOrder(page: Page) {
  const response = responseFor(page, /\/api\/demo\/orders$/, 'POST')
  await page.getByRole('button', { name: 'Place order', exact: true }).click()
  const placed = await response
  expect(placed.status()).toBe(201)
  return (await placed.json()).id as string
}

test('scoped browser demo completes the paid lifecycle without operator commands', async ({ page }) => {
  await openAdmission(page)
  await capture(page, 'scoped-01-invitation.png')
  const admitted = await sendInvitation(page)
  expect(admitted.status()).toBe(201)
  const grant = await admitted.json() as { token: string; expires_at: string }
  await go(page, 'Admin')
  await expect(card(page, 'Restricted Admin session').locator('time')).toHaveAttribute('datetime', grant.expires_at)
  await expect(page.getByLabel('Admin bearer token')).toHaveCount(0)
  await page.getByRole('button', { name: 'Demo setup' }).first().click()
  const actors = await scopedActors(page)

  await go(page, 'Rider')
  await expect(page.getByText('Capacity 2')).toBeVisible()
  const located = responseFor(page, /\/api\/demo\/riders\/[^/]+\/location$/, 'POST')
  await page.getByRole('button', { name: 'Start simulated movement' }).click()
  expect((await located).status()).toBe(204)
  await go(page, 'Customer')
  const order = await scopedOrder(page)
  const replay = responseFor(page, /\/api\/demo\/orders$/, 'POST')
  await page.getByRole('button', { name: 'Retry same submission' }).click()
  const repeated = await replay
  expect(repeated.status()).toBe(200)
  expect((await repeated.json()).id).toBe(order)
  await expect(page.getByText('Live stream', { exact: true })).toBeVisible()
  await expect(page.getByRole('button', { name: 'Copy command' })).toHaveCount(0)

  await go(page, 'Restaurant')
  const unpaid = responseFor(page, /\/status$/, 'POST')
  await page.getByRole('button', { name: 'Accept paid order' }).click()
  expect((await unpaid).status()).toBe(409)
  await expect(page.getByRole('alert')).toContainText(/verified payment/i)
  await go(page, 'Admin')
  const payment = card(page, 'Simulated payments')
  await expect(payment).toContainText(order)
  await expect(payment).toContainText('Unpaid')
  const settled = responseFor(page, /\/payments\/simulate$/, 'POST')
  await payment.getByRole('button', { name: 'Simulate payment' }).click()
  expect((await settled).status()).toBe(200)
  await expect(payment.getByText('Payment verified', { exact: true })).toBeVisible()
  await expect(payment.getByRole('button', { name: 'Simulate payment' })).toHaveCount(0)
  await capture(page, 'scoped-02-payment-verified.png')
  const retryStatus = await page.evaluate(async ({ id, token }) => (await fetch('/api/demo/orders/' + id +
    '/payments/simulate', { method: 'POST', headers: { Authorization: 'Bearer ' + token } })).status,
  { id: order, token: grant.token })
  expect(retryStatus).toBe(200)

  await go(page, 'Restaurant')
  await page.getByRole('button', { name: 'Accept paid order' }).click()
  await page.getByRole('button', { name: 'Mark ready' }).click()
  await go(page, 'Rider')
  const assignment = responseFor(page, /\/api\/demo\/riders\/[^/]+\/offers\/[^/]+\/accept$/, 'POST')
  await page.getByRole('button', { name: 'Accept offer' }).click({ timeout: 15_000 })
  expect((await (await assignment).json()).order_id).toBe(order)
  await page.getByRole('button', { name: 'Mark picked up' }).click()
  await expect(page.getByRole('button', { name: 'Mark delivered' })).toBeVisible()

  await go(page, 'Customer')
  const tracker = card(page, 'Live tracking')
  await expect(tracker.locator('[aria-current="step"]')).toContainText('Picked up')
  await expect(tracker.getByText('Fresh position')).toBeVisible()
  await expect(tracker.getByText(/\d+ (min|sec)$/)).toBeVisible()
  const position = tracker.getByText(/^-?\d+\.\d{5}, -?\d+\.\d{5}$/)
  const initial = await position.textContent()
  await expect(position).not.toHaveText(initial!, { timeout: 10_000 })
  await page.getByLabel('Active customer').selectOption(actors.customers[1].id)
  await expect(page.getByText('No orders yet')).toBeVisible()
  await page.getByLabel('Active customer').selectOption(actors.customers[0].id)
  await expect(tracker.getByText('Live stream', { exact: true })).toBeVisible()
  await expect(tracker.locator('[aria-current="step"]')).toContainText('Picked up')
  const evidence = await askSupport(page)
  expect(evidence.response_mode).toBe('FALLBACK')
  expect(evidence.payment_verified).toBe(true)
  expect(evidence.evidence.rider_assigned).toBe(true)
  expect(evidence.order_status).toBe('PICKED_UP')
  const supportPanel = card(page, 'Order support')
  await expect(supportPanel.locator('time')).toHaveAttribute('datetime', evidence.evidence_at)
  await capture(page, 'scoped-03-live-tracking.png')

  await go(page, 'Rider')
  await page.getByRole('button', { name: 'Mark delivered' }).click()
  await expect(card(page, 'Assigned orders')).toContainText('Delivered')
  await go(page, 'Customer')
  await expect(tracker.getByText('Stream closed')).toBeVisible()
  await expect(tracker.locator('[aria-current="step"]')).toContainText('Delivered')
  await expect(supportPanel).toContainText('Historical response.')
  await expect(supportPanel).toContainText(evidence.answer)
  await expect(supportPanel.locator('time')).toHaveAttribute('datetime', evidence.evidence_at)
  await capture(page, 'scoped-04-delivered-history.png')
  expect((await askSupport(page)).order_status).toBe('DELIVERED')
  await expect(supportPanel.getByText('Historical response.')).toHaveCount(0)
  expect(await page.evaluate(() => localStorage.length + sessionStorage.length)).toBe(0)
})

test('the production assets exclude generated credentials and secret configuration', () => {
  const credentials = [process.env.PHASE10_ADMIN_TOKEN, process.env.TOMATO_AUTH_JWT_SECRET_BASE64,
    process.env.TOMATO_PAYMENT_WEBHOOK_SECRET, process.env.POSTGRES_PASSWORD, process.env.TOMATO_DEMO_ADMISSION_CODE,
    process.env.TOMATO_DEMO_JWT_SECRET_BASE64, process.env.TOMATO_DEMO_PAYMENT_SECRET]
  expect(credentials.every(Boolean)).toBe(true)
  const files = readdirSync('dist', { recursive: true }).map(String).filter((file) => /\.(html|js|css|map)$/.test(file))
  expect(files.some((file) => file.endsWith('.js'))).toBe(true)
  for (const file of files) {
    const content = readFileSync(join('dist', file), 'utf8')
    const hasCredentials = credentials.some((secret) => secret && content.includes(secret))
    const hasSigningConfig = /TOMATO_(PAYMENT_WEBHOOK_SECRET|AUTH_JWT_SECRET_BASE64|SUPPORT_AI_API_KEY|DEMO_ADMISSION_CODE|DEMO_JWT_SECRET_BASE64|DEMO_PAYMENT_SECRET)/.test(content)
    expect(hasCredentials || hasSigningConfig).toBe(false)
  }
})

test('Simulator tracks a real run across navigation and exports its audited report', async ({ page }) => {
  test.setTimeout(240_000)
  await openAdmission(page)
  expect((await sendInvitation(page)).status()).toBe(201)
  await go(page, 'Admin')
  await expect(page.getByText('Global AI is off.', { exact: false })).toBeVisible()
  const preference = responseFor(page, /\/api\/demo\/admin\/inference$/, 'POST')
  await page.getByLabel('Permit AI in this manual demo session').click()
  expect((await preference).status()).toBe(200)
  await expect(page.getByLabel('Permit AI in this manual demo session')).not.toBeChecked()
  await go(page, 'Simulator')
  await expect(page.getByLabel('Workload profile')).toHaveValue('SMOKE')
  await expect(page.getByLabel('Permit AI for up to 3 support samples')).toBeDisabled()
  await capture(page, 'simulator-01-profiles.png')
  await page.getByRole('button', { name: 'Start simulation' }).click()
  await expect(page.getByRole('progressbar', { name: 'Order completion' })).toBeVisible({ timeout: 25_000 })
  await go(page, 'Admin')
  await go(page, 'Simulator')
  await expect(page.getByRole('progressbar', { name: 'Order completion' })).toBeVisible()
  await expect(page.getByText('8 orders in 4s', { exact: false })).toBeVisible()
  const assigned = page.locator('dt').filter({ hasText: /^Assigned$/ }).locator('..').locator('dd')
  await expect(assigned).toHaveText(/[1-8]/, { timeout: 30_000 })
  await capture(page, 'simulator-02-live.png')
  await expect(page.getByRole('heading', { name: 'Independent audit' })).toBeVisible({ timeout: 190_000 })
  await expect(page.getByText('Completed', { exact: true })).toBeVisible()
  await expect(page.getByText('Verified', { exact: true })).toBeVisible({ timeout: 15_000 })
  await expect(page.getByRole('progressbar', { name: 'Order completion' })).toHaveAttribute('value', '8')
  const downloading = page.waitForEvent('download')
  await page.getByRole('button', { name: 'Export JSON report' }).click()
  const download = await downloading
  expect(download.suggestedFilename()).toMatch(/^tomato-simulation-.*\.json$/)
  const payload = JSON.parse(readFileSync((await download.path())!, 'utf-8'))
  expect(payload.report.counts.delivered).toBe(8)
  expect(payload.report.duplicateAssignments).toBe(0)
  expect(payload.report.historicalCapacityViolations).toBe(0)
  expect(payload.report.lastCheckpoint.fallbackResponses).toBe(3)
  await capture(page, 'simulator-03-audited.png')
  await page.setViewportSize({ width: 390, height: 860 })
  await expect.poll(() => page.evaluate(() => document.documentElement.scrollWidth)).toBeLessThanOrEqual(390)
  await capture(page, 'simulator-04-mobile.png')
})

test('Simulator confirms cancellation, retains the scoped partial report and verifies cleanup', async ({ page, browser }) => {
  await openAdmission(page)
  expect((await sendInvitation(page)).status()).toBe(201)
  await go(page, 'Simulator')
  await page.getByLabel('Workload profile').selectOption('SMOKE')
  await page.getByRole('button', { name: 'Start simulation' }).click()
  await expect(page.getByRole('progressbar', { name: 'Order completion' })).toBeVisible({ timeout: 25_000 })
  await page.getByRole('button', { name: 'Cancel simulation' }).click()
  await expect(page.getByText('Cancel this run and retain its partial report?')).toBeVisible()
  await page.getByRole('button', { name: 'Confirm cancellation' }).click()
  await expect(page.getByText('Cancelled', { exact: true })).toBeVisible({ timeout: 15_000 })
  await expect(page.getByText('Verified', { exact: true })).toBeVisible({ timeout: 15_000 })
  await expect(page.getByText('Partial report.', { exact: false })).toBeVisible()
  await expect(page.getByRole('button', { name: 'Export JSON report' })).toBeVisible()
  await capture(page, 'simulator-05-cancelled.png')

  const other = await browser.newPage()
  try {
    await openAdmission(other)
    expect((await sendInvitation(other)).status()).toBe(201)
    await go(other, 'Simulator')
    await expect(other.getByRole('button', { name: 'Start simulation' })).toBeEnabled()
    await expect(other.getByRole('heading', { name: 'Session reports' })).toHaveCount(0)
  } finally {
    await other.close()
  }
})

test('scoped sessions keep orders separate and enforce admission and expiry', async ({ page, browser }) => {
  await page.clock.install()
  await openAdmission(page)
  await page.getByLabel('Invitation code').fill('incorrect')
  const rejected = responseFor(page, /\/api\/demo\/sessions$/, 'POST')
  await page.getByRole('button', { name: 'Start demo session' }).click()
  expect((await rejected).status()).toBe(403)
  await expect(page.getByRole('alert')).toContainText('valid demo invitation')
  expect((await sendInvitation(page)).status()).toBe(201)
  await scopedActors(page)
  const first = await scopedOrder(page)

  const isolated = await browser.newContext()
  try {
    const other = await isolated.newPage()
    await openAdmission(other)
    expect((await sendInvitation(other)).status()).toBe(201)
    const { customers } = await scopedActors(other)
    const second = await scopedOrder(other)
    await go(other, 'Admin')
    await expect(card(other, 'Simulated payments')).toContainText(second)
    await expect(card(other, 'Simulated payments')).not.toContainText(first)
    const checks = await other.evaluate(async ({ id, token }) => Promise.all([
      fetch('/api/demo/orders/' + id + '/track', { headers: { Authorization: 'Bearer ' + token } }),
      fetch('/api/orders/' + id, { headers: { Authorization: 'Bearer ' + token } }),
      fetch('/api/demo/support/ask', { method: 'POST', headers: { Authorization: 'Bearer ' + token, 'Content-Type': 'application/json' },
        body: JSON.stringify({ order_id: id, question: 'Where is my order?' }) }),
    ]).then((responses) => responses.map((response) => response.status)), { id: first, token: customers[0].token })
    expect(checks).toEqual([404, 401, 404])

    await go(page, 'Admin')
    const iso = await card(page, 'Restricted Admin session').locator('time').getAttribute('datetime')
    const now = await page.evaluate(() => Date.now())
    await page.clock.fastForward(Math.max(1, Date.parse(iso!) - now + 1000))
    await expect(page.getByRole('alert')).toContainText('demo session expired')
    await expect(page.getByLabel('Invitation code')).toBeVisible()
    // The server clock did not move. Return this browser to real time before redeeming a fresh grant.
    await page.clock.setSystemTime(Date.now())
    await openAdmission(page)
    expect((await sendInvitation(page)).status()).toBe(201)
    await go(page, 'Admin')
    await expect(card(page, 'Simulated payments')).toContainText('No orders yet')
    await expect(card(page, 'Simulated payments')).not.toContainText(first)
    let status = 201
    for (let attempt = 0; attempt < 8 && status === 201; attempt++) {
      await openAdmission(other)
      status = (await sendInvitation(other)).status()
    }
    expect(status).toBe(429)
    await expect(other.getByRole('alert')).toContainText('session capacity is exhausted')
  } finally {
    await isolated.close()
  }
})
