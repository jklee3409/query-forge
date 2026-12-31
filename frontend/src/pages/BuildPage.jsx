import { useCallback, useEffect, useState } from 'react'
import { ConfigSummaryCard, ConfirmDialog, EmptyState, ProgressMetric, SectionHeader } from '../components/AdminUi.jsx'
import { StatusBadge } from '../components/Common.jsx'
import { requestJson } from '../lib/api.js'
import { failureLabel, stoppedSources } from '../lib/failures.js'
import { fmtTime, shortId } from '../lib/format.js'
import { usePolling } from '../lib/hooks.js'

const STEPS = [
  { name: 'collecting', label: '문서 수집과 색인', helper: '문서를 받아 나누고 검색할 수 있게 만듭니다. 비용이 들지 않습니다.' },
  { name: 'generating', label: '질의 생성', helper: 'LLM이 문서마다 한국어 질문을 만듭니다.', paid: true },
  { name: 'gating', label: '품질 확인', helper: 'LLM이 질문을 채점하고 기준을 넘은 것만 남깁니다.', paid: true },
  { name: 'building_memory', label: '메모리 만들기', helper: '통과한 질문을 검색어 재작성에 쓸 수 있게 저장합니다.' },
]

const BUILD_STATUS = {
  registered: ['queued', '시작 대기'],
  collecting: ['running', '문서 수집 중'],
  waiting_approval: ['warning', '승인 대기'],
  generating: ['running', '질의 생성 중'],
  gating: ['running', '품질 확인 중'],
  building_memory: ['running', '메모리 만드는 중'],
  ready: ['success', '완료'],
  failed: ['failed', '실패'],
  cancelled: ['cancelled', '취소됨'],
  expired: ['cancelled', '승인 기한 지남'],
}

const STEP_STATUS = {
  running: '진행 중',
  completed: '완료',
  skipped: '건너뜀 (이미 색인됨)',
  failed: '실패',
  cancelled: '취소됨',
}

const RUN_STEP_LABELS = {
  collect: '문서 받기',
  normalize: '본문 정리',
  chunk: '나누기',
  glossary: '용어 추출',
  import: '저장',
  embed: '색인',
}

const RESULT_LABELS = {
  chunks: '색인한 청크',
  generated_queries: '만든 질문',
  processed_queries: '채점한 질문',
  accepted_queries: '통과한 질문',
  rejected_queries: '탈락한 질문',
  memory_entries_built: '메모리에 넣은 질문',
}

const PLAN_FIELDS = ['chunkCount', 'queriesPerChunk', 'llmModel', 'utilityThreshold', 'finalScoreThreshold']

function usd(value) {
  return value == null ? '-' : `$${Number(value).toFixed(4)}`
}

function count(value) {
  return Number(value ?? 0).toLocaleString()
}

function postJson(url, body) {
  return requestJson(url, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify(body ?? {}),
  })
}

