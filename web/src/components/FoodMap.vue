<script setup lang="ts">
import { nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useI18n } from 'vue-i18n'
import L from 'leaflet'
import { getFoodMapClusterMembers, type FoodQuery } from '../api'

import type { FoodMapClusterItem, MapBounds, MapCoordinate, MapFocus } from '../types'
import 'leaflet/dist/leaflet.css'

// 使用项目自身的朱砂标记，避免 Leaflet 默认图片路径在开发/生产环境中退化成破图。
const foodMarkerIcon = L.divIcon({
  className: 'food-map-marker',
  html: '<span aria-hidden="true">炎</span>',
  iconSize: [32, 32],
  iconAnchor: [16, 16],
  popupAnchor: [0, -18],
})

const pickedLocationIcon = L.divIcon({
  className: 'food-map-picked-marker',
  html: '<span aria-hidden="true"></span>',
  iconSize: [34, 34],
  iconAnchor: [17, 17],
})

const props = defineProps<{
  items: FoodMapClusterItem[]
  filters: FoodQuery
  focus?: MapFocus
  pickedLocation?: MapCoordinate
}>()

const emit = defineEmits<{
  pick: [latitude: number, longitude: number]
  boundsChange: [bounds: MapBounds, zoom: number]
}>()

const { locale, t } = useI18n()

const mapElement = ref<HTMLDivElement>()
const mapReady = ref(false)
const mapLoadError = ref(false)
let map: L.Map | undefined
let markerLayer: L.LayerGroup | undefined
const renderedMarkers = new Map<string, { marker: L.Marker; signature: string }>()
let pickedLocationMarker: L.Marker | undefined
let tileLayer: L.TileLayer | undefined
let annotationLayer: L.TileLayer | undefined
let resizeObserver: ResizeObserver | undefined
let resizeFrame: number | undefined
let mountFrame: number | undefined
let primaryLoadTimer: ReturnType<typeof setTimeout> | undefined
let tileLoadGeneration = 0
let memberController: AbortController | undefined
let activeTileProvider: 'tianditu' | 'osm' = 'tianditu'

const tiandituSubdomains = ['0', '1', '2', '3', '4', '5', '6', '7']
// 数据仍严格限定中国境内；视野额外保留一圈东亚缓冲，方便把被底部目录遮住的华南区域向上拖出。
const chinaDataBounds = L.latLngBounds([18, 73], [54, 135.2])
const chinaTileBounds = L.latLngBounds([-10, 0], [70, 180])
// 以中国完整露出侧栏为上限，保留少量横向拖动余量，不再允许拖入无瓦片的灰色区域。
const chinaViewportBounds = L.latLngBounds([-5, 15], [65, 175])
const chinaCenter: L.LatLngExpression = [35.5, 99.5]

function createFoodPopup(item: FoodMapClusterItem) {
  const popup = document.createElement('div')
  popup.className = 'map-popup'

  const name = document.createElement('strong')
  name.textContent = item.name || ''

  const detailLink = document.createElement('a')
  detailLink.href = '/foods/' + item.foodId
  detailLink.textContent = t('map.detail')

  popup.append(name, detailLink)
  return popup
}

function createClusterIcon(count: number) {
  return L.divIcon({
    className: 'food-map-cluster',
    html: '<span aria-hidden="true">' + count + '</span>',
    iconSize: [38, 38],
    iconAnchor: [19, 19],
  })
}

