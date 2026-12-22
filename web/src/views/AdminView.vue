<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref } from 'vue'
import '../archive.css'
import { useI18n } from 'vue-i18n'
import { apiErrorMessage } from '../apiError'

import {
  deleteFood,
  deleteUser,
  getAdminFoods,
  getRegions,
  getUsers,
  importFoodSpreadsheet,
  reviewUserItem,
  setUserActive,
  setUserRole,
  reviewFood,
  getAdminFoodTags,
  updateAdminFoodTag,
  mergeAdminFoodTag,
} from '../api'
import { useAuth } from '../auth'
import type {
  AuthUser,
  Food,
  FoodImportResult,
  FoodReviewStatus,
  PendingReview,
  Region,
  ReviewItemStatus,
  FoodTag,
} from '../types'

type AdminTab = 'foods' | 'reviews' | 'tags' | 'users'
type PageSize = 10 | 20 | 50

const PAGE_SIZE_OPTIONS = [10, 20, 50] as const

const { t } = useI18n()
const auth = useAuth()
const activeTab = ref<AdminTab>('foods')
const foods = ref<Food[]>([])
const regions = ref<Region[]>([])
const users = ref<AuthUser[]>([])
const foodTags = ref<FoodTag[]>([])
const foodTagsTotal = ref(0)
const foodTagsPage = ref(1)
let tagsSequence = 0
const foodTagsLoading = ref(false)
const tagStatus = ref('PENDING')
const foodsTotal = ref(0)
const pendingFoodTotal = ref(0)
const totalHeat = ref(0)
const usersTotal = ref(0)
const loading = ref(true)
const error = ref('')
const usersError = ref('')
const fileInput = ref<HTMLInputElement | null>(null)
const importing = ref(false)
const importError = ref('')
const importResult = ref<FoodImportResult | null>(null)

const foodsPage = ref(1)
const foodsPageSize = ref<PageSize>(10)
const usersPage = ref(1)
const usersPageSize = ref<PageSize>(10)
const usersLoading = ref(false)

const foodsPageTotal = computed(() => {
  return Math.max(1, Math.ceil(foodsTotal.value / foodsPageSize.value))
})

const viewingFood = ref<Food | null>(null)
const reviewingUser = ref<AuthUser | null>(null)

const usersPageTotal = computed(() => Math.max(1, Math.ceil(usersTotal.value / usersPageSize.value)))

const visibleFoods = computed(() => foods.value)
const selectedReviewId = ref<number>()
const reviewPanel = ref<HTMLElement>()
const selectedReview = computed(() => visibleFoods.value.find(food => food.id === selectedReviewId.value) || visibleFoods.value[0])
async function selectReview(id: number) {
  selectedReviewId.value = id
  await nextTick()
  reviewPanel.value?.focus()
}
const canPrevFoods = computed(() => foodsPage.value > 1)
const canNextFoods = computed(() => foodsPage.value < foodsPageTotal.value)
const canPrevUsers = computed(() => usersPage.value > 1)
const canNextUsers = computed(() => usersPage.value < usersPageTotal.value)
const usersPageStart = computed(() => users.value.length ? (usersPage.value - 1) * usersPageSize.value + 1 : 0)
const usersPageEnd = computed(() => Math.min(usersPage.value * usersPageSize.value, usersTotal.value))

const canManageRoles = computed(() => auth.currentUser.value?.role === 'ADMIN')

// 行级操作进行中的菜品/用户集合：防止重复提交与切换数据时的串扰。
const pendingFoodIds = ref<Set<number>>(new Set())
const pendingUserIds = ref<Set<number>>(new Set())

const foodsPageStart = computed(() => foods.value.length ? (foodsPage.value - 1) * foodsPageSize.value + 1 : 0)
const foodsPageEnd = computed(() => Math.min(foodsPage.value * foodsPageSize.value, foodsTotal.value))

function switchTab(tab: AdminTab) {
  selectedReviewId.value = undefined
  error.value = ''
  activeTab.value = tab
  // 每次进入用户标签都重新拉取，避免长时间停留在后台时显示挂载时的陈旧数据。
  if (tab === 'users') {
    void loadUsersPage(1, usersPageSize.value)
  } else if (tab === 'tags') {
    void loadFoodTags()
  } else {
    void loadFoodsPage(1, foodsPageSize.value)
  }
}

async function loadFoodTags(page = foodTagsPage.value) {
  const sequence = ++tagsSequence
  foodTagsLoading.value = true
  error.value = ''
  try {
    const result = await getAdminFoodTags({ status: tagStatus.value || undefined, page, pageSize: 50 })
    if (!active || sequence !== tagsSequence) return
    foodTagsPage.value = result.page
    foodTags.value = result.items
    foodTagsTotal.value = result.total
  } catch (cause) { if (active && sequence === tagsSequence) error.value = apiErrorMessage(cause, t('admin.tagLoadError')) }
  finally { if (active && sequence === tagsSequence) foodTagsLoading.value = false }
}

