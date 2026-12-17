import fs from 'node:fs'
import path from 'node:path'
import { performance } from 'node:perf_hooks'

const baseUrl = (process.env.LOAD_BASE_URL || 'http://web').replace(/\/+$/, '')
const concurrencies = (process.env.LOAD_CONCURRENCIES || '10,30,60,100')
  .split(',')
  .map((s) => Number(s.trim()))
  .filter((n) => Number.isFinite(n) && n > 0)
const warmupSec = Number(process.env.LOAD_WARMUP_SEC || 3)
const durationSec = Number(process.env.LOAD_DURATION_SEC || 12)
const scenarios = (process.env.LOAD_SCENARIOS || 'public-read,auth-read,uploads-mixed,mixed-rw')
  .split(',')
  .map((s) => s.trim())
  .filter(Boolean)
const adminUser = process.env.LOAD_ADMIN_USER || 'perf_admin'
const adminPass = process.env.LOAD_ADMIN_PASS || ''
const adminRole = process.env.LOAD_ADMIN_ROLE || 'ADMIN'
const uploadPath = process.env.LOAD_UPLOAD_PATH || '/uploads/perf-sample.jpg'
const outputPath = process.env.LOAD_RESULT || '/results/load-baseline.json'
const timeoutMs = Number(process.env.LOAD_TIMEOUT_MS || 10_000)

function mergeCookies(jar, response) {
  const setCookies = typeof response.headers.getSetCookie === 'function'
    ? response.headers.getSetCookie()
    : (response.headers.get('set-cookie') ? [response.headers.get('set-cookie')] : [])
  for (const raw of setCookies) {
    const first = raw.split(';', 1)[0]
    const eq = first.indexOf('=')
    if (eq > 0) {
      jar.set(first.slice(0, eq).trim(), first.slice(eq + 1).trim())
    }
  }
}

function cookieHeader(jar) {
  return [...jar.entries()].map(([k, v]) => `${k}=${v}`).join('; ')
}

async function fetchJson(urlPath, options = {}, jar = null) {
  const headers = new Headers(options.headers || {})
  if (jar && jar.size > 0) headers.set('cookie', cookieHeader(jar))
  const response = await fetch(baseUrl + urlPath, {
    ...options,
    headers,
    signal: AbortSignal.timeout(timeoutMs),
  })
  if (jar) mergeCookies(jar, response)
  const text = await response.text()
  let data = null
  try { data = text ? JSON.parse(text) : null } catch { data = text }
  return { status: response.status, ok: response.ok, data }
}

async function discoverFoodIds() {
  const ids = []
  for (const page of [1, 2]) {
    const res = await fetchJson(`/api/foods/catalog?page=${page}&pageSize=20&compact=true`)
    if (!res.ok || !res.data?.items) {
      throw new Error(`Catalog probe failed on page ${page}: status=${res.status}`)
    }
    for (const item of res.data.items) {
      if (item?.id) ids.push(item.id)
    }
  }
  if (ids.length === 0) throw new Error('No approved foods found in catalog')
  return ids
}

async function establishSession() {
  if (!adminPass) {
    throw new Error('LOAD_ADMIN_PASS is required for authenticated scenarios')
  }
  const jar = new Map()
  const csrf1 = await fetchJson('/api/auth/csrf', {}, jar)
  if (!csrf1.ok || !csrf1.data?.token) {
    throw new Error(`Initial CSRF fetch failed: status=${csrf1.status}`)
  }
  const loginRes = await fetchJson('/api/auth/login', {
    method: 'POST',
    headers: {
      'content-type': 'application/json',
      [csrf1.data.headerName]: csrf1.data.token,
    },
    body: JSON.stringify({ username: adminUser, password: adminPass, role: adminRole }),
  }, jar)
  if (!loginRes.ok || !loginRes.data?.id) {
    throw new Error(`Login failed: status=${loginRes.status} body=${JSON.stringify(loginRes.data)}`)
  }
  const csrf2 = await fetchJson('/api/auth/csrf', {}, jar)
  if (!csrf2.ok || !csrf2.data?.token) {
    throw new Error(`Post-login CSRF fetch failed: status=${csrf2.status}`)
  }
  const me = await fetchJson('/api/auth/me', {}, jar)
  if (!me.ok) {
    throw new Error(`Auth session check /api/auth/me failed: status=${me.status}`)
  }
  return {
    cookie: cookieHeader(jar),
    csrfHeader: csrf2.data.headerName,
    csrfToken: csrf2.data.token,
    userId: String(loginRes.data.id),
  }
}