function createClusterPopup(item: FoodMapClusterItem) {
  memberController?.abort()
  const controller = new AbortController()
  memberController = controller
  const filters = { ...props.filters }
  const popup = document.createElement('div')
  popup.className = 'map-popup map-cluster-popup'

  const title = document.createElement('strong')
  title.textContent = t('home.recordCount', { count: item.count })
  const status = document.createElement('span')
  status.textContent = t('home.loading')
  const list = document.createElement('ul')
  const more = document.createElement('button')
  more.type = 'button'
  more.textContent = t('home.loadMoreFavorites')
  more.hidden = true
  popup.append(title, status, list)
  popup.append(more)
  let currentPage = 0
  const load = async () => {
    more.disabled = true
    const page = await getFoodMapClusterMembers(item, filters, currentPage + 1, controller.signal)
    if (controller.signal.aborted) return
    currentPage = page.page
    status.textContent = ''
    page.items.forEach((food) => {
      const row = document.createElement('li')
      const link = document.createElement('a')
      link.href = `/foods/${food.id}`
      link.textContent = food.name
      row.append(link)
      list.append(row)
    })
    more.hidden = list.children.length >= page.total
    more.textContent = t('home.loadMoreFavorites')
    more.disabled = false
  }
  const failed = () => { if (!controller.signal.aborted) { status.textContent = t('home.loadError'); more.disabled = false; more.hidden = false; more.textContent = t('share.retry') } }
  more.addEventListener('click', () => { void load().catch(failed) })
  void load().catch(failed)
  return popup
}

function renderMarkers() {
  if (!map || !markerLayer) {
    return
  }

  const nextIds = new Set(props.items.map((item) => item.id))
  renderedMarkers.forEach((entry, id) => {
    if (!nextIds.has(id)) {
      markerLayer!.removeLayer(entry.marker)
      renderedMarkers.delete(id)
    }
  })
  props.items.forEach((item) => {
    const signature = [item.kind, item.count, item.foodId || '', item.name || '', item.latitude,
      item.longitude, item.minLatitude, item.maxLatitude, item.minLongitude, item.maxLongitude,
      map!.getZoom() >= 16 ? 1 : 0, locale.value].join(':')
    const existing = renderedMarkers.get(item.id)
    if (existing && existing.signature === signature) {
      existing.marker.setLatLng([item.latitude, item.longitude])
      return
    }
    if (existing) markerLayer!.removeLayer(existing.marker)
    const marker = L.marker([item.latitude, item.longitude], {
      icon: item.kind === 'POINT' ? foodMarkerIcon : createClusterIcon(item.count),
    })
    if (item.kind === 'POINT') {
      marker.bindPopup(() => createFoodPopup(item))
    } else if (map!.getZoom() >= 16 || (item.minLatitude === item.maxLatitude && item.minLongitude === item.maxLongitude)) {
      marker.bindPopup(() => createClusterPopup(item))
    } else {
      marker.on('click', () => map?.fitBounds([
        [item.minLatitude, item.minLongitude], [item.maxLatitude, item.maxLongitude],
      ], { animate: true, duration: 0.45, maxZoom: Math.min(map!.getZoom() + 3, 16) }))
    }
    markerLayer!.addLayer(marker)
    renderedMarkers.set(item.id, { marker, signature })
  })
}

function renderPickedLocation() {
  pickedLocationMarker?.remove()
  pickedLocationMarker = undefined

  if (!map || !props.pickedLocation) return

  const position: L.LatLngExpression = [
    props.pickedLocation.latitude,
    props.pickedLocation.longitude,
  ]
  if (!chinaDataBounds.contains(position)) return

  pickedLocationMarker = L.marker(position, {
    icon: pickedLocationIcon,
    interactive: false,
    keyboard: false,
    zIndexOffset: 1000,
  }).addTo(map)
}

function emitCurrentBounds() {
  if (!map) return
  const bounds = map.getBounds()
  const zoom = map.getZoom()
  // zoom <= 12 对齐后端 DiscoveryCache 的 hasCoarseBounds(scale <= 2) 准入规则。
  const decimals = zoom <= 12 ? 2 : 4
  const factor = 10 ** decimals
  const roundOut = (value: number, up: boolean) =>
    Number(((up ? Math.ceil(value * factor) : Math.floor(value * factor)) / factor).toFixed(decimals))
  emit('boundsChange', {
    minLatitude: Math.max(roundOut(bounds.getSouth(), false), chinaDataBounds.getSouth()),
    maxLatitude: Math.min(roundOut(bounds.getNorth(), true), chinaDataBounds.getNorth()),
    minLongitude: Math.max(roundOut(bounds.getWest(), false), chinaDataBounds.getWest()),
    maxLongitude: Math.min(roundOut(bounds.getEast(), true), chinaDataBounds.getEast()),
  }, zoom)
}

