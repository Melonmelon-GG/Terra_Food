// Disposable loopback preview only. Every API call is intercepted.
const { chromium } = require('playwright')
const assert = require('node:assert/strict')

const base = process.env.MWG_TEST_URL || 'http://127.0.0.1:18529'
assert(['127.0.0.1', 'localhost'].includes(new URL(base).hostname))

const pixel = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jBz0AAAAASUVORK5CYII=', 'base64')
const user = {
  id: 91001,
  username: 'mwg_tester',
  displayName: '体检样本甲',
  role: 'ADMIN',
  active: true,
  avatarUrl: '/uploads/avatar.png',
  pendingReviews: [],
  createdAt: '2026-10-16T00:00:00',
}
const region = { id: 1, province: '湖北', name: '武汉', centerLatitude: 30.5, centerLongitude: 114.3 }
const makeFood = (id, name) => ({
  id,
  name,
  region,
  latitude: 30.5,
  longitude: 114.3,
  summary: '固定样本',
  story: '样本掌故',
  ingredients: '米饭',
  imageUrl: '/uploads/food.png',
  heat: 10,
  reviewStatus: 'APPROVED',
  contentVersion: 1,
  createdBy: user.username,
  creator: user,
  createdAt: '2026-10-16T00:00:00',
})
const foods = [makeFood(1, '热干面样本'), makeFood(2, '豆皮样本'), makeFood(3, '糊汤粉样本')]

async function createPage(browser, customHandler) {
  const context = await browser.newContext({ locale: 'zh-CN', viewport: { width: 1366, height: 844 } })
  const page = await context.newPage()
  page.setDefaultTimeout(12000)
  const errors = []
  page.on('pageerror', (error) => errors.push(error.message))
  await page.route('**/*', async (route) => {
    const req = route.request()
    const u = new URL(req.url())
    const p = u.pathname
    if (customHandler && await customHandler(route, req, u)) return
    if (p.startsWith('/api/')) {
      let json = []
      if (p === '/api/auth/me') json = user
      else if (p === '/api/auth/csrf') json = { token: 'fixture', headerName: 'X-CSRF-TOKEN' }
      else if (p === '/api/achievements/notifications') json = []
      else if (p === '/api/regions') json = [region]
      else if (p === '/api/foods/catalog' || p === '/api/foods/mine/page') json = { items: foods, total: foods.length, page: 1, pageSize: 30 }
      else if (p === '/api/foods/map-clusters') json = { items: [], total: foods.length, dataVersion: 1, zoom: 4 }
      else if (p === '/api/foods/1') json = foods[0]
      else if (/\/visits$/.test(p)) json = { heat: 10 }
      else if (/\/like\/status$/.test(p)) json = { likedByMe: false, likeCount: 2 }
      else if (/\/favorites\/\d+\/status$/.test(p)) json = { favorited: false }
      else if (/\/wishlist\/foods\/\d+\/status$/.test(p)) json = { listed: false }
      else if (/\/comments\/page$/.test(p)) json = {
        items: [{ id: 11, foodId: 1, author: user, content: '样本评论', createdAt: '2026-10-16T00:00:00' }],
        total: 1,
        page: 1,
        pageSize: 20,
      }
      else if (p === '/api/profile/favorites/page') json = { items: [foods[0]], total: 1, page: 1, pageSize: 20 }
      else if (p === '/api/profile/wishlist/page') json = {
        items: [{
          id: 5,
          content: '热干面',
          createdAt: '2026-10-16T00:00:00',
          matches: [{ food: foods[0], matchedFields: ['name'] }],
        }],
        total: 1,
        page: 1,
        pageSize: 20,
      }
      else if (p === '/api/achievements/me') json = [{ id: 7, name: '楚味初印', description: '样本', imageUrl: '/uploads/seal.png', selected: true }]
      else if (p === '/api/etchings/me') json = []
      else if (p === '/api/profile/check-ins' || p === '/api/profile/footprints') json = p.endsWith('check-ins') ? { items: [], total: 0, page: 1, pageSize: 20 } : []
      else if (p === '/api/users/91001') json = { ...user, foods: [foods[0]], selectedAchievement: null, selectedEtching: null }
      else if (p === '/api/admin/foods') json = { items: [{ ...foods[0], reviewStatus: 'PENDING' }], total: 1, page: 1, pageSize: 10, pendingTotal: 1, totalHeat: 10 }
      else if (p === '/api/admin/users') json = { items: [user], total: 1, page: 1, pageSize: 10 }
      else if (p === '/api/admin/food-tags') json = { items: [{ id: 1, name: '麻辣', type: 'TASTE', status: 'PENDING', version: 1, createdAt: '2026-10-16T00:00:00' }], total: 1, page: 1, pageSize: 50 }
      else if (p === '/api/food-tags') json = []
      else if (p === '/api/foods/1/tags') json = []
      else if (p === '/api/auth/captcha') json = { captchaId: 'cap-1', question: '1 + 1 = ?' }
      return route.fulfill({ json }).catch(() => {})
    }
    if (p.startsWith('/uploads/')) return route.fulfill({ contentType: 'image/png', body: pixel }).catch(() => {})
    if (p === '/audio/music-manifest.json') return route.fulfill({ json: [{ name: '固定曲目', artist: '样本乐师', src: '/audio/fixture.mp3' }] }).catch(() => {})
    if (u.origin !== new URL(base).origin) return route.fulfill({ contentType: 'image/png', body: pixel }).catch(() => {})
    return route.continue()
  })
  return { context, page, errors }
}