async function setTagStatus(tag: FoodTag, status: FoodTag['status']) {
  const reason = status === 'REJECTED' ? window.prompt(t('admin.tagRejectReason'))?.trim() : undefined
  if (status === 'REJECTED' && !reason) return
  try {
    await updateAdminFoodTag(tag.id, { type: tag.type, name: tag.name, status, reason, version: tag.version })
    if (active) await loadFoodTags()
  } catch (cause) { if (active) error.value = apiErrorMessage(cause, t('admin.tagUpdateError')) }
}

async function renameTag(tag: FoodTag) {
  const name = window.prompt(t('admin.tagRenamePrompt'), tag.name)?.trim()
  if (!name || name === tag.name) return
  try {
    await updateAdminFoodTag(tag.id, { type: tag.type, name, status: tag.status, version: tag.version })
    if (active) await loadFoodTags()
  } catch (cause) { if (active) error.value = apiErrorMessage(cause, t('admin.tagUpdateError')) }
}

async function mergeTag(tag: FoodTag) {
  const raw = window.prompt(t('admin.tagMergePrompt'))
  const targetId = Number(raw)
  if (!Number.isSafeInteger(targetId) || targetId <= 0) return
  try {
    await mergeAdminFoodTag(tag.id, targetId, tag.version)
    if (active) await loadFoodTags()
  } catch (cause) { if (active) error.value = apiErrorMessage(cause, t('admin.tagUpdateError')) }
}

function formatDateTime(value: string) {
  const parsed = new Date(value)
  if (Number.isNaN(parsed.getTime())) {
    return '-'
  }

  return parsed.toLocaleString()
}

function roleLabel(role: AuthUser['role']) {
  if (role === 'ADMIN') return t('admin.adminRole')
  if (role === 'SUB_ADMIN') return t('admin.subAdminRole')
  return t('admin.userRole')
}

function clampPageSize(size: number): PageSize {
  return size === 20 || size === 50 ? size : 10
}

let active = true
let metaSequence = 0
let foodsRequestSequence = 0

async function loadFoodsAndMeta() {
  const sequence = ++metaSequence
  const foodsSequence = ++foodsRequestSequence
  const usersSequence = ++usersRequestSequence
  loading.value = true
  error.value = ''

  try {
    const [loadedFoods, loadedRegions, loadedUsers] = await Promise.all([
      getAdminFoods(foodsPage.value, foodsPageSize.value),
      getRegions(),
      getUsers(usersPage.value, usersPageSize.value),
    ])
    if (!active || sequence !== metaSequence) return

    if (foodsSequence === foodsRequestSequence) applyFoodsPage(loadedFoods)
    regions.value = loadedRegions
    if (usersSequence === usersRequestSequence) {
      users.value = loadedUsers.items
      usersTotal.value = loadedUsers.total
      usersPage.value = loadedUsers.page
      usersPageSize.value = clampPageSize(loadedUsers.pageSize)
    }
  } catch (cause) {
    if (active && sequence === metaSequence) error.value = apiErrorMessage(cause, t('admin.loadError'))
  } finally {
    if (active && sequence === metaSequence && foodsSequence === foodsRequestSequence) loading.value = false
  }
}

function applyFoodsPage(response: Awaited<ReturnType<typeof getAdminFoods>>) {
  foods.value = response.items
  foodsTotal.value = response.total
  foodsPage.value = response.page
  foodsPageSize.value = clampPageSize(response.pageSize)
  totalHeat.value = response.totalHeat
  pendingFoodTotal.value = response.pendingTotal
}

async function loadFoodsPage(page = foodsPage.value, pageSize = foodsPageSize.value) {
  const requestSequence = ++foodsRequestSequence
  loading.value = true
  error.value = ''
  try {
    const status = activeTab.value === 'reviews' ? 'PENDING' : undefined
    const response = await getAdminFoods(page, pageSize, status)
    if (!active || requestSequence !== foodsRequestSequence) return
    applyFoodsPage(response)
  } catch (cause) {
    if (active && requestSequence === foodsRequestSequence) {
      error.value = apiErrorMessage(cause, t('admin.loadError'))
    }
  } finally {
    if (active && requestSequence === foodsRequestSequence) {
      loading.value = false
    }
  }
}

async function reviewSubmission(food: Food, status: Extract<FoodReviewStatus, 'APPROVED' | 'REJECTED'>) {
  if (pendingFoodIds.value.has(food.id)) return
  const action = status === 'APPROVED' ? t('admin.approve') : t('admin.reject')
  if (!window.confirm(t('admin.reviewConfirm', { action, name: food.name }))) {
    return
  }

  pendingFoodIds.value.add(food.id)
  try {
    await reviewFood(food.id, { status, expectedVersion: food.contentVersion })
    if (!active) return
    viewingFood.value = null
    selectedReviewId.value = undefined
    const nextPage = activeTab.value === 'reviews'
      ? Math.min(foodsPage.value, Math.max(1, Math.ceil(Math.max(0, foodsTotal.value - 1) / foodsPageSize.value)))
      : foodsPage.value
    await loadFoodsPage(nextPage, foodsPageSize.value)
  } catch (cause) {
    if (active) error.value = apiErrorMessage(cause, t('admin.reviewError'))
  } finally {
    pendingFoodIds.value.delete(food.id)
  }
}