export function BuildPage({ notify, navigate, domainId, domainBase }) {
  const [builds, setBuilds] = useState(null)
  const [busy, setBusy] = useState(false)
  const [confirmingCancel, setConfirmingCancel] = useState(false)

  const load = useCallback(
    () => requestJson(`/api/admin/domains/${domainId}/builds`).then((rows) => setBuilds(Array.isArray(rows) ? rows : [])),
    [domainId],
  )

  useEffect(() => {
    load().catch((error) => notify(error.message, 'error'))
  }, [load, notify])

  const current = builds?.[0]
  const active = Boolean(current?.canCancel)
  usePolling(active, 3000, () => load().catch(() => {}))

  const run = async (task, message) => {
    setBusy(true)
    try {
      await task()
      if (message) notify(message)
    } catch (error) {
      notify(error.message, 'error')
    } finally {
      await load().catch(() => {})
      setBusy(false)
    }
  }

  const act = (action, message, body) => run(() => postJson(`/api/admin/builds/${current.buildId}/${action}`, body), message)
  const start = () => run(
    () => postJson(`/api/admin/domains/${domainId}/builds`, { requestKey: crypto.randomUUID() }),
    '구축을 시작했습니다.',
  )

  if (!builds) return null

  return (
    <>
      <section className="panel">
        <SectionHeader
          title={current ? `구축 ${shortId(current.buildId)}` : '구축'}
          description={current ? `${fmtTime(current.createdAt)} 시작 · ${current.createdBy || '-'}` : null}
          actions={(
            <>
              {current && <StatusBadge value={BUILD_STATUS[current.status]?.[0]} label={BUILD_STATUS[current.status]?.[1] || current.status} />}
              {current?.canRetry && <button type="button" className="button button--primary" disabled={busy} onClick={() => act('retry', '이어서 진행합니다.')}>이어서 다시 시도</button>}
              {active && <button type="button" className="button button--danger" disabled={busy} onClick={() => setConfirmingCancel(true)}>취소</button>}
              {!active && <button type="button" className={`button ${current?.canRetry ? '' : 'button--primary'}`} disabled={busy} onClick={start}>{current ? '새 구축 시작' : '구축 시작'}</button>}
            </>
          )}
        />
        {!current && <EmptyState title="아직 구축하지 않았습니다" description="문서를 수집한 다음 예상 비용을 보여 주고 승인을 기다립니다. 승인하기 전에는 비용이 들지 않습니다." />}
        {current && <BuildResult build={current} navigate={navigate} domainBase={domainBase} />}
        {current && <BuildSteps build={current} />}
      </section>

      {current?.status === 'waiting_approval' && (
        <ApprovalPanel key={current.approval.planHash} approval={current.approval} busy={busy} act={act} notify={notify} />
      )}

      {builds.length > 1 && <BuildHistory builds={builds.slice(1)} />}

      <ConfirmDialog
        open={confirmingCancel}
        title="구축을 취소할까요?"
        description="이미 만든 질문과 색인은 남아 다음 구축에서 다시 씁니다. 그때까지 쓴 비용은 돌아오지 않습니다."
        confirmLabel="구축 취소"
        cancelLabel="계속 진행"
        loading={busy}
        onCancel={() => setConfirmingCancel(false)}
        onConfirm={() => act('cancel', '구축을 취소했습니다.').then(() => setConfirmingCancel(false))}
      />
    </>
  )
}

function BuildResult({ build, navigate, domainBase }) {
  if (build.status === 'failed') {
    return (
      <div className="build-notice" data-tone="danger" role="alert">
        <strong>{STEPS.find((step) => step.name === build.failedStep)?.label || '시작'} 단계에서 멈췄습니다.</strong>
        <span>{failureLabel(build.errorCode, build.errorMessage) || build.errorMessage}</span>
      </div>
    )
  }
  if (build.status === 'expired') {
    return <div className="build-notice" data-tone="warning">승인 기한이 지났습니다. 이어서 다시 시도하면 비용을 새로 계산합니다.</div>
  }
  if (build.status === 'ready') {
    return (
      <div className="build-notice" data-tone="success">
        <span>메모리가 준비되었습니다. 채팅에는 아직 적용되지 않았습니다. Chat Settings에서 이 메모리를 골라야 재작성에 쓰입니다.</span>
        <button type="button" className="button button--compact" onClick={() => navigate(`${domainBase}/chat-settings`)}>Chat Settings 열기</button>
      </div>
    )
  }
  return null
}

function BuildSteps({ build }) {
  return (
    <ol className="build-steps">
      {STEPS.map((definition) => {
        const step = build.steps.find((item) => item.name === definition.name)
        const results = Object.entries(RESULT_LABELS).filter(([key]) => step?.result?.[key] != null)
        return (
          <li key={definition.name} className="build-step" data-status={step?.status || 'waiting'}>
            <div className="build-step__head">
              <strong>{definition.label}</strong>
              {definition.paid && <span className="plain-badge">비용 발생</span>}
              <StatusBadge value={step?.status || 'cancelled'} label={STEP_STATUS[step?.status] || '대기'} />
            </div>
            <p>{definition.helper}</p>
            {step?.status === 'running' && step.progress.length > 0 && (
              <p>{step.progress.map((item) => `${RUN_STEP_LABELS[item.name] || item.name}${['success', 'warning', 'skipped'].includes(item.status) ? ' ✓' : item.status === 'running' ? ' 진행 중' : ''}`).join(' → ')}</p>
            )}
            {step?.expectedLlmCalls != null && (
              <ProgressMetric
                label="LLM 호출"
                value={step.llmCalls}
                max={step.expectedLlmCalls}
                helper={`${usd(step.costUsd)} 사용 · 최대 ${count(step.maxLlmCalls)}회까지만 호출합니다.`}
              />
            )}
            {stoppedSources(step?.result?.stopped_sources) && <p>{stoppedSources(step.result.stopped_sources)}</p>}
            {results.length > 0 && <p>{results.map(([key, label]) => `${label} ${count(step.result[key])}개`).join(' · ')}</p>}
          </li>
        )
      })}
    </ol>
  )
}

