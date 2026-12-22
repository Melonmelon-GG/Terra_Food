<script setup lang="ts">
import axios from 'axios'
import { defineAsyncComponent, computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'

import { useI18n } from 'vue-i18n'
import { useRoute, useRouter } from 'vue-router'

import {
  addFavorite,
  addWishlistItem,
  createFoodComment,
  createFoodCheckin,
  getFood,
  recordFoodVisit,
  getFoodCommentsPage,
  getFavoriteStatus,
  getFoodLikeStatus,
  getWishlistStatus,
  likeFood,
  removeFavorite,
  unlikeFood,
} from '../api'
import { useAuth } from '../auth'
import { apiErrorMessage } from '../apiError'
import { createFoodContext } from '../foodContext'
import { setDynamicTitle } from '../pageTitle'
import type { Food, FoodComment, FoodLikeStatus } from '../types'
import LandmarkBackdrop from '../components/LandmarkBackdrop.vue'
import '../archive.css'

const FoodShareModal = defineAsyncComponent(() => import('../components/FoodShareModal.vue'))
const shareOpen = ref(false)
const compactMobile = ref(false)
let compactMediaQuery: MediaQueryList | undefined

function syncCompactMobile(event?: MediaQueryListEvent) {
  compactMobile.value = event?.matches ?? compactMediaQuery?.matches ?? false
}

const route = useRoute()
const router = useRouter()
const auth = useAuth()
const currentUser = auth.currentUser
const food = ref<Food>()
const comments = ref<FoodComment[]>([])
const commentsTotal = ref(0)
const commentsPage = ref(1)
const commentContent = ref('')
const checkinMode = ref(false)
function localDateInputValue(date = new Date()) {
  const year = date.getFullYear()
  const month = String(date.getMonth() + 1).padStart(2, '0')
  const day = String(date.getDate()).padStart(2, '0')
  return `${year}-${month}-${day}`
}
const checkinDate = ref(localDateInputValue())
const checkinVisibility = ref<'PUBLIC' | 'PRIVATE'>('PUBLIC')
const checkinIdempotencyKey = ref(crypto.randomUUID())
watch([checkinDate, checkinVisibility, commentContent, checkinMode], () => {
  if (checkinMode.value && !submittingComment.value) checkinIdempotencyKey.value = crypto.randomUUID()
}, { flush: 'sync' })
const error = ref('')
const commentError = ref('')
const commentsLoading = ref(false)
const submittingComment = ref(false)
const likeStatus = ref<FoodLikeStatus>({ likeCount: 0, likedByMe: false })
const liking = ref(false)
const favorited = ref<boolean | null>(null)
const wishlistListed = ref(false)
const collectionSaving = ref<'favorite' | 'wishlist'>()
const collectionError = ref('')
const statusLoading = ref(true)
const { t, locale } = useI18n()

let foodLoadController: AbortController | undefined
let detailController: AbortController | undefined
let commentsController: AbortController | undefined
let commentsSequence = 0
const foodContext = createFoodContext()
const visitAttempts = new Set<string>()
let visitController: AbortController | undefined

watch([() => food.value?.id, () => currentUser.value?.id, () => auth.sessionConfirmed.value], ([id, userId, confirmed]) => {
  if (!id || !userId) { visitController?.abort(); return }
  if (!confirmed) return
  const key = `${id}:${userId}`
  if (visitAttempts.has(key)) return
  visitAttempts.add(key)
  visitController?.abort()
  visitController = new AbortController()
  const signal = visitController.signal
  // This daily-idempotent write must never block content or be retried in a loop.
  void recordFoodVisit(id, signal).then(result => {
    if (!signal.aborted && food.value?.id === id && currentUser.value?.id === userId && typeof result?.heat === 'number') food.value.heat = result.heat
  }).catch(() => { /* A later page visit can try again. */ })
})

const imageFailed = ref(false)
watch(() => food.value?.imageUrl, () => { imageFailed.value = false })
watch(() => food.value?.name, (name) => {
  if (route.path.startsWith('/foods/')) setDynamicTitle(name)
}, { immediate: true })
const ingredientTags = computed(() => [...new Set((food.value?.ingredients || '').split(/[、，,；;\n]+/).map(value => value.trim()).filter(Boolean))].slice(0, 5))

function avatarInitial(name: string): string {
  return Array.from(name.trim())[0]?.toUpperCase() || '·'
}

function formatDate(value: string): string {
  return new Intl.DateTimeFormat(locale.value === 'zh-CN' ? 'zh-CN' : 'en-US', {
    dateStyle: 'medium',
    timeStyle: 'short',
  }).format(new Date(value))
}

async function loadComments(foodIdValue: number, append = false) {
  if (!Number.isSafeInteger(foodIdValue) || foodIdValue <= 0) return
  commentsController?.abort()
  commentsController = new AbortController()
  const signal = commentsController.signal
  const sequence = ++commentsSequence
  commentsLoading.value = true
  commentError.value = ''
  try {
    const result = await getFoodCommentsPage(foodIdValue, append ? commentsPage.value + 1 : 1, 20, signal)
    if (signal.aborted || sequence !== commentsSequence || Number(route.params.id) !== foodIdValue) return
    comments.value = append ? [...comments.value, ...result.items] : result.items
    commentsPage.value = result.page
    commentsTotal.value = result.total
  } catch (cause) {
    if (signal.aborted || sequence !== commentsSequence || axios.isCancel(cause)) return
    commentError.value = apiErrorMessage(cause, t('detail.commentLoadError'))
  } finally {
    if (!signal.aborted && sequence === commentsSequence) commentsLoading.value = false
  }
}

async function submitComment() {
  if (submittingComment.value) return
  const content = commentContent.value.trim()
  if (!content) {
    commentError.value = t('detail.commentRequired')
    return
  }

  const signal = foodLoadController?.signal
  submittingComment.value = true
  commentError.value = ''
  try {
    const comment = await createFoodComment(Number(route.params.id), { content })
    if (signal?.aborted) return
    comments.value.unshift(comment)
    commentsTotal.value += 1
    commentContent.value = ''
  } catch (requestError) {
    if (signal?.aborted) return
    commentError.value = apiErrorMessage(requestError, t('detail.commentSubmitError'))
  } finally {
    if (!signal?.aborted) submittingComment.value = false
  }
}

async function submitCheckin() {
  if (!currentUser.value || submittingComment.value) return
  const expectedFoodId = Number(route.params.id)
  const expectedUserId = currentUser.value.id
  const revision = auth.getSessionRevision()
  const signal = foodLoadController?.signal
  const stillCurrent = () => !signal?.aborted && revision === auth.getSessionRevision() && Number(route.params.id) === expectedFoodId && currentUser.value?.id === expectedUserId
  const payload = { eatenOn: checkinDate.value, note: commentContent.value.trim() || undefined, visibility: checkinVisibility.value, timezone: Intl.DateTimeFormat().resolvedOptions().timeZone || 'Asia/Shanghai' }
  const key = checkinIdempotencyKey.value
  submittingComment.value = true
  commentError.value = ''
  try {
    await createFoodCheckin(expectedFoodId, payload, key)
    if (!stillCurrent()) return
    commentContent.value = ''
    checkinMode.value = false
    checkinIdempotencyKey.value = crypto.randomUUID()
    await loadComments(expectedFoodId)
  } catch (requestError) {
    if (stillCurrent()) commentError.value = apiErrorMessage(requestError, t('audit.checkinSaveError'))
  } finally { if (stillCurrent()) submittingComment.value = false }
}

function handleAgentCommentPublished(event: Event) {
  const publishedFoodId = Number((event as CustomEvent<{ foodId?: number }>).detail?.foodId)
  if (publishedFoodId === Number(route.params.id)) void loadComments(publishedFoodId)
}

async function toggleLike() {
  if (!currentUser.value) {
    await router.push({ path: '/login', query: { redirect: route.fullPath } })
    return
  }
  if (liking.value) return

  const activeFoodId = Number(route.params.id)
  const signal = foodLoadController?.signal
  liking.value = true
  try {
    const result = likeStatus.value.likedByMe
      ? await unlikeFood(activeFoodId)
      : await likeFood(activeFoodId)
    if (!signal?.aborted) likeStatus.value = result
  } catch (cause) {
    if (!signal?.aborted) commentError.value = apiErrorMessage(cause, t('detail.likeError'))
  } finally {
    if (!signal?.aborted) liking.value = false
  }
}

async function toggleFavorite() {
  if (!currentUser.value) {
    await router.push({ path: '/login', query: { redirect: route.fullPath } })
    return
  }
  if (collectionSaving.value) return
  const foodId = Number(route.params.id)
  const signal = foodLoadController?.signal
  collectionSaving.value = 'favorite'
  collectionError.value = ''
  try {
    const previous = favorited.value ?? (await getFavoriteStatus(foodId)).favorited
    if (signal?.aborted) return
    const result = previous ? await removeFavorite(foodId) : await addFavorite(foodId)
    if (!signal?.aborted) favorited.value = result.favorited
  } catch (cause) {
    if (!signal?.aborted) collectionError.value = apiErrorMessage(cause, t('detail.favoriteError'))
  } finally {
    if (!signal?.aborted) collectionSaving.value = undefined
  }
}

async function addToWishlist() {
  if (!currentUser.value) {
    await router.push({ path: '/login', query: { redirect: route.fullPath } })
    return
  }
  if (wishlistListed.value) {
    await router.push({ path: '/profile', query: { tab: 'wishlist' } })
    return
  }
  if (collectionSaving.value) return
  const signal = foodLoadController?.signal
  collectionSaving.value = 'wishlist'
  collectionError.value = ''
  try {
    await addWishlistItem({ foodId: Number(route.params.id) })
    if (!signal?.aborted) wishlistListed.value = true
  } catch (cause) {
    if (!signal?.aborted) collectionError.value = apiErrorMessage(cause, t('detail.wishlistError'))
  } finally {
    if (!signal?.aborted) collectionSaving.value = undefined
  }
}
// Public page data belongs to the route, not to each replacement auth object.
watch(
  () => route.params.id,
  async (id) => {
    const foodIdValue = Number(id)
    shareOpen.value = false
    checkinMode.value = false
    checkinIdempotencyKey.value = crypto.randomUUID()
    detailController?.abort()
    commentsController?.abort()
    ++commentsSequence
    detailController = new AbortController()
    const signal = detailController.signal
    foodContext.clear()
    food.value = undefined
    comments.value = []
    commentsPage.value = 0
    commentsTotal.value = 0
    commentsLoading.value = false
    error.value = ''
    if (!Number.isSafeInteger(foodIdValue) || foodIdValue <= 0) {
      error.value = t('detail.notFound')
      return
    }
    try {
      const loaded = await getFood(foodIdValue, signal)
      if (signal.aborted) return
      food.value = loaded
      foodContext.set(loaded.id)
      void loadComments(foodIdValue)
    } catch (cause) {
      if (!signal.aborted && !axios.isCancel(cause)) error.value = t('detail.notFound')
    }
  },
  { immediate: true },
)

// Reset draft and interaction state only when target dish or authenticated identity changes.
let loadedStatusKey = ''
watch(
  [() => route.params.id, () => currentUser.value?.id, () => auth.sessionRevision.value],
  () => {
    foodLoadController?.abort()
    loadedStatusKey = ''
    statusLoading.value = true
    likeStatus.value = { likeCount: 0, likedByMe: false }
    favorited.value = null
    wishlistListed.value = false
    collectionSaving.value = undefined
    liking.value = false
    submittingComment.value = false
    commentContent.value = ''
    commentError.value = ''
    collectionError.value = ''
  },
  { immediate: true },
)

// Fetch interaction status once confirmed for the current dish and identity.
watch(
  [() => route.params.id, () => currentUser.value?.id, () => food.value?.id, () => auth.sessionRevision.value, () => auth.sessionConfirmed.value],
  async ([id, userId, loadedId]) => {
    const foodIdValue = Number(id)
    const statusKey = `${foodIdValue}:${userId ?? 'anon'}:${auth.sessionRevision.value}`
    if (loadedId !== foodIdValue || !auth.sessionConfirmed.value || loadedStatusKey === statusKey) return
    foodLoadController?.abort()
    foodLoadController = new AbortController()
    const signal = foodLoadController.signal
    statusLoading.value = true
    collectionError.value = ''
    // Failures in optional status endpoints must not erase successful responses.
    const results = await Promise.allSettled([
      getFoodLikeStatus(foodIdValue, signal),
      currentUser.value ? getFavoriteStatus(foodIdValue, signal) : Promise.resolve({ favorited: false }),
      currentUser.value ? getWishlistStatus(foodIdValue, signal) : Promise.resolve({ listed: false }),
    ])
    if (signal.aborted) return
    loadedStatusKey = statusKey
    statusLoading.value = false
    const [likes, favorite, wishlist] = results
    if (likes.status === 'fulfilled' && !liking.value) likeStatus.value = likes.value
    if (favorite.status === 'fulfilled' && !collectionSaving.value) favorited.value = favorite.value.favorited
    if (wishlist.status === 'fulfilled' && !collectionSaving.value) wishlistListed.value = wishlist.value.listed
    if (favorite.status === 'rejected') collectionError.value = apiErrorMessage(favorite.reason, t('detail.favoriteError'))
    else if (wishlist.status === 'rejected') collectionError.value = apiErrorMessage(wishlist.reason, t('detail.wishlistError'))
  },
  { immediate: true },
)

onMounted(() => {
  compactMediaQuery = window.matchMedia('(max-width: 600px)')
  syncCompactMobile()
  compactMediaQuery.addEventListener('change', syncCompactMobile)
  window.addEventListener('agent:comment-published', handleAgentCommentPublished)
})

onBeforeUnmount(() => {
  visitController?.abort()
  detailController?.abort()
  commentsController?.abort()
  foodContext.clear()
  foodLoadController?.abort()
  compactMediaQuery?.removeEventListener('change', syncCompactMobile)
  window.removeEventListener('agent:comment-published', handleAgentCommentPublished)
})
</script>

<template>
  <div v-if="food" class="detail archive-detail">
    <div class="archive-breadcrumb">
    <RouterLink to="/" class="back">
      {{ t('detail.back') }}
    </RouterLink>
    <span>{{ t('archive.motto') }}</span>
    </div>

    <div class="detail-hero">
      <figure class="archive-food-visual">
        <img v-if="food.imageUrl && !imageFailed" :src="food.imageUrl" :alt="food.name" fetchpriority="high" @error="imageFailed = true">
        <div v-else class="archive-no-cover"><span>食</span><p>{{ t('archive.noCover') }}</p></div>
      <button type="button" class="food-share-button" @click="shareOpen = true">
        <svg viewBox="0 0 24 24" width="18" height="18" fill="none" stroke="currentColor" stroke-width="1.7" aria-hidden="true"><path d="m9 8 6-3m-6 11 6 3"/><circle cx="6" cy="12" r="4"/><circle cx="18" cy="4" r="3"/><circle cx="18" cy="20" r="3"/></svg>
        {{ t('share.open') }}
      </button>
      </figure>
      <div class="archive-dossier">
        <LandmarkBackdrop :province="food.region.province" />
        <div class="archive-dossier-heading"><span>{{ t('archive.foodDossier') }}</span><small>NO. {{ String(food.id).padStart(5, '0') }}</small></div>
        <div class="archive-dossier-copy">
        <small>{{ food.region.province }} · {{ food.region.name }}</small>
        <h1>{{ food.name }}</h1>
        <p>{{ food.summary }}</p>
        <p v-if="food.address" class="archive-address">{{ food.address }}</p>
        <div class="archive-ingredient-tags" :aria-label="t('detail.ingredients')"><span v-for="ingredient in ingredientTags" :key="ingredient">{{ ingredient }}</span></div>
        <div class="collection-actions">
          <button
            class="like-button"
            :class="{ liked: likeStatus.likedByMe }"
            :disabled="statusLoading || liking"
            :aria-pressed="likeStatus.likedByMe"
            type="button"
            @click="toggleLike"
          >
            <span aria-hidden="true">{{ likeStatus.likedByMe ? '♥' : '♡' }}</span>
            {{ t('detail.likeCount', { count: likeStatus.likeCount }) }}
          </button>
          <button
            class="collection-button"
            :class="{ active: favorited }"
            :disabled="statusLoading || collectionSaving !== undefined"
            :aria-pressed="Boolean(favorited)"
            type="button"
            @click="toggleFavorite"
          >
            <span aria-hidden="true">{{ favorited ? '★' : '☆' }}</span>
            {{ favorited ? t('detail.favorited') : t('detail.favorite') }}
          </button>
          <button
            class="collection-button"
            :class="{ active: wishlistListed }"
            :disabled="statusLoading || collectionSaving !== undefined"
            :aria-pressed="wishlistListed"
            type="button"
            @click="addToWishlist"
          >
            <span aria-hidden="true">＋</span>
            {{ wishlistListed ? t('detail.wishlistAdded') : t('detail.addWishlist') }}
          </button>
        </div>
        <p v-if="collectionError" class="collection-action-error" role="alert">{{ collectionError }}</p>
      </div>
    <section class="food-creator">
      <RouterLink
        v-if="food.creator.id"
        :to="`/users/${food.creator.id}`"
        class="food-creator-profile"
      >
        <div class="user-avatar food-creator-avatar">
          <img
            v-if="food.creator.avatarUrl"
            :src="food.creator.avatarUrl"
            :alt="t('detail.userAvatar', { name: food.creator.displayName })"
          >
          <span v-else>{{ avatarInitial(food.creator.displayName) }}</span>
        </div>
        <div>
          <small>{{ t('detail.uploadedBy') }}</small>
          <strong>{{ food.creator.displayName }}</strong>
          <span>@{{ food.creator.username }}</span>
        </div>
      </RouterLink>
      <div v-else class="food-creator-profile">
        <div class="user-avatar food-creator-avatar">
          <span>{{ avatarInitial(food.creator.displayName) }}</span>
        </div>
        <div>
          <small>{{ t('detail.uploadedBy') }}</small>
          <strong>{{ food.creator.displayName }}</strong>
          <span>@{{ food.creator.username }}</span>
        </div>
      </div>
    </section>
      </div>
    </div>

    <FoodShareModal v-if="shareOpen" :food="food" @close="shareOpen = false" />

    <article class="archive-reading">
      <section>
        <small>{{ t('detail.ingredientsEyebrow') }}</small>
        <h2>{{ t('detail.ingredients') }}</h2>
        <p>{{ food.ingredients }}</p>
      </section>
      <section>
        <small>{{ t('detail.storyEyebrow') }}</small>
        <h2>{{ t('detail.story') }}</h2>
        <p>{{ food.story }}</p>
      </section>
      <section v-if="food.remark">
        <small>{{ t('detail.remarkEyebrow') }}</small>
        <h2>{{ t('detail.remark') }}</h2>
        <p>{{ food.remark }}</p>
      </section>
    </article>

    <section class="comment-section">
      <div class="comment-heading">
        <div>
          <small>{{ t('detail.commentsEyebrow') }}</small>
          <h2>{{ t('detail.comments') }}</h2>
        </div>
        <span>{{ t('detail.commentCount', { count: commentsTotal }) }}</span>
      </div>

      <details v-if="currentUser" class="mobile-comment-composer" :open="!compactMobile">
        <summary>
          <span>{{ t('detail.commentMode') }} / {{ t('detail.checkinMode') }}</span>
          <small>{{ currentUser.displayName }}</small>
        </summary>
        <form class="comment-form" @submit.prevent="checkinMode ? submitCheckin() : submitComment()">
        <div class="user-avatar comment-form-avatar">
          <img
            v-if="currentUser.avatarUrl"
            :src="currentUser.avatarUrl"
            loading="lazy"
            decoding="async"
            :alt="t('detail.userAvatar', { name: currentUser.displayName })"
          >
          <span v-else>{{ avatarInitial(currentUser.displayName) }}</span>
        </div>
        <div>
          <div class="comment-mode-switch">
            <button type="button" :disabled="submittingComment" :class="{ active: !checkinMode }" @click="checkinMode = false">{{ t('detail.commentMode') }}</button>
            <button type="button" :disabled="submittingComment" :class="{ active: checkinMode }" @click="checkinMode = true">{{ t('detail.checkinMode') }}</button>
          </div>
          <label for="food-comment">{{ checkinMode ? t('detail.checkinAs', { name: currentUser.displayName }) : t('detail.commentAs', { name: currentUser.displayName }) }}</label>
          <div v-if="checkinMode" class="checkin-options">
            <label>{{ t('detail.checkinDate') }} <input :disabled="submittingComment" v-model="checkinDate" type="date" :max="localDateInputValue()" required></label>
            <label>{{ t('detail.checkinVisibility') }} <select :disabled="submittingComment" v-model="checkinVisibility"><option value="PUBLIC">{{ t('detail.checkinPublic') }}</option><option value="PRIVATE">{{ t('detail.checkinPrivate') }}</option></select></label>
          </div>
          <textarea
            id="food-comment"
            v-model="commentContent"
            :disabled="submittingComment"
            maxlength="500"
            :placeholder="t('detail.commentPlaceholder')"
            :required="!checkinMode"
          />
          <div class="comment-form-actions">
            <small>{{ commentContent.length }}/500</small>
            <button type="submit" :disabled="submittingComment">
              {{ submittingComment ? t('detail.commentSubmitting') : (checkinMode ? t('detail.checkinSubmit') : t('detail.commentSubmit')) }}
            </button>
          </div>
        </div>
        </form>
      </details>
      <p v-else class="comment-login-hint">
        <RouterLink :to="{ path: '/login', query: { redirect: route.fullPath } }">{{ t('detail.loginToComment') }}</RouterLink>
      </p>

      <p v-if="commentError" class="form-error comment-message" role="alert">{{ commentError }}</p>
      <p v-if="commentsLoading" class="comment-state">{{ t('detail.commentsLoading') }}</p>
      <p v-else-if="comments.length === 0" class="comment-state">{{ t('detail.commentsEmpty') }}</p>

      <div v-else class="comment-list">
        <div v-for="comment in comments" :key="comment.id" class="comment-card">
          <RouterLink
            v-if="comment.author.id"
            :to="`/users/${comment.author.id}`"
            class="comment-profile-link"
          >
            <div class="user-avatar comment-avatar">
              <img
                v-if="comment.author.avatarUrl"
                :src="comment.author.avatarUrl"
                loading="lazy"
                decoding="async"
                :alt="t('detail.userAvatar', { name: comment.author.displayName })"
              >
              <span v-else>{{ avatarInitial(comment.author.displayName) }}</span>
            </div>
          </RouterLink>
          <div v-else class="user-avatar comment-avatar">
            <img
              v-if="comment.author.avatarUrl"
              :src="comment.author.avatarUrl"
              loading="lazy"
              decoding="async"
              :alt="t('detail.userAvatar', { name: comment.author.displayName })"
            >
            <span v-else>{{ avatarInitial(comment.author.displayName) }}</span>
          </div>
          <div class="comment-body">
            <div class="comment-meta">
              <div>
                <RouterLink
                  v-if="comment.author.id"
                  :to="`/users/${comment.author.id}`"
                  class="comment-author-link"
                >
                  <strong>{{ comment.author.displayName }}</strong>
                </RouterLink>
                <strong v-else>{{ comment.author.displayName }}</strong>
                <span>@{{ comment.author.username }}</span>
              </div>
              <time :datetime="comment.createdAt">{{ formatDate(comment.createdAt) }}</time>
            </div>
            <small v-if="comment.checkinId" class="checkin-badge">{{ t('detail.checkinBadge', { date: comment.eatenOn }) }}</small>
            <p>{{ comment.content || t('detail.checkinWithoutNote') }}</p>
          </div>
        </div>
      </div>
      <button v-if="comments.length < commentsTotal" type="button" :disabled="commentsLoading" @click="loadComments(Number(route.params.id), true)">{{ t('home.loadMoreFavorites') }}</button>
    </section>
  </div>
  <p v-else class="state">
    {{ error || t('detail.loading') }}
  </p>
</template>