function reviewStatusLabel(status: FoodReviewStatus) {
  if (status === 'PENDING') return t('admin.pending')
  if (status === 'APPROVED') return t('admin.approved')
  return t('admin.rejected')
}

let usersRequestSequence = 0

async function loadUsersPage(page = usersPage.value, pageSize = usersPageSize.value) {
  const requestSequence = ++usersRequestSequence
  usersLoading.value = true
  usersError.value = ''

  try {
    const response = await getUsers(page, pageSize)
    if (!active || requestSequence !== usersRequestSequence) return
    users.value = response.items
    usersTotal.value = response.total
    usersPage.value = response.page
    usersPageSize.value = clampPageSize(response.pageSize)
  } catch (cause) {
    if (active && requestSequence === usersRequestSequence) {
      usersError.value = apiErrorMessage(cause, t('admin.userLoadError'))
    }
  } finally {
    if (active && requestSequence === usersRequestSequence) {
      usersLoading.value = false
    }
  }
}

async function removeFood(food: Food) {
  if (pendingFoodIds.value.has(food.id)) return
  if (!window.confirm(t('admin.deleteConfirm', { name: food.name }))) {
    return
  }

  pendingFoodIds.value.add(food.id)
  try {
    await deleteFood(food.id)
    if (!active) return
    const nextFoodsTotal = Math.max(0, foodsTotal.value - 1)
    const maxPageAfterDelete = Math.max(1, Math.ceil(nextFoodsTotal / foodsPageSize.value))
    await loadFoodsPage(Math.min(foodsPage.value, maxPageAfterDelete), foodsPageSize.value)
  } catch (cause) {
    if (active) error.value = apiErrorMessage(cause, t('admin.deleteError'))
  } finally {
    pendingFoodIds.value.delete(food.id)
  }
}

async function toggleUserActive(user: AuthUser) {
  if (pendingUserIds.value.has(user.id)) return
  const targetState = !user.active
  const action = targetState ? t('admin.enable') : t('admin.disable')

  if (!window.confirm(t('admin.toggleUserConfirm', { action, name: user.displayName || user.username }))) {
    return
  }

  pendingUserIds.value.add(user.id)
  usersLoading.value = true
  usersError.value = ''

  try {
    await setUserActive(user.id, { active: targetState })
    if (active) await loadUsersPage(usersPage.value, usersPageSize.value)
  } catch (cause) {
    if (active) usersError.value = apiErrorMessage(cause, t('admin.userActionError'))
  } finally {
    pendingUserIds.value.delete(user.id)
    if (active) usersLoading.value = false
  }
}

async function toggleSubAdmin(user: AuthUser) {
  if (pendingUserIds.value.has(user.id)) return
  const role = user.role === 'SUB_ADMIN' ? 'USER' : 'SUB_ADMIN'
  const action = role === 'SUB_ADMIN' ? t('admin.promoteSubAdmin') : t('admin.revokeSubAdmin')
  if (!window.confirm(t('admin.roleChangeConfirm', { action, name: user.displayName || user.username }))) {
    return
  }

  pendingUserIds.value.add(user.id)
  usersLoading.value = true
  usersError.value = ''
  try {
    await setUserRole(user.id, { role })
    if (active) await loadUsersPage(usersPage.value, usersPageSize.value)
  } catch (cause) {
    if (active) usersError.value = apiErrorMessage(cause, t('admin.roleActionError'))
  } finally {
    pendingUserIds.value.delete(user.id)
    if (active) usersLoading.value = false
  }
}

async function reviewItemSubmission(item: PendingReview, status: Extract<ReviewItemStatus, 'APPROVED' | 'REJECTED'>) {
  const targetUser = reviewingUser.value
  if (!targetUser || pendingUserIds.value.has(targetUser.id)) return
  const action = status === 'APPROVED' ? t('admin.approve') : t('admin.reject')
  if (!window.confirm(t('admin.reviewItemConfirm', {
    action,
    field: t(`admin.reviewField_${item.field}`),
    name: targetUser.displayName || targetUser.username,
  }))) {
    return
  }

  pendingUserIds.value.add(targetUser.id)
  usersLoading.value = true
  usersError.value = ''
  try {
    await reviewUserItem(targetUser.id, { field: item.field, status, expectedVersion: item.version })
    if (!active) return
    reviewingUser.value = null
    await loadUsersPage(usersPage.value, usersPageSize.value)
  } catch (cause) {
    if (active) usersError.value = apiErrorMessage(cause, t('admin.signatureReviewError'))
  } finally {
    pendingUserIds.value.delete(targetUser.id)
    if (active) usersLoading.value = false
  }
}

