import { i18n } from './i18n'

let currentRouteTitleKey: string | undefined
let currentDynamicTitle: string | undefined

export function applyDocumentTitle() {
  const appName = i18n.global.t('common.appName')
  const pageTitle = currentDynamicTitle?.trim() || (currentRouteTitleKey ? i18n.global.t(currentRouteTitleKey) : '')
  document.title = pageTitle && pageTitle !== appName ? `${pageTitle} | ${appName}` : appName
}

export function setRouteTitleKey(titleKey?: string) {
  currentRouteTitleKey = titleKey
  currentDynamicTitle = undefined
  applyDocumentTitle()
}

export function setDynamicTitle(title?: string) {
  currentDynamicTitle = title?.trim() || undefined
  applyDocumentTitle()
}
