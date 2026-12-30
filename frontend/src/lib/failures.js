const FAILURE_LABELS = {
  llm_request_rejected: 'LLM 제공자가 요청을 거절했습니다. API 키, 결제, 권한을 확인한 뒤 재시도하세요.',
  llm_provider_quota_reached: 'LLM 제공자의 하루 요청 한도를 모두 썼습니다. 한도가 초기화된 뒤 재시도하면 이어서 합니다.',
  llm_daily_limit_reached: '하루 LLM 비용 한도에 도달했습니다. 자정이 지난 뒤 재시도하거나 한도를 조정하세요.',
  llm_daily_limit_not_configured: '하루 LLM 비용 한도를 읽을 수 없습니다. 한도 설정을 확인하세요.',
  llm_price_not_configured: '사용한 모델의 단가가 없습니다. 단가를 추가한 뒤 재시도하세요.',
  llm_job_call_limit_reached: '승인한 호출 수를 모두 썼습니다. 만든 질의는 남아 있으니 새 구축을 시작해 다시 승인하세요.',
}

const REJECTION_LABELS = {
  FREE_TIER_VERIFICATION_REQUIRED: 'Google 프로젝트를 확인해야 무료 등급을 쓸 수 있습니다. Google AI Studio에서 프로젝트를 확인한 뒤 재시도하세요.',
  API_KEY_INVALID: 'API 키가 올바르지 않습니다. 키를 확인한 뒤 재시도하세요.',
}

/** The error message names the reason of the provider, for example "reason=API_KEY_INVALID". */
export function failureLabel(code, errorMessage) {
  const label = FAILURE_LABELS[code]
  if (!label) return null
  const reason = /\breason=([A-Z][A-Z0-9_]+)/.exec(errorMessage || '')?.[1]
  if (!reason) return label
  return `${REJECTION_LABELS[reason] || label} (${reason})`
}

const COLLECT_STOP_LABELS = {
  max_pages: '받을 페이지 수 상한에 도달했습니다.',
  robots_unavailable: 'robots.txt를 읽지 못해 받지 않았습니다.',
  ai_input_disallowed: '사이트가 AI 입력용 수집을 허용하지 않습니다.',
}

/** Each item is "<source ID>:<reason>". */
export function stoppedSources(items) {
  return (Array.isArray(items) ? items : []).map((item) => {
    const separator = item.lastIndexOf(':')
    const reason = item.slice(separator + 1)
    return `${item.slice(0, separator)}: ${COLLECT_STOP_LABELS[reason] || reason}`
  }).join(' ')
}