async function removeUser(user: AuthUser) {
  if (pendingUserIds.value.has(user.id)) return
  if (!window.confirm(t('admin.deleteUserConfirm', { name: user.displayName || user.username }))) {
    return
  }

  pendingUserIds.value.add(user.id)
  usersLoading.value = true
  usersError.value = ''

  try {
    await deleteUser(user.id)
    if (!active) return

    const nextUsersTotal = Math.max(0, usersTotal.value - 1)
    const maxPageAfterDelete = Math.max(1, Math.ceil(nextUsersTotal / usersPageSize.value))
    const page = Math.min(usersPage.value, maxPageAfterDelete)
    await loadUsersPage(page, usersPageSize.value)
  } catch (cause) {
    if (active) usersError.value = apiErrorMessage(cause, t('admin.userActionError'))
  } finally {
    pendingUserIds.value.delete(user.id)
    if (active) usersLoading.value = false
  }
}

function chooseSpreadsheet() {
  fileInput.value?.click()
}

async function handleSpreadsheet(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  if (!file) {
    return
  }

  importing.value = true
  importError.value = ''
  importResult.value = null
  try {
    const result = await importFoodSpreadsheet(file)
    if (!active) return
    importResult.value = result
    await loadFoodsAndMeta()
  } catch (cause) {
    if (active) importError.value = apiErrorMessage(cause, t('admin.importError'))
  } finally {
    if (active) importing.value = false
    input.value = ''
  }
}

async function foodsPageSizeChanged() {
  foodsPage.value = 1
  await loadFoodsPage(1, foodsPageSize.value)
}

async function usersPageSizeChanged() {
  usersPage.value = 1
  await loadUsersPage(usersPage.value, usersPageSize.value)
}

async function previousFoodsPage() {
  if (canPrevFoods.value) {
    await loadFoodsPage(foodsPage.value - 1, foodsPageSize.value)
  }
}

async function nextFoodsPage() {
  if (canNextFoods.value) {
    await loadFoodsPage(foodsPage.value + 1, foodsPageSize.value)
  }
}

async function previousUsersPage() {
  if (!canPrevUsers.value) {
    return
  }

  await loadUsersPage(usersPage.value - 1, usersPageSize.value)
}

async function nextUsersPage() {
  if (!canNextUsers.value) {
    return
  }

  await loadUsersPage(usersPage.value + 1, usersPageSize.value)
}

onMounted(loadFoodsAndMeta)
onBeforeUnmount(() => {
  active = false
  ++metaSequence
  ++foodsRequestSequence
  ++usersRequestSequence
  ++tagsSequence
})
</script>

