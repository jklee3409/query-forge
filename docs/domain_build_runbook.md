# 합성 질의 메모리 전체 제작 순서

이미 수집하고 색인한 도메인(Kubernetes, Spring)의 합성 질의 메모리를 유료 모델로 만드는 순서다. 화면과 API는 [문서 사이트 구축 API](api/domain_build_api.md)에 있다. 2026-12-31에 DB 사본과 가짜 LLM 서버로 1~6단계를 연습했다.

예상 금액과 시간(`gemini-3.5-flash-lite`, 재시도 제외)은 다음과 같다. LLM은 도메인마다 한 번에 하나씩 부른다.

| 도메인 | 청크 | 호출 | 금액 | 시간 |
| --- | --- | --- | --- | --- |
| Kubernetes, API와 kubectl 참조 제외 | 1,687 | 6,748 | 약 $5.3 | 약 5.4시간 |
| Spring, 예전 질문이 없는 청크 | 1,334 | 5,336 | 약 $4.0 | 약 4.3시간 |
| Spring, 예전 질문이 있는 청크 | 656 | 2,624 | 약 $2.0 | 약 2.1시간 |

## 1. 미리 준비할 것

`.env`에 아래 값을 넣는다. 셸에 같은 이름의 환경 변수가 있으면 그 값이 `.env`보다 먼저다.

| 이름 | 값 |
| --- | --- |
| `GEMINI_API_KEY` | 결제가 연결된 프로젝트의 키 |
| `QUERY_FORGE_ADMIN_PASSWORD` | 관리자 비밀번호. 비어 있으면 로그인할 수 없어 승인도 못 한다 |
| `QUERY_FORGE_LLM_DAILY_COST_LIMIT_USD` | 하루 비용 한도(달러). 비우면 1 |

- 질의 생성과 채점은 `QUERY_FORGE_LLM_SUMMARY_API_KEY`, `QUERY_FORGE_LLM_QUERY_API_KEY`, `QUERY_FORGE_LLM_SELF_EVAL_API_KEY`(단계별), `QUERY_FORGE_LLM_API_KEY`, `QUERY_FORGE_LLM_GEMINI_API_KEY`, `GEMINI_API_KEY` 순서로 처음 찾은 키를 쓴다. 앞의 이름들이 비어 있는지 확인한다.
- `QUERY_FORGE_LLM_BASE_URL`과 단계별 `..._BASE_URL`이 있으면 그 주소로 요청이 간다. 구글에 바로 보내려면 비운다.
- 공급자 쪽 결제 화면에서도 예산 알림이나 상한을 정해 둔다. 앱의 한도는 앱이 보낸 호출만 센다.
- 노트북의 절전을 끄고 전원을 연결한다.

## 2. 백업

앱을 끄고 DB만 켠 상태에서 저장소 밖에 백업한다. 사본에서는 덤프에 16초, 복원에 23초가 걸렸고 파일은 372MB였다.

```powershell
docker compose up -d postgres
docker exec query-forge-postgres pg_dump -U query_forge -d query_forge -Fc -f /tmp/before-build.dump
docker cp query-forge-postgres:/tmp/before-build.dump ..\query-forge-db-backup\before-build.dump
docker exec query-forge-postgres pg_restore -l /tmp/before-build.dump
```

마지막 명령이 표 목록을 보여 주면 읽을 수 있는 파일이다. 파일 크기도 확인한다.

## 3. 저절로 다시 시작할 작업이 있는지 확인

앱은 켜질 때 `queued`, `running`, `pause_requested`인 LLM 작업을 다시 시작한다. 모르는 작업이 돈을 쓰지 않게 **앱을 켜기 전에** 아래 조회의 결과가 0행인지 본다.

```sql
SELECT job_id, job_type, job_status, created_at FROM llm_job
WHERE job_status NOT IN ('completed', 'failed', 'cancelled') LIMIT 20;
```

행이 있으면 앱을 켜지 않고, 어떤 작업인지 확인한 뒤 취소할지 정한다. 실패하거나 취소된 작업은 다시 시작하지 않는다.

## 4. 앱을 켜서 마이그레이션 적용

앱을 켜면 Flyway가 V49~V52를 적용한다. 사본에서는 약 9초가 걸렸다. 대부분 V52의 검색 색인을 만드는 시간이다.

