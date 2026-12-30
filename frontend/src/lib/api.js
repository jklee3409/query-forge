export const LOGIN_REQUIRED_EVENT = 'query-forge:login-required'

function csrfToken() {
  const match = document.cookie.match(/(?:^|;\s*)XSRF-TOKEN=([^;]*)/)
  return match ? decodeURIComponent(match[1]) : null
}

export async function requestJson(url, options = {}) {
  const headers = new Headers(options.headers)
  const token = csrfToken()
  if (token && (options.method || 'GET').toUpperCase() !== 'GET') headers.set('X-XSRF-TOKEN', token)
  const response = await fetch(url, { ...options, headers })
  const text = await response.text()
  let payload = null
  if (text) {
    try {
      payload = JSON.parse(text)
    } catch {
      payload = text
    }
  }
  if (!response.ok) {
    if (payload && typeof payload === 'object') {
      const error = new Error(payload.detail || payload.error || payload.message || `요청 실패 (${response.status})`)
      error.status = response.status
      error.payload = payload
      error.errorCode = payload.errorCode || payload.code || null
      error.retryable = Boolean(payload.retryable)
      error.retryMessage = payload.retryMessage || null
      if (error.errorCode === 'LOGIN_REQUIRED') window.dispatchEvent(new Event(LOGIN_REQUIRED_EVENT))
      throw error
    }
    const error = new Error(String(payload || `요청 실패 (${response.status})`))
    error.status = response.status
    throw error
  }
  return payload ?? {}
}

// This request also sets the CSRF cookie that the next change needs. Login and logout replace that cookie.
export function fetchSession() {
  return requestJson('/api/auth/session')
}

export async function login(username, password) {
  await fetchSession()
  await requestJson('/api/auth/login', { method: 'POST', body: new URLSearchParams({ username, password }) })
  return fetchSession()
}

export async function logout() {
  await requestJson('/api/auth/logout', { method: 'POST' })
  return fetchSession()
}

export function queryString(params) {
  const search = new URLSearchParams()
  Object.entries(params).forEach(([key, value]) => {
    if (value == null || value === '') return
    search.append(key, value)
  })
  return search.toString()
}

export function appendQuery(url, params) {
  const query = queryString(params)
  if (!query) return url
  return `${url}${url.includes('?') ? '&' : '?'}${query}`
}

export function fetchSyntheticMethods({ sourceId, sourceDocumentId, datasetId, domainId } = {}) {
  const query = queryString({
    source_id: sourceId || null,
    source_document_id: sourceDocumentId || null,
    dataset_id: datasetId || null,
    domain_id: domainId || null,
  })
  return requestJson(`/api/admin/console/synthetic/methods${query ? `?${query}` : ''}`)
}

export function toNumber(value) {
  if (value == null || value === '') return null
  const parsed = Number(value)
  return Number.isFinite(parsed) ? parsed : null
}