const results = []
async function run(name, fn) {
  await fn()
  results.push(name)
  console.log('PASS', name)
}

;(async () => {
  const browser = await chromium.launch({
    headless: true,
    ...(process.env.MWG_TEST_EXECUTABLE ? { executablePath: process.env.MWG_TEST_EXECUTABLE } : {}),
  })
  try {
    await run('agent-ime-safe-submit-and-aria', async () => {
      const chatBodies = []
      let failChat = false
      const { context, page, errors } = await createPage(browser, async (route, req, u) => {
        if (u.pathname === '/api/agent/chat' && req.method() === 'POST') {
          chatBodies.push(req.postDataJSON())
          if (failChat) {
            await route.fulfill({ status: 500, json: { message: 'boom' } })
          } else {
            await route.fulfill({ json: { reply: '已收到', recommendations: [foods[0]] } })
          }
          return true
        }
        return false
      })
      try {
        await page.goto(base + '/foods/1')
        await page.locator('.agent-orb').waitFor()
        assert.equal(await page.locator('#primary-navigation').getAttribute('aria-label'), '主导航')
        await page.locator('.agent-orb').click()
        const textarea = page.locator('.agent-panel textarea')
        await textarea.waitFor()
        await textarea.fill('武汉热干面')

        // 1. isComposing: true must NOT submit
        await textarea.dispatchEvent('keydown', { key: 'Enter', code: 'Enter', isComposing: true, keyCode: 13, cancelable: true })
        await page.waitForTimeout(80)
        assert.equal(chatBodies.length, 0, 'isComposing Enter must not submit')

        // 2. Safari WebKit 165004 (keyCode === 229, isComposing === false) must NOT submit
        await textarea.evaluate((el) => {
          const ev = new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', bubbles: true, cancelable: true })
          Object.defineProperty(ev, 'isComposing', { value: false })
          Object.defineProperty(ev, 'keyCode', { value: 229 })
          el.dispatchEvent(ev)
        })
        await page.waitForTimeout(80)
        assert.equal(chatBodies.length, 0, 'keyCode 229 Enter must not submit')

        // 3. Shift+Enter must NOT submit
        await textarea.dispatchEvent('keydown', { key: 'Enter', code: 'Enter', shiftKey: true, keyCode: 13, cancelable: true })
        await page.waitForTimeout(80)
        assert.equal(chatBodies.length, 0, 'Shift+Enter must not submit')

        // 4. Normal Enter MUST submit once
        await textarea.dispatchEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, cancelable: true })
        await page.locator('.agent-recommendations').waitFor()
        assert.equal(chatBodies.length, 1, 'plain Enter must submit once')
        assert.equal(chatBodies[0].message, '武汉热干面')
        assert.equal(await page.locator('.agent-recommendations').getAttribute('aria-label'), '推荐菜品')

        // 5. Agent error uses role="alert"
        failChat = true
        await textarea.fill('触发错误')
        await textarea.dispatchEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, cancelable: true })
        await page.locator('.agent-error[role="alert"]').waitFor()
        assert.deepEqual(errors, [])
      } finally { await context.close() }
    })

    await run('dynamic-document-title-and-locale-switch', async () => {
      const { context, page, errors } = await createPage(browser)
      try {
        await page.goto(base + '/')
        await page.locator('.explorer-card').first().waitFor()
        assert.equal(await page.title(), '珍馐图鉴 | 大炎珍馐志')

        await page.locator('.language-switch').click()
        await page.waitForFunction(() => document.title === 'Food Atlas | Flavors of Dayan')

        await page.locator('.language-switch').click()
        await page.waitForFunction(() => document.title === '珍馐图鉴 | 大炎珍馐志')

        await page.goto(base + '/foods/1')
        await page.locator('.archive-dossier h1').waitFor()
        await page.waitForFunction(() => document.title === '热干面样本 | 大炎珍馐志')

        await page.goto(base + '/users/91001')
        await page.locator('.user-hero h1').waitFor()
        await page.waitForFunction(() => document.title === '体检样本甲 | 大炎珍馐志')

        await page.goto(base + '/about')
        await page.waitForFunction(() => document.title === '关于 | 大炎珍馐志')

        await page.goto(base + '/profile')
        await page.waitForFunction(() => document.title === '个人主页 | 大炎珍馐志')

        await page.goto(base + '/admin')
        await page.waitForFunction(() => document.title === '管理后台 | 大炎珍馐志')

        await page.goto(base + '/login')
        await page.waitForFunction(() => document.title === '登录珍馐志 | 大炎珍馐志')

        await page.goto(base + '/no-such-route')
        await page.waitForFunction(() => document.title === '这份档案暂未找到 | 大炎珍馐志')
        assert.deepEqual(errors, [])
      } finally { await context.close() }
    })

    await run('modal-escape-focus-and-nested-drawer', async () => {
      let releaseUpload
      const uploadHeld = new Promise((resolve) => { releaseUpload = resolve })
      const { context, page, errors } = await createPage(browser, async (route, req, u) => {
        if (u.pathname === '/api/foods' && req.method() === 'POST') {
          await uploadHeld
          await route.fulfill({ json: { ...foods[0], id: 99, reviewStatus: 'PENDING' } })
          return true
        }
        return false
      })
      try {
        // FoodUploadModal focus + Escape + saving guard
        await page.goto(base + '/')
        await page.locator('.explorer-card').first().waitFor()
        await page.locator('.home-action-trigger').click()
        await page.getByRole('button', { name: '＋ 收录珍馐', exact: true }).click()
        const uploadDialog = page.locator('.upload-modal[role="dialog"][aria-modal="true"]')
        await uploadDialog.waitFor()
        assert.equal(await uploadDialog.locator('.icon-button').getAttribute('aria-label'), '关闭')
        assert.equal(await uploadDialog.locator('.icon-button').getAttribute('type'), 'button')
        assert.equal(await uploadDialog.locator('input[placeholder*="省份"]').getAttribute('aria-label'), '省份（如：四川省）')
        assert.equal(await uploadDialog.locator('input[placeholder*="城市"]').getAttribute('aria-label'), '城市（如：成都市，可手动填写）')
        await page.waitForFunction(() => !!document.activeElement?.closest('.upload-modal'))

        // Plain Escape closes and restores focus to dock trigger (not aria-hidden item)
        await page.keyboard.press('Escape')
        await uploadDialog.waitFor({ state: 'detached' })
        const restoredClass = await page.evaluate(() => document.activeElement?.className || '')
        assert.equal(restoredClass, 'home-action-trigger')

        // While saving, Escape must NOT close FoodUploadModal
        await page.locator('.home-action-trigger').click()
        await page.getByRole('button', { name: '＋ 收录珍馐', exact: true }).click()
        await uploadDialog.waitFor()
        await uploadDialog.locator('input[type=number]').nth(0).fill('30.5')
        await uploadDialog.locator('input[type=number]').nth(1).fill('114.3')
        await uploadDialog.locator('input[maxlength="100"]').first().fill('防误关样本')
        await uploadDialog.locator('textarea[maxlength="1000"]').first().fill('简介')
        await uploadDialog.locator('input[required][maxlength="500"]').fill('食材')
        await uploadDialog.locator('textarea[required]').last().fill('掌故')
        const outgoing = page.waitForRequest((r) => new URL(r.url()).pathname === '/api/foods' && r.method() === 'POST')
        await uploadDialog.locator('button.primary-button').click()
        await outgoing
        await page.keyboard.press('Escape')
        await page.waitForTimeout(100)
        assert.equal(await uploadDialog.count(), 1, 'Escape must not close upload modal while saving')
        page.once('dialog', (d) => d.accept())
        releaseUpload()
        await uploadDialog.waitFor({ state: 'detached' })

        // FoodEditModal + nested RegionDrawer: 1st Escape closes drawer only, 2nd closes edit modal & restores focus
        await page.goto(base + '/profile')
        const editBtn = page.locator('.profile-food-card').first().getByRole('button', { name: '编辑', exact: true })
        await editBtn.waitFor()
        await editBtn.focus()
        await editBtn.click()
        const editDialog = page.locator('.profile-edit-modal[role="dialog"][aria-modal="true"]')
        await editDialog.waitFor()
        await editDialog.locator('.region-select-trigger').click()
        const drawer = page.locator('.region-drawer[role="dialog"][aria-modal="true"]')
        await drawer.waitFor()
        await page.keyboard.press('Escape')
        await drawer.waitFor({ state: 'detached' })
        assert.equal(await editDialog.count(), 1, 'first Escape must close only nested RegionDrawer')
        await page.keyboard.press('Escape')
        await editDialog.waitFor({ state: 'detached' })
        assert.equal(await page.evaluate(() => document.activeElement?.textContent?.trim()), '编辑')

        // EtchingStudio focus + Escape + restore
        await page.locator('.archive-tabs button').filter({ hasText: '蚀刻章' }).click()
        const createBtn = page.locator('.etching-create-button')
        await createBtn.waitFor()
        await createBtn.focus()
        await createBtn.click()
        const studio = page.locator('.etching-studio[role="dialog"][aria-modal="true"]')
        await studio.waitFor()
        assert.equal(await studio.locator('header button').getAttribute('aria-label'), '关闭')
        await page.waitForFunction(() => !!document.activeElement?.closest('.etching-studio'))
        await page.keyboard.press('Escape')
        await studio.waitFor({ state: 'detached' })
        assert.equal(await page.evaluate(() => document.activeElement?.className), 'etching-create-button')
        assert.deepEqual(errors, [])
      } finally { await context.close() }
    })

    await run('attributes-semantics-and-color-scheme-meta', async () => {
      const { context, page, errors } = await createPage(browser)
      try {
        // Home cards fetchpriority + search enterkeyhint + theme meta sync
        await page.goto(base + '/')
        await page.locator('.explorer-card').nth(2).waitFor()
        assert.equal(await page.locator('.explorer-card img').nth(0).getAttribute('fetchpriority'), 'high')
        assert.equal(await page.locator('.explorer-card img').nth(1).getAttribute('fetchpriority'), 'high')
        assert.equal(await page.locator('.explorer-card img').nth(2).getAttribute('fetchpriority'), null)
        assert.equal(await page.locator('.header-food-search input').getAttribute('enterkeyhint'), 'search')
        assert.equal(await page.locator('.header-food-search button[type="submit"]').count(), 1)

        const meta = () => page.locator('meta[name="color-scheme"]').getAttribute('content')
        assert.equal(await meta(), 'light dark')
        await page.locator('.theme-toggle select').selectOption('dark')
        assert.equal(await meta(), 'dark')
        await page.locator('.theme-toggle select').selectOption('light')
        assert.equal(await meta(), 'light')
        await page.locator('.theme-toggle select').selectOption('system')
        assert.equal(await meta(), 'light dark')

        // BackgroundMusic ARIA + button types
        await page.locator('.home-action-trigger').click()
        await page.getByRole('button', { name: '音乐', exact: true }).click()
        await page.locator('#MusicControl .control-bar').waitFor()
        assert.equal(await page.locator('#MusicControl .playlist-btn').getAttribute('aria-expanded'), 'false')
        await page.locator('#MusicControl .playlist-btn').click()
        assert.equal(await page.locator('#MusicControl .playlist-btn').getAttribute('aria-expanded'), 'true')
        const muteBtn = page.locator('#MusicControl button[aria-label="静音"]')
        assert.equal(await muteBtn.getAttribute('aria-pressed'), 'false')
        await muteBtn.click()
        assert.equal(await muteBtn.getAttribute('aria-pressed'), 'true')
        assert.equal(await page.locator('#MusicControl button:not([type])').count(), 0)

        // FoodDetailView LandmarkBackdrop, lazy avatars, aria-pressed
        await page.goto(base + '/foods/1')
        await page.locator('.archive-landmark').waitFor()
        assert.equal(await page.locator('.archive-landmark').getAttribute('decoding'), 'async')
        assert.equal(await page.locator('.archive-landmark').getAttribute('fetchpriority'), 'low')
        assert.equal(await page.locator('.comment-avatar img').first().getAttribute('loading'), 'lazy')
        assert.equal(await page.locator('.comment-avatar img').first().getAttribute('decoding'), 'async')
        assert.equal(await page.locator('.like-button').getAttribute('aria-pressed'), 'false')
        assert.equal(await page.locator('.collection-button').nth(0).getAttribute('aria-pressed'), 'false')
        assert.equal(await page.locator('.collection-button').nth(1).getAttribute('aria-pressed'), 'false')
        assert.equal(await page.locator('.comment-form-actions button[type="submit"]').count(), 1)

        // ProfileView lazy images
        await page.goto(base + '/profile?tab=favorites')
        await page.locator('.favorite-cover img').first().waitFor()
        assert.equal(await page.locator('.favorite-cover img').first().getAttribute('loading'), 'lazy')
        assert.equal(await page.locator('.favorite-cover img').first().getAttribute('decoding'), 'async')
        await page.locator('.archive-tabs button').filter({ hasText: '想吃清单' }).click()
        await page.locator('.wishlist-matches img').first().waitFor()
        assert.equal(await page.locator('.wishlist-matches img').first().getAttribute('loading'), 'lazy')
        await page.locator('.archive-tabs button').filter({ hasText: '蚀刻章' }).click()
        await page.locator('.etching-picker img').first().waitFor()
        assert.equal(await page.locator('.etching-picker img').first().getAttribute('loading'), 'lazy')

        // AdminView scope="col" on all 3 tables + decoding="async" on review thumbnails
        await page.goto(base + '/admin')
        await page.locator('.admin-table-wrap thead th').first().waitFor()
        assert.equal(await page.locator('.admin-table-wrap thead th:not([scope="col"])').count(), 0)
        await page.locator('.admin-tab').nth(1).click()
        await page.locator('.archive-review-queue img').first().waitFor()
        assert.equal(await page.locator('.archive-review-queue img').first().getAttribute('decoding'), 'async')
        await page.locator('.admin-tab').nth(2).click()
        await page.locator('.admin-table-wrap thead th').first().waitFor()
        assert.equal(await page.locator('.admin-table-wrap thead th:not([scope="col"])').count(), 0)
        await page.locator('.admin-tab').nth(3).click()
        await page.locator('.admin-table-wrap thead th').first().waitFor()
        assert.equal(await page.locator('.admin-table-wrap thead th:not([scope="col"])').count(), 0)

        // AuthView /register autocomplete & input hints (logout me first)
        assert.deepEqual(errors, [])
      } finally { await context.close() }
    })

    await run('auth-register-autofill-and-hints', async () => {
      const { context, page, errors } = await createPage(browser, async (route, _req, u) => {
        if (u.pathname === '/api/auth/me') {
          await route.fulfill({ status: 401, json: { message: 'anon' } })
          return true
        }
        return false
      })
      try {
        await page.goto(base + '/register')
        await page.locator('.register-compact-form').waitFor()
        const otp = page.locator('input[autocomplete="one-time-code"]')
        assert.equal(await otp.count(), 1)
        assert.equal(await otp.getAttribute('autocorrect'), 'off')
        assert.equal(await otp.getAttribute('autocapitalize'), 'none')
        assert.equal(await otp.getAttribute('spellcheck'), 'false')
        assert.equal(await page.locator('.register-compact-form button[type="submit"]').count(), 1)
        await page.goto(base + '/login')
        await page.locator('.login-form input[autocomplete="username"]').waitFor()
        assert.equal(await page.locator('.login-form input[autocomplete="username"]').getAttribute('autocorrect'), 'off')
        assert.equal(await page.locator('.login-form input[autocomplete="current-password"]').getAttribute('enterkeyhint'), 'done')
        assert.equal(await page.locator('.login-form button[type="submit"]').count(), 1)
        assert.deepEqual(errors, [])
      } finally { await context.close() }
    })

    console.log(JSON.stringify({ passed: results.length, cases: results }))
  } finally {
    await browser.close()
  }
})().catch((error) => {
  console.error(error)
  process.exitCode = 1
})