function buildPicker(scenario, foodIds, session) {
  let seq = 0
  const pickFoodId = (n) => foodIds[n % foodIds.length]
  const publicUrls = [
    () => '/api/foods/catalog?page=1&pageSize=20&compact=true',
    () => '/api/foods/catalog?page=1&pageSize=20&compact=true',
    () => '/api/foods/catalog?page=2&pageSize=20&compact=true',
    () => '/api/foods/map-clusters?minLatitude=18&maxLatitude=54&minLongitude=73&maxLongitude=136&zoom=4',
    () => '/api/foods/map-clusters?minLatitude=18&maxLatitude=54&minLongitude=73&maxLongitude=136&zoom=4',
    () => '/api/foods/map-clusters?minLatitude=24&maxLatitude=38&minLongitude=100&maxLongitude=122&zoom=6',
    () => '/api/foods/catalog?keyword=%E7%89%9B%E8%82%89&page=1&pageSize=20&compact=true',
    () => `/api/foods/${pickFoodId(seq)}?recordVisit=false`,
  ]

  if (scenario === 'public-read') {
    return () => {
      const idx = seq++
      return { path: publicUrls[idx % publicUrls.length](), init: {} }
    }
  }
  if (scenario === 'auth-read') {
    const authHeaders = { cookie: session.cookie }
    return () => {
      const idx = seq++
      const id = pickFoodId(idx)
      const slot = idx % 4
      if (slot === 0) return { path: '/api/auth/me', init: { headers: authHeaders } }
      if (slot === 1) return { path: `/api/foods/${id}/like/status`, init: { headers: authHeaders } }
      if (slot === 2) return { path: `/api/foods/${id}/comments/page?page=1&pageSize=20`, init: { headers: authHeaders } }
      return { path: '/api/foods/catalog?page=1&pageSize=20&compact=true', init: { headers: authHeaders } }
    }
  }
  if (scenario === 'uploads-mixed') {
    return () => {
      const idx = seq++
      if (idx % 5 < 2) return { path: uploadPath, init: {} }
      return { path: publicUrls[idx % publicUrls.length](), init: {} }
    }
  }
  if (scenario === 'mixed-rw') {
    const writeHeaders = {
      cookie: session.cookie,
      [session.csrfHeader]: session.csrfToken,
      'X-Expected-User-Id': session.userId,
    }
    return () => {
      const idx = seq++
      if (idx % 20 === 0) {
        const id = pickFoodId(idx)
        const unlike = Math.floor(idx / 20) % 2 === 1
        const pathUrl = unlike ? `/api/foods/${id}/like/unlike` : `/api/foods/${id}/like`
        return { path: pathUrl, init: { method: 'POST', headers: writeHeaders } }
      }
      return { path: publicUrls[idx % publicUrls.length](), init: {} }
    }
  }
  throw new Error(`Unknown scenario: ${scenario}`)
}

async function runPhase(concurrency, sec, pickRequest, collectStats) {
  const deadline = performance.now() + sec * 1000
  const samples = []
  const statuses = { ok2xx: 0, c409: 0, c429: 0, c5xx: 0, other: 0, netErr: 0 }
  const startedAt = performance.now()

  await Promise.all(Array.from({ length: concurrency }, async () => {
    while (performance.now() < deadline) {
      const req = pickRequest()
      const t0 = performance.now()
      try {
        const response = await fetch(baseUrl + req.path, {
          ...req.init,
          signal: AbortSignal.timeout(timeoutMs),
        })
        await response.arrayBuffer()
        if (collectStats) {
          samples.push(performance.now() - t0)
          if (response.status >= 200 && response.status < 300) statuses.ok2xx++
          else if (response.status === 409) statuses.c409++
          else if (response.status === 429) statuses.c429++
          else if (response.status >= 500) statuses.c5xx++
          else statuses.other++
        }
      } catch {
        if (collectStats) {
          samples.push(performance.now() - t0)
          statuses.netErr++
        }
      }
    }
  }))

  if (!collectStats) return null
  const elapsedSec = (performance.now() - startedAt) / 1000
  samples.sort((a, b) => a - b)
  const pct = (p) => samples.length === 0 ? 0 : Number(samples[Math.min(samples.length - 1, Math.ceil(samples.length * p) - 1)].toFixed(2))
  const total = samples.length
  const errors = total - statuses.ok2xx
  return {
    total,
    qps: Number((total / Math.max(elapsedSec, 0.001)).toFixed(2)),
    ...statuses,
    errPct: total === 0 ? 0 : Number(((errors / total) * 100).toFixed(2)),
    p50Ms: pct(0.5),
    p95Ms: pct(0.95),
    p99Ms: pct(0.99),
    maxMs: samples.length === 0 ? 0 : Number(samples.at(-1).toFixed(2)),
  }
}

async function main() {
  const foodIds = await discoverFoodIds()
  const needsAuth = scenarios.some((s) => s === 'auth-read' || s === 'mixed-rw')
  const session = needsAuth ? await establishSession() : null

  if (scenarios.includes('uploads-mixed')) {
    const probe = await fetch(baseUrl + uploadPath, { signal: AbortSignal.timeout(timeoutMs) })
    await probe.arrayBuffer()
    if (!probe.ok) throw new Error(`Upload sample probe failed (${uploadPath}): status=${probe.status}`)
  }

  const results = []
  for (const scenario of scenarios) {
    const pick = buildPicker(scenario, foodIds, session)
    for (const concurrency of concurrencies) {
      if (warmupSec > 0) {
        await runPhase(Math.min(concurrency, 10), warmupSec, pick, false)
      }
      const stats = await runPhase(concurrency, durationSec, pick, true)
      const row = { scenario, concurrency, ...stats }
      results.push(row)
      console.log(JSON.stringify(row))
    }
  }

  fs.mkdirSync(path.dirname(path.resolve(outputPath)), { recursive: true })
  fs.writeFileSync(outputPath, JSON.stringify({
    generatedAt: new Date().toISOString(),
    baseUrl,
    warmupSec,
    durationSec,
    foodPoolSize: foodIds.length,
    results,
  }, null, 2))
  console.table(results)
}

main().catch((err) => {
  console.error(err)
  process.exit(1)
})