<template>
  <section class="admin-page archive-admin">
    <div class="admin-heading">
      <div>
        <small>{{ t('admin.eyebrow') }}</small>
        <h1>{{ t('archive.reviewDesk') }}</h1>
        <p>{{ t('admin.description') }}</p>
      </div>
      <RouterLink to="/" class="outline-action">{{ t('admin.backToSite') }}</RouterLink>
    </div>

    <div class="admin-stats">
      <article><span>{{ t('admin.foodCount') }}</span><strong>{{ foodsTotal }}</strong></article>
      <article><span>{{ t('admin.regionCount') }}</span><strong>{{ regions.length }}</strong></article>
      <article><span>{{ t('admin.userCount') }}</span><strong>{{ usersTotal }}</strong></article>
      <article><span>{{ t('admin.totalHeat') }}</span><strong>{{ totalHeat }}</strong></article>
    </div>

    <div class="admin-tabs">
      <button class="admin-tab" :class="{ active: activeTab === 'foods' }" type="button" @click="switchTab('foods')">
        {{ t('admin.tabFoods') }}
      </button>
      <button class="admin-tab" :class="{ active: activeTab === 'reviews' }" type="button" @click="switchTab('reviews')">
        {{ t('admin.tabReviews') }}（{{ pendingFoodTotal }}）
      </button>
      <button class="admin-tab" :class="{ active: activeTab === 'tags' }" type="button" @click="switchTab('tags')">
        {{ t('admin.tabTags') }}
      </button>
      <button class="admin-tab" :class="{ active: activeTab === 'users' }" type="button" @click="switchTab('users')">
        {{ t('admin.tabUsers') }}
      </button>
    </div>

    <section class="admin-table-card">
      <template v-if="activeTab === 'foods' || activeTab === 'reviews'">
        <div class="admin-table-title">
          <div>
            <h2>{{ activeTab === 'reviews' ? t('admin.reviewManagement') : t('admin.foodManagement') }}</h2>
            <span>{{ t('admin.recordCount', { count: foodsTotal }) }}</span>
          </div>
          <div v-if="activeTab === 'foods'" class="admin-import-actions">
            <span>{{ t('admin.importHint') }}</span>
            <input
              ref="fileInput"
              class="visually-hidden"
              type="file"
              accept=".xlsx,.xls"
              @change="handleSpreadsheet"
            />
            <button class="import-button" type="button" :disabled="importing" @click="chooseSpreadsheet">
              {{ importing ? t('admin.importing') : t('admin.importSpreadsheet') }}
            </button>
          </div>
        </div>

        <div v-if="importResult" class="import-result" role="status">
          <strong>{{ t('admin.importSuccess') }}</strong>
          <span>{{ t('admin.imported', { count: importResult.importedCount }) }}</span>
          <span>{{ t('admin.skipped', { count: importResult.skippedCount }) }}</span>
          <span>{{ t('admin.duplicates', { count: importResult.duplicateCount }) }}</span>
          <span>{{ t('admin.anonymous', { count: importResult.anonymousCount }) }}</span>
          <span v-if="importResult.invalidCount">{{ t('admin.invalid', { count: importResult.invalidCount }) }}</span>
          <span v-if="importResult.truncatedCount">{{ t('admin.truncated', { count: importResult.truncatedCount }) }}</span>
          <details v-if="importResult.issues.length">
            <summary>{{ t('admin.issueCount', { count: importResult.issues.length }) }}</summary>
            <ul>
              <li v-for="issue in importResult.issues" :key="`${issue.rowNumber}-${issue.reason}`">
                {{ t('admin.rowIssue', { row: issue.rowNumber, reason: issue.reason }) }}
              </li>
            </ul>
          </details>
        </div>

        <p v-if="importError" class="state error">{{ importError }}</p>

        <p v-if="loading" class="state">{{ t('admin.loading') }}</p>
        <p v-else-if="error" class="state error">{{ error }}</p>
        <template v-else>
          <p v-if="!visibleFoods.length" class="state">{{ t('admin.noFoods') }}</p>
          <div v-else-if="activeTab === 'reviews'" class="archive-review-workspace" :class="{ 'has-selection': selectedReviewId !== undefined }">
            <div class="archive-review-queue">
              <button v-for="dish in visibleFoods" :key="dish.id" type="button" :class="{ selected: selectedReview?.id === dish.id }"
                :aria-pressed="selectedReview?.id === dish.id" @click="selectReview(dish.id)">
                <img v-if="dish.imageUrl" :src="dish.imageUrl" alt="" loading="lazy" decoding="async">
                <span v-else class="archive-review-placeholder" aria-hidden="true">食</span>
                <span><strong>{{ dish.name }}</strong><small>{{ dish.region.province }} · {{ dish.region.name }}</small>
                  <small>{{ dish.createdBy || t('admin.anonymousName') }}</small></span>
                <em>{{ t('admin.pending') }}</em>
              </button>
            </div>
            <section v-if="selectedReview" ref="reviewPanel" class="archive-review-detail" tabindex="-1" :aria-label="t('admin.reviewManagement')">
              <button class="archive-back-queue" type="button" @click="selectedReviewId = undefined">← {{ t('archive.backQueue') }}</button>
              <small>{{ t('admin.reviewManagement') }}</small>
              <h2>{{ selectedReview.name }}</h2>
              <img v-if="selectedReview.imageUrl" class="archive-review-photo" :src="selectedReview.imageUrl" :alt="selectedReview.name" decoding="async">
              <dl>
                <div><dt>{{ t('admin.region') }}</dt><dd>{{ selectedReview.region.province }} · {{ selectedReview.region.name }}</dd></div>
                <div><dt>{{ t('admin.creator') }}</dt><dd>{{ selectedReview.creator?.displayName || selectedReview.createdBy }}</dd></div>
                <div v-if="selectedReview.address"><dt>{{ t('upload.address') }}</dt><dd>{{ selectedReview.address }}</dd></div>
                <div><dt>{{ t('detail.ingredients') }}</dt><dd>{{ selectedReview.ingredients }}</dd></div>
                <div><dt>{{ t('upload.summary') }}</dt><dd>{{ selectedReview.summary }}</dd></div>
                <div><dt>{{ t('detail.story') }}</dt><dd>{{ selectedReview.story }}</dd></div>
                <div v-if="selectedReview.remark"><dt>{{ t('detail.remark') }}</dt><dd>{{ selectedReview.remark }}</dd></div>
              </dl>
              <p class="archive-review-notice">{{ t('archive.reviewHint') }}</p>
              <div class="archive-review-actions">
                <button type="button" :disabled="pendingFoodIds.has(selectedReview.id)" @click="reviewSubmission(selectedReview, 'APPROVED')">{{ t('admin.approve') }}</button>
                <button type="button" :disabled="pendingFoodIds.has(selectedReview.id)" @click="reviewSubmission(selectedReview, 'REJECTED')">{{ t('admin.reject') }}</button>
              </div>
            </section>
          </div>
          <div v-else class="admin-table-wrap">
            <table>
              <thead>
                <tr>
                  <th scope="col">{{ t('admin.dish') }}</th>
                  <th scope="col">{{ t('admin.region') }}</th>
                  <th scope="col">{{ t('admin.creator') }}</th>
                  <th scope="col">{{ t('admin.heat') }}</th>
                  <th scope="col">{{ t('admin.reviewStatus') }}</th>
                  <th scope="col">{{ t('admin.createdAt') }}</th>
                  <th scope="col">{{ t('admin.actions') }}</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="food in visibleFoods" :key="food.id">
                  <td><strong>{{ food.name }}</strong><small>{{ food.summary }}</small></td>
                  <td>{{ food.region.province }} · {{ food.region.name }}</td>
                  <td>{{ food.createdBy || t('admin.anonymousName') }}</td>
                  <td>{{ food.heat }}</td>
                  <td><span class="admin-user-status" :class="{ inactive: food.reviewStatus !== 'APPROVED' }">{{ reviewStatusLabel(food.reviewStatus) }}</span></td>
                  <td>{{ new Date(food.createdAt).toLocaleDateString() }}</td>
                  <td>
                    <div class="admin-user-actions">
                      <button class="admin-user-action" type="button" @click="viewingFood = food">{{ t('admin.view') }}</button>
                      <template v-if="food.reviewStatus === 'PENDING'">
                        <button class="admin-user-action" type="button" :disabled="pendingFoodIds.has(food.id)" @click="reviewSubmission(food, 'APPROVED')">{{ t('admin.approve') }}</button>
                        <button class="danger-button" type="button" :disabled="pendingFoodIds.has(food.id)" @click="reviewSubmission(food, 'REJECTED')">{{ t('admin.reject') }}</button>
                      </template>
                      <button type="button" class="danger-button" :disabled="pendingFoodIds.has(food.id)" @click="removeFood(food)">{{ t('admin.delete') }}</button>
                    </div>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>

          <div class="admin-pagination">
            <label class="admin-page-size">
              <span>{{ t('admin.pageSize') }}</span>
              <select v-model.number="foodsPageSize" @change="foodsPageSizeChanged">
                <option v-for="size in PAGE_SIZE_OPTIONS" :key="size" :value="size">{{ size }}</option>
              </select>
            </label>

            <p>
              {{ t('admin.pageInfo', { start: foodsPageStart, end: foodsPageEnd, total: foodsTotal, page: foodsPage, totalPages: foodsPageTotal }) }}
            </p>

            <div class="admin-page-controls">
              <button type="button" class="admin-page-button" :disabled="!canPrevFoods" @click="previousFoodsPage">{{ t('admin.prevPage') }}</button>
              <span>{{ t('admin.pageSummary', { page: foodsPage, totalPages: foodsPageTotal }) }}</span>
              <button type="button" class="admin-page-button" :disabled="!canNextFoods" @click="nextFoodsPage">{{ t('admin.nextPage') }}</button>
            </div>
          </div>
        </template>
      </template>

      <template v-else-if="activeTab === 'tags'">
        <div class="admin-table-title">
          <div><h2>{{ t('admin.tagManagement') }}</h2><span>{{ t('admin.recordCount', { count: foodTagsTotal }) }}</span></div>
          <label>{{ t('admin.status') }}
            <select v-model="tagStatus" @change="loadFoodTags(1)"><option value="">{{ t('admin.all') }}</option><option value="PENDING">{{ t('admin.pending') }}</option><option value="APPROVED">{{ t('admin.approved') }}</option><option value="REJECTED">{{ t('admin.rejected') }}</option><option value="DISABLED">{{ t('admin.disabled') }}</option></select>
          </label>
        </div>
        <p v-if="foodTagsLoading" class="state">{{ t('admin.loading') }}</p>
        <p v-else-if="error" class="state error">{{ error }}</p>
        <div v-else class="admin-table-wrap"><table><thead><tr><th scope="col">ID</th><th scope="col">{{ t('admin.tagName') }}</th><th scope="col">{{ t('admin.tagType') }}</th><th scope="col">{{ t('admin.status') }}</th><th scope="col">{{ t('admin.createdAt') }}</th><th scope="col">{{ t('admin.actions') }}</th></tr></thead>
          <tbody><tr v-for="tag in foodTags" :key="tag.id"><td>{{ tag.id }}</td><td><strong>{{ tag.name }}</strong></td><td>{{ t(`home.tagType${tag.type}`) }}</td><td>{{ tag.status }}</td><td>{{ formatDateTime(tag.createdAt) }}</td><td><div class="admin-user-actions"><button v-if="tag.status === 'PENDING'" type="button" class="admin-user-action" @click="setTagStatus(tag, 'APPROVED')">{{ t('admin.approve') }}</button><button v-if="tag.status === 'PENDING'" type="button" class="danger-button" @click="setTagStatus(tag, 'REJECTED')">{{ t('admin.reject') }}</button><button type="button" class="admin-user-action" @click="renameTag(tag)">{{ t('admin.rename') }}</button><button v-if="tag.status !== 'MERGED'" type="button" class="admin-user-action" @click="mergeTag(tag)">{{ t('admin.merge') }}</button><button v-if="canManageRoles && tag.status !== 'DISABLED'" type="button" class="danger-button" @click="setTagStatus(tag, 'DISABLED')">{{ t('admin.disable') }}</button></div></td></tr></tbody>
        </table></div>
        <div class="admin-pagination"><button type="button" :disabled="foodTagsLoading || foodTagsPage <= 1" @click="loadFoodTags(foodTagsPage - 1)">{{ t('home.prevPage') }}</button><span>{{ foodTagsPage }} / {{ Math.max(1, Math.ceil(foodTagsTotal / 50)) }}</span><button type="button" :disabled="foodTagsLoading || foodTagsPage * 50 >= foodTagsTotal" @click="loadFoodTags(foodTagsPage + 1)">{{ t('home.nextPage') }}</button></div>
      </template>

      <template v-else>
        <div class="admin-table-title">
          <div>
            <h2>{{ t('admin.userManagement') }}</h2>
            <span>{{ t('admin.recordCount', { count: usersTotal }) }}</span>
          </div>
        </div>

        <p v-if="loading || usersLoading" class="state">{{ t('admin.loading') }}</p>
        <p v-else-if="error" class="state error">{{ error }}</p>
        <p v-else-if="usersError" class="state error">{{ usersError }}</p>
        <template v-else>
          <p v-if="!users.length" class="state">{{ t('admin.noUsers') }}</p>
          <div v-else class="admin-table-wrap">
            <table>
              <thead>
                <tr>
                  <th scope="col">{{ t('admin.userId') }}</th>
                  <th scope="col">{{ t('admin.username') }}</th>
                  <th scope="col">{{ t('admin.displayName') }}</th>
                  <th scope="col">{{ t('admin.email') }}</th>
                  <th scope="col">{{ t('admin.signature') }}</th>
                  <th scope="col">{{ t('admin.role') }}</th>
                  <th scope="col">{{ t('admin.status') }}</th>
                  <th scope="col">{{ t('admin.createdAt') }}</th>
                  <th scope="col">{{ t('admin.actions') }}</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="user in users" :key="user.id">
                  <td>{{ user.id }}</td>
                  <td>{{ user.username }}</td>
                  <td>
                    {{ user.pendingReviews?.find((item) => item.field === 'DISPLAY_NAME')?.pendingValue || user.displayName }}
                    <span
                      v-if="user.pendingReviews?.some((item) => item.field === 'DISPLAY_NAME')"
                      class="admin-pending-mark"
                    >{{ t('admin.signaturePendingMark') }}</span>
                  </td>
                  <td>{{ user.email || '—' }}</td>
                  <td>
                    <span v-if="user.pendingReviews?.some((item) => item.field === 'SIGNATURE')" class="admin-signature pending">
                      {{ user.pendingReviews.find((item) => item.field === 'SIGNATURE')?.pendingValue }}
                    </span>
                    <span v-else-if="user.signature">{{ user.signature }}</span>
                    <span v-else>—</span>
                  </td>
                  <td>{{ roleLabel(user.role) }}</td>
                  <td>
                    <span class="admin-user-status" :class="{ inactive: !user.active }">
                      {{ user.active ? t('admin.active') : t('admin.inactive') }}
                    </span>
                  </td>
                  <td>{{ formatDateTime(user.createdAt) }}</td>
                  <td>
                    <div class="admin-user-actions">
                      <button
                        v-if="user.pendingReviews?.length"
                        class="admin-user-action"
                        type="button"
                        :disabled="pendingUserIds.has(user.id)"
                        @click="reviewingUser = user"
                      >{{ t('admin.reviewPendingCount', { count: user.pendingReviews.length }) }}</button>
                      <button
                        v-if="canManageRoles && user.role !== 'ADMIN'"
                        class="admin-user-action"
                        type="button"
                        :disabled="pendingUserIds.has(user.id)"
                        @click="toggleSubAdmin(user)"
                      >
                        {{ user.role === 'SUB_ADMIN' ? t('admin.revokeSubAdmin') : t('admin.promoteSubAdmin') }}
                      </button>
                      <button class="admin-user-action" type="button" :disabled="pendingUserIds.has(user.id)" @click="toggleUserActive(user)">
                        {{ user.active ? t('admin.disable') : t('admin.enable') }}
                      </button>
                      <button class="danger-button" type="button" :disabled="pendingUserIds.has(user.id)" @click="removeUser(user)">{{ t('admin.delete') }}</button>
                    </div>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>

          <div class="admin-pagination">
            <label class="admin-page-size">
              <span>{{ t('admin.pageSize') }}</span>
              <select v-model.number="usersPageSize" @change="usersPageSizeChanged">
                <option v-for="size in PAGE_SIZE_OPTIONS" :key="size" :value="size">{{ size }}</option>
              </select>
            </label>

            <p>
              {{ t('admin.pageInfo', { start: usersPageStart, end: usersPageEnd, total: usersTotal, page: usersPage, totalPages: usersPageTotal }) }}
            </p>

            <div class="admin-page-controls">
              <button type="button" class="admin-page-button" :disabled="!canPrevUsers" @click="previousUsersPage">{{ t('admin.prevPage') }}</button>
              <span>{{ t('admin.pageSummary', { page: usersPage, totalPages: usersPageTotal }) }}</span>
              <button type="button" class="admin-page-button" :disabled="!canNextUsers" @click="nextUsersPage">{{ t('admin.nextPage') }}</button>
            </div>
          </div>
        </template>
      </template>
    </section>

    <div v-if="viewingFood" class="modal-mask" @click.self="viewingFood = null">
      <section class="admin-detail-modal" role="dialog" aria-modal="true" :aria-label="viewingFood.name">
        <div class="modal-title">
          <div>
            <small>{{ t('admin.reviewManagement') }}</small>
            <h2>{{ viewingFood.name }}</h2>
          </div>
          <button class="icon-button" type="button" :aria-label="t('audit.close')" @click="viewingFood = null">×</button>
        </div>

        <div
          v-if="viewingFood.imageUrl"
          class="admin-detail-photo"
          :style="{ backgroundImage: `url(${viewingFood.imageUrl})` }"
        ></div>

        <dl class="admin-detail-grid">
          <div>
            <dt>{{ t('admin.region') }}</dt>
            <dd>{{ viewingFood.region.province }} · {{ viewingFood.region.name }}</dd>
          </div>
          <div>
            <dt>{{ t('admin.creator') }}</dt>
            <dd>{{ viewingFood.creator.displayName || viewingFood.createdBy || t('admin.anonymousName') }}</dd>
          </div>
          <div>
            <dt>{{ t('upload.address') }}</dt>
            <dd>{{ viewingFood.address || '—' }}</dd>
          </div>
          <div>
            <dt>{{ t('upload.summary') }}</dt>
            <dd>{{ viewingFood.summary }}</dd>
          </div>
          <div>
            <dt>{{ t('upload.ingredients') }}</dt>
            <dd>{{ viewingFood.ingredients }}</dd>
          </div>
          <div>
            <dt>{{ t('upload.story') }}</dt>
            <dd>{{ viewingFood.story }}</dd>
          </div>
          <div>
            <dt>{{ t('upload.remark') }}</dt>
            <dd>{{ viewingFood.remark || '—' }}</dd>
          </div>
          <div>
            <dt>{{ t('admin.heat') }}</dt>
            <dd>{{ viewingFood.heat }}</dd>
          </div>
          <div>
            <dt>{{ t('admin.reviewStatus') }}</dt>
            <dd>{{ reviewStatusLabel(viewingFood.reviewStatus) }}</dd>
          </div>
          <div>
            <dt>{{ t('admin.createdAt') }}</dt>
            <dd>{{ formatDateTime(viewingFood.createdAt) }}</dd>
          </div>
          <div v-if="viewingFood.reviewedAt">
            <dt>{{ t('admin.reviewedAt') }}</dt>
            <dd>{{ viewingFood.reviewedBy || '—' }} · {{ formatDateTime(viewingFood.reviewedAt) }}</dd>
          </div>
        </dl>

        <div v-if="viewingFood.reviewStatus === 'PENDING'" class="modal-actions">
          <button
            class="admin-user-action"
            type="button"
            @click="reviewSubmission(viewingFood, 'APPROVED')"
          >{{ t('admin.approve') }}</button>
          <button class="danger-button" type="button" @click="reviewSubmission(viewingFood, 'REJECTED')">
            {{ t('admin.reject') }}
          </button>
        </div>
      </section>
    </div>

    <div v-if="reviewingUser" class="modal-mask" @click.self="reviewingUser = null">
      <section class="admin-detail-modal" role="dialog" aria-modal="true" :aria-label="t('admin.reviewItems', { name: reviewingUser.displayName || reviewingUser.username })">
        <div class="modal-title">
          <div>
            <small>{{ t('admin.eyebrow') }}</small>
            <h2>{{ t('admin.reviewItems', { name: reviewingUser.displayName || reviewingUser.username }) }}</h2>
          </div>
          <button class="icon-button" type="button" :aria-label="t('audit.close')" @click="reviewingUser = null">×</button>
        </div>

        <p v-if="!reviewingUser.pendingReviews?.length" class="admin-detail-empty">{{ t('admin.noPending') }}</p>
        <template v-else>
          <dl class="admin-detail-grid">
            <template v-for="item in reviewingUser.pendingReviews" :key="item.id">
              <div>
                <dt>{{ t('admin.reviewField_' + item.field) }}</dt>
                <dd>{{ item.currentValue || '—' }}</dd>
              </div>
              <div>
                <dt>{{ t('admin.reviewPendingLabel') }}</dt>
                <dd class="review-pending-value">{{ item.pendingValue }}</dd>
              </div>
              <div class="review-inline-actions">
                <button
                  class="admin-user-action"
                  type="button"
                  :disabled="pendingUserIds.has(reviewingUser.id)"
                  @click="reviewItemSubmission(item, 'APPROVED')"
                >{{ t('admin.approve') }}</button>
                <button
                  class="danger-button"
                  type="button"
                  :disabled="pendingUserIds.has(reviewingUser.id)"
                  @click="reviewItemSubmission(item, 'REJECTED')"
                >{{ t('admin.reject') }}</button>
              </div>
            </template>
          </dl>
        </template>
      </section>
    </div>
  </section>
</template>