```sql
SELECT version, success FROM flyway_schema_history ORDER BY installed_rank DESC LIMIT 4;
```

실패하면 앱을 끄고 원인을 본다. 되돌릴 때는 2단계의 백업을 새 DB에 복원해 확인한 다음 바꾼다.

## 5. 승인하고 제작

1. 관리자 화면의 도메인에서 Domain Build를 열고 구축을 시작한다. 색인된 문서는 다시 수집하지 않고 바로 승인 화면이 나온다.
2. 모델을 `gemini-3.5-flash-lite`로 고른다.
3. Kubernetes는 제외할 문서 폴더에 `/docs/reference/kubernetes-api/`와 `/docs/reference/kubectl/`을 적는다.
4. Spring에서 예전 질문이 있는 656개도 만들려면 "예전에 만든 질문이 있는 청크"를 `새로 만들기`로 바꾼다. 예전 질문은 지우지 않는다. 새 메모리와 중복 검사에는 이번 구축들의 질문만 들어간다.
5. 다시 계산을 누르고, 청크 수와 예상 금액, 오늘 남은 한도를 확인한 뒤 승인한다. 화면의 예상 금액은 실제의 두 배 가까이 된다.

첫 구축은 최대 100개, 다음부터는 최대 1,000개다. 그래서 Kubernetes는 100개, 1,000개, 587개로 세 번 승인한다. 첫 100개가 끝나면 통과한 질문과 실제 금액을 보고 계속할지 정한다. 제외한 폴더와 예전 질문 설정은 다음 구축에 이어진다.

메모리는 구축마다 따로 만들어지고 채팅 설정은 저절로 바뀌지 않는다. 평가와 채팅에는 이번 구축들의 게이팅 배치만 명시해서 쓴다.

## 6. 비용 한도와 중단

- **하루 한도:** 부르기 전에 그 호출의 최대 비용을 더해 보고, 한도를 넘으면 부르지 않고 멈춘다. 작업은 `llm_daily_limit_reached`로 실패하고 저절로 다시 시작하지 않는다. 한도를 $0.05로 두고 확인했다($0.041에서 멈춤).
- **한도는 하루 기준이다.** 서울 시각 자정이 지나면 다시 0부터 센다. 한도를 8로 두어도 밤을 넘기면 이틀 치를 합쳐 8달러보다 많이 쓸 수 있으니, 자정 전에 끝나게 시작한다. 채팅과 다른 도메인의 비용도 같은 한도에 들어간다.
- **호출 수 상한:** 승인한 예상 호출의 1.2배에서 멈춘다. 같은 작업을 이어서 해도 앞서 쓴 호출을 합쳐 센다.
- **한도에서 멈춘 뒤:** 한도를 올려 앱을 다시 켜거나 자정을 넘긴 뒤 화면에서 다시 시도를 누른다. 저장된 청크는 건너뛴다.
- **앱을 껐거나 꺼졌을 때:** 앱을 다시 켜면 승인한 작업이 저절로 이어진다. 다시 부르는 것은 많아야 만들던 청크 하나다. 이어서 하고 싶지 않으면 끄기 전에 화면에서 취소한다.
- **앱만 비정상 종료됐을 때:** 작업을 하던 Python 프로세스는 남아 계속 돈다. 이때 앱을 바로 켜면 같은 작업이 둘이 된다. 아래 명령에 나오는 것이 없을 때 켠다.

```powershell
Get-CimInstance Win32_Process -Filter "Name='python.exe'" | Where-Object CommandLine -match 'cli.py' | Select-Object ProcessId, CommandLine
```

- 채점을 시작할 때마다 도메인의 모든 청크를 새로 임베딩해 몇 분 동안 호출 수가 늘지 않는다. 멈춘 것이 아니다.

## 7. 끝난 뒤

- 화면에서 구축 상태가 완료인지, 통과한 질문 수와 실제 비용을 확인한다.
- 비용 한도를 평소 값으로 되돌리고 앱을 다시 켠다.
- 게이팅 배치 ID, 모델, 프롬프트 버전, 통과 수를 진행 기록에 남긴다.
- 검색 검사에서 떨어진 질문도 점수, 이유, 순위(`synthetic_query_gating_result.stage_payload_json`의 `search_rank`)와 함께 남는다. 이 기록으로 검색 검사가 어려운 질문을 얼마나 버렸는지 모델을 다시 부르지 않고 볼 수 있다.