function ApprovalPanel({ approval, busy, act, notify }) {
  const [form, setForm] = useState(() => Object.fromEntries(PLAN_FIELDS.map((name) => [name, approval[name]])))
  const [excluded, setExcluded] = useState(() => approval.excludedPaths.join('\n'))
  const [redoOld, setRedoOld] = useState(approval.redoOldQuestions)
  const [models, setModels] = useState([approval.llmModel])
  const [confirming, setConfirming] = useState(false)

  useEffect(() => {
    requestJson('/api/admin/console/runtime/options')
      .then((options) => setModels((options.llmModels || []).filter(Boolean)))
      .catch((error) => notify(error.message, 'error'))
  }, [notify])

  const excludedPaths = excluded.split('\n').map((path) => path.trim()).filter(Boolean)
  const changed = PLAN_FIELDS.some((name) => String(form[name]) !== String(approval[name]))
    || excludedPaths.join('\n') !== approval.excludedPaths.join('\n')
    || redoOld !== approval.redoOldQuestions
  const complete = PLAN_FIELDS.every((name) => form[name] !== '')
  const field = (name) => ({ value: form[name], onChange: (event) => setForm((prev) => ({ ...prev, [name]: event.target.value })) })
  const { budget, previous, total } = approval

  const recalculate = (event) => {
    event.preventDefault()
    act('plan', '다시 계산했습니다.', {
      chunkCount: Number(form.chunkCount),
      queriesPerChunk: Number(form.queriesPerChunk),
      llmModel: form.llmModel,
      utilityThreshold: Number(form.utilityThreshold),
      finalScoreThreshold: Number(form.finalScoreThreshold),
      excludedPaths,
      redoOldQuestions: redoOld,
    })
  }

  return (
    <>
      <section className="panel">
        <SectionHeader
          eyebrow={approval.kind === 'pilot' ? '1차: 일부 문서로 확인' : '2차: 남은 문서로 확장'}
          title="비용을 확인하고 승인하세요"
          description={`승인하면 질의 생성과 품질 확인을 바로 시작합니다. ${fmtTime(approval.expiresAt)}까지 승인할 수 있습니다.`}
        />
        <div className="build-approval">
          <form className="build-approval__form" onSubmit={recalculate}>
            <div className="form-grid form-grid--2">
              <label className="filter-field">문서 청크 수
                <input type="number" min="1" max={approval.maxChunkCount} required {...field('chunkCount')} />
                <span className="field-hint">아직 질문을 만들지 않은 청크에서 고릅니다. 최대 {count(approval.maxChunkCount)}개</span>
              </label>
              <label className="filter-field">청크마다 만들 질문 수
                <input type="number" min="1" max={approval.maxQueriesPerChunk} required {...field('queriesPerChunk')} />
                <span className="field-hint">최대 {approval.maxQueriesPerChunk}개</span>
              </label>
              <label className="filter-field">LLM 모델
                <select {...field('llmModel')}>
                  {models.map((model) => <option key={model} value={model}>{model}</option>)}
                </select>
                <span className="field-hint">단가가 등록된 모델만 쓸 수 있습니다.</span>
              </label>
              <label className="filter-field">검색 유용성 기준
                <input type="number" min="0" max="1" step="0.01" required {...field('utilityThreshold')} />
                <span className="field-hint">질문으로 원래 문서를 찾을 수 있는 정도입니다. 0~1</span>
              </label>
              <label className="filter-field">최종 점수 기준
                <input type="number" min="0" max="1" step="0.01" required {...field('finalScoreThreshold')} />
                <span className="field-hint">높일수록 통과하는 질문이 줄어듭니다. 0~1</span>
              </label>
              <label className="filter-field">제외할 문서 폴더
                <textarea rows="2" value={excluded} placeholder="/docs/reference/" onChange={(event) => setExcluded(event.target.value)} />
                <span className="field-hint">이 폴더의 문서로는 질문을 만들지 않습니다. 검색에는 그대로 나옵니다. 한 줄에 하나씩 적으세요.</span>
              </label>
              <label className="filter-field">예전에 만든 질문이 있는 청크
                <select value={redoOld ? 'redo' : 'skip'} onChange={(event) => setRedoOld(event.target.value === 'redo')}>
                  <option value="skip">건너뛰기</option>
                  <option value="redo">새로 만들기</option>
                </select>
                <span className="field-hint">이 화면을 쓰기 전에 만든 질문을 말합니다. 새로 만들어도 지우지 않고, 새 메모리에는 넣지 않습니다.</span>
              </label>
            </div>
            <div className="form-actions">
              <button type="submit" className="button" disabled={busy || !changed || !complete}>다시 계산</button>
              <button type="button" className="button button--primary" disabled={busy || changed} onClick={() => setConfirming(true)}>승인하고 시작</button>
              {changed && <span className="field-hint">값을 바꿨습니다. 다시 계산한 뒤 승인할 수 있습니다.</span>}
            </div>
          </form>
          <ConfigSummaryCard
            title="예상 비용 (추정)"
            items={[
              { label: '만들 질문', value: `${count(approval.queryCount)}개` },
              { label: '질의 생성', value: `${count(approval.generation.expectedCalls)}회 · ${usd(approval.generation.expectedCostUsd)}` },
              { label: '품질 확인', value: `${count(approval.gating.expectedCalls)}회 · ${usd(approval.gating.expectedCostUsd)}` },
              { label: '합계', value: `${count(total.expectedCalls)}회 · ${usd(total.expectedCostUsd)}` },
              { label: '최대', value: `${count(total.maxCalls)}회 · ${usd(total.maxCostUsd)}` },
              { label: '오늘 남은 한도', value: budget ? `${usd(budget.remainingUsd)} / ${usd(budget.dailyLimitUsd)}` : '설정 없음' },
              ...(previous ? [{ label: '지난 구축', value: `${count(previous.generatedQueries)}개 중 ${count(previous.acceptedQueries)}개 통과 · ${usd(previous.costUsd)}` }] : []),
            ]}
          />
        </div>
        <p className="field-hint">문서 길이로 계산한 추정이며 실제 청구 금액과 다를 수 있습니다. 호출 수가 최대를 넘으면 멈춥니다.</p>
        {!budget && <div className="build-notice" data-tone="danger">하루 비용 한도가 설정되지 않아 승인해도 LLM 호출이 모두 막힙니다. 한도를 먼저 설정하세요.</div>}
        {budget?.expectedCostOverRemaining && (
          <div className="build-notice" data-tone="warning">예상 비용이 오늘 남은 한도보다 많습니다. 승인하면 중간에 멈추고, 자정({budget.timezone})이 지난 뒤 이어서 할 수 있습니다.</div>
        )}
      </section>
      <ConfirmDialog
        open={confirming}
        tone="primary"
        title="유료 단계를 시작할까요?"
        description={`${approval.llmModel}을 약 ${count(total.expectedCalls)}회 호출하고 약 ${usd(total.expectedCostUsd)}이 듭니다. 최대 ${count(total.maxCalls)}회, ${usd(total.maxCostUsd)}입니다.`}
        confirmLabel="승인하고 시작"
        loading={busy}
        onCancel={() => setConfirming(false)}
        onConfirm={() => act('approve', '승인했습니다. 질의 생성을 시작합니다.', { planHash: approval.planHash }).then(() => setConfirming(false))}
      />
    </>
  )
}

function BuildHistory({ builds }) {
  return (
    <section className="table-shell">
      <div className="table-header"><div className="table-title">지난 구축</div></div>
      <div className="table-wrap">
        <table className="data-table">
          <thead>
            <tr><th>구축</th><th>시작</th><th>상태</th><th>청크</th><th>비용</th><th>승인</th><th>멈춘 이유</th></tr>
          </thead>
          <tbody>
            {builds.map((build) => (
              <tr key={build.buildId}>
                <td className="mono-text" title={build.buildId}>{shortId(build.buildId)}</td>
                <td>{fmtTime(build.createdAt)}</td>
                <td><StatusBadge value={BUILD_STATUS[build.status]?.[0]} label={BUILD_STATUS[build.status]?.[1] || build.status} /></td>
                <td>{build.approval ? count(build.approval.chunkCount) : '-'}</td>
                <td>{usd(build.costUsd)}</td>
                <td>{build.approval?.decidedBy || '-'}</td>
                <td>{failureLabel(build.errorCode, build.errorMessage) || build.errorMessage || '-'}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </section>
  )
}