function invalidateMapSize() {
  if (!map) return
  if (resizeFrame !== undefined) cancelAnimationFrame(resizeFrame)
  resizeFrame = requestAnimationFrame(() => {
    map?.invalidateSize({ animate: false, pan: false })
  })
}

function clearPrimaryLoadTimer() {
  if (primaryLoadTimer) {
    clearTimeout(primaryLoadTimer)
    primaryLoadTimer = undefined
  }
}

function markTilesReady(generation: number) {
  if (generation !== tileLoadGeneration) return

  clearPrimaryLoadTimer()
  mapReady.value = true
  mapLoadError.value = false
}

function switchToOpenStreetMap() {
  if (!map || activeTileProvider === 'osm') return

  const generation = ++tileLoadGeneration

  tileLayer?.remove()
  annotationLayer?.remove()
  clearPrimaryLoadTimer()
  activeTileProvider = 'osm'
  mapReady.value = false
  mapLoadError.value = false

  tileLayer = L.tileLayer('https://tile.openstreetmap.org/{z}/{x}/{y}.png', {
    attribution: '&copy; OpenStreetMap contributors',
    maxZoom: 18,
    bounds: chinaTileBounds,
    noWrap: true,
    updateWhenIdle: true,
    keepBuffer: 3,
  })
    .on('tileload', () => markTilesReady(generation))
    .addTo(map)

  // 缩放时会并发请求很多瓦片，少量请求失败不代表整张地图不可用。
  // 只有一段时间内完全没有瓦片成功加载，才显示底图错误。
  primaryLoadTimer = setTimeout(() => {
    if (generation === tileLoadGeneration && !mapReady.value) {
      mapLoadError.value = true
    }
  }, 12_000)
}

function createTileLayer() {
  const generation = ++tileLoadGeneration

  tileLayer?.remove()
  annotationLayer?.remove()
  clearPrimaryLoadTimer()
  activeTileProvider = 'tianditu'
  mapReady.value = false
  mapLoadError.value = false

  if (!import.meta.env.VITE_TIANDITU_KEY) {
    switchToOpenStreetMap()
    return
  }

  const key = import.meta.env.VITE_TIANDITU_KEY.trim()
  if (!key) {
    switchToOpenStreetMap()
    return
  }

  const tiandituUrl = (layer: 'vec_w' | 'cva_w') =>
    `https://t{s}.tianditu.gov.cn/DataServer?T=${layer}&x={x}&y={y}&l={z}&tk=${encodeURIComponent(key)}`

  tileLayer = L.tileLayer(tiandituUrl('vec_w'), {
    attribution: '&copy; <a href="https://www.tianditu.gov.cn/" target="_blank" rel="noopener">天地图</a>',
    maxZoom: 18,
    bounds: chinaTileBounds,
    noWrap: true,
    subdomains: tiandituSubdomains,
    updateWhenIdle: true,
    keepBuffer: 3,
  })
    .on('tileload', () => markTilesReady(generation))
    .addTo(map!)

  // 天地图把道路底图和中文地名标注拆成两个图层，需要按顺序叠加。
  annotationLayer = L.tileLayer(tiandituUrl('cva_w'), {
    maxZoom: 18,
    bounds: chinaTileBounds,
    noWrap: true,
    subdomains: tiandituSubdomains,
    updateWhenIdle: true,
    keepBuffer: 3,
  }).addTo(map!)

  // 海外或运营商网络若无法及时连接天地图，自动启用国际备用底图。
  primaryLoadTimer = setTimeout(() => {
    if (generation === tileLoadGeneration && !mapReady.value) switchToOpenStreetMap()
  }, 8_000)
}
function initializeMap() {
  if (!mapElement.value || map) return

  // Leaflet 必须在真实 DOM 挂载后创建，否则无法正确计算地图尺寸。
  map = L.map(mapElement.value!, {
    center: props.focus && chinaDataBounds.contains([props.focus.latitude, props.focus.longitude])
      ? [props.focus.latitude, props.focus.longitude]
      : chinaCenter,
    zoom: props.focus?.zoom ?? 4,
    minZoom: 4,
    maxZoom: 18,
    maxBounds: chinaViewportBounds,
    maxBoundsViscosity: 0.9,
    worldCopyJump: false,
    zoomControl: true,
    preferCanvas: true,
  })
  // Leaflet 1.8+ 默认 attribution 前缀内嵌乌克兰旗 SVG，与本项目政治中立立场不符；
  // 覆写为纯文字署名，保留瓦片版权（OSM 政策要求署名，不整体关闭控件）。
  map.attributionControl?.setPrefix('Leaflet')

  createTileLayer()

  markerLayer = L.layerGroup().addTo(map)
  renderPickedLocation()
  map.on('click', (event: L.LeafletMouseEvent) => {
    if (chinaDataBounds.contains(event.latlng)) {
      emit('pick', event.latlng.lat, event.latlng.lng)
    }
  })
  map.on('moveend', emitCurrentBounds)
  map.on('popupclose', () => memberController?.abort())

  renderMarkers()
  emitCurrentBounds()

  // 手机地址栏伸缩、横竖屏切换和父容器重排都会改变地图尺寸。
  // 监听真实容器，而不是只监听 window.resize，避免 Leaflet 保留过期尺寸。
  resizeObserver = new ResizeObserver(invalidateMapSize)
  resizeObserver.observe(mapElement.value)
  window.visualViewport?.addEventListener('resize', invalidateMapSize)
  window.addEventListener('orientationchange', invalidateMapSize)
  invalidateMapSize()
}

