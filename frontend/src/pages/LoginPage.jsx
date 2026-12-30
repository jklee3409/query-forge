import { useState } from 'react'
import { login } from '../lib/api.js'

export function LoginPage({ session, loadError, onSessionChange, onRetry }) {
  const [username, setUsername] = useState('')
  const [password, setPassword] = useState('')
  const [submitting, setSubmitting] = useState(false)
  const [error, setError] = useState('')

  const submit = async (event) => {
    event.preventDefault()
    setSubmitting(true)
    setError('')
    try {
      onSessionChange(await login(username, password))
    } catch (failure) {
      setPassword('')
      setError(failure.message)
      setSubmitting(false)
    }
  }

  return (
    <main className="login-page">
      <section className="panel login-panel">
        <h1>Query Forge 로그인</h1>
        {loadError && (
          <>
            <p className="login-panel__error" role="alert">백엔드에 연결할 수 없습니다. {loadError}</p>
            <button type="button" className="button" onClick={onRetry}>다시 시도</button>
          </>
        )}
        {session && !session.loginConfigured && (
          <p>
            관리자 비밀번호가 설정되지 않아 화면과 API가 잠겨 있습니다.
            저장소의 <code>.env</code>나 환경 변수에 <code>QUERY_FORGE_ADMIN_PASSWORD</code>를 넣고
            백엔드를 다시 시작하세요.
          </p>
        )}
        {session?.loginConfigured && (
          <form className="login-panel__form" onSubmit={submit}>
            <label className="filter-field">
              아이디
              <input
                name="username"
                autoComplete="username"
                value={username}
                onChange={(event) => setUsername(event.target.value)}
                required
                autoFocus
              />
            </label>
            <label className="filter-field">
              비밀번호
              <input
                name="password"
                type="password"
                autoComplete="current-password"
                value={password}
                onChange={(event) => setPassword(event.target.value)}
                required
              />
            </label>
            {error && <p className="login-panel__error" role="alert">{error}</p>}
            <button type="submit" className="button button--primary" disabled={submitting}>
              {submitting ? '확인 중' : '로그인'}
            </button>
          </form>
        )}
      </section>
    </main>
  )
}