function retryTiles() {
  createTileLayer()
  invalidateMapSize()
}

onMounted(async () => {
  await nextTick()
  // 等一帧，确保移动端媒体查询已经完成布局后再读取容器尺寸。
  mountFrame = requestAnimationFrame(initializeMap)
})

watch(
  () => JSON.stringify({
    keyword: props.filters.keyword ?? '',
    regionId: props.filters.regionId ?? null,
    tasteIds: [...(props.filters.tasteIds ?? [])].sort((a, b) => a - b),
    ingredientIds: [...(props.filters.ingredientIds ?? [])].sort((a, b) => a - b),
    cuisineIds: [...(props.filters.cuisineIds ?? [])].sort((a, b) => a - b),
    sort: props.filters.sort ?? 'RELEVANCE',
  }),
  () => { memberController?.abort(); map?.closePopup() },
)
watch(() => props.items, renderMarkers)
watch(locale, () => {
  renderedMarkers.forEach((entry) => entry.marker.remove())
  renderedMarkers.clear()
  renderMarkers()
})
watch(() => props.pickedLocation, renderPickedLocation, { deep: true })
watch(
  () => props.focus,
  (focus) => {
    if (map && focus) {
      const destination: L.LatLngExpression = [focus.latitude, focus.longitude]
      if (chinaDataBounds.contains(destination)) {
        map.flyTo(destination, focus.zoom, { duration: 0.8 })
      } else {
        map.flyTo(chinaCenter, 4, { duration: 0.8 })
      }
    }
  },
  { deep: true },
)

onBeforeUnmount(() => {
  memberController?.abort()
  // 主动释放地图事件和 DOM 引用，避免路由往返时重复初始化。
  resizeObserver?.disconnect()
  window.visualViewport?.removeEventListener('resize', invalidateMapSize)
  window.removeEventListener('orientationchange', invalidateMapSize)
  if (resizeFrame !== undefined) cancelAnimationFrame(resizeFrame)
  if (mountFrame !== undefined) cancelAnimationFrame(mountFrame)
  if (primaryLoadTimer) clearTimeout(primaryLoadTimer)
  pickedLocationMarker?.remove()
  map?.remove()
})
</script>

<template>
  <div class="food-map-shell" :aria-busy="!mapReady">
    <div ref="mapElement" class="food-map"></div>
    <div v-if="!mapReady" class="map-loading" role="status">
      <template v-if="mapLoadError">
        <span>{{ t('map.loadError') }}</span>
        <button type="button" @click="retryTiles">{{ t('map.retry') }}</button>
      </template>
      <span v-else>{{ t('map.loading') }}</span>
    </div>
  </div>
</template>
