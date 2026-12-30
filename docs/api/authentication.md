# 인증

사람은 관리자 계정으로 로그인하고, MCP 클라이언트와 Python 파이프라인은 고정된 접근 토큰을 보냅니다. 토큰 하나는 정해진 주소 하나만 열 수 있습니다. 구현은 `backend/src/main/java/io/queryforge/backend/common/security/`에 있습니다.

| 호출하는 쪽 | 여는 주소 | 인증 | 환경 변수 | 값이 없을 때 |
| --- | --- | --- | --- | --- |
| 브라우저 화면 | `/api/**` 전체. 채팅도 포함 | 로그인 세션과 CSRF 토큰 | `QUERY_FORGE_ADMIN_USERNAME`(비우면 `admin`), `QUERY_FORGE_ADMIN_PASSWORD` | 로그인할 수 없고 API가 잠긴다 |
| MCP 클라이언트 | `/mcp`. 구축의 승인은 할 수 없다 | `Authorization: Bearer <토큰>` | `QUERY_FORGE_MCP_TOKEN` | `/mcp`가 모든 요청을 거부한다 |
| Python 파이프라인 | `/api/rag/eval/retrieval` | `Authorization: Bearer <토큰>` | `QUERY_FORGE_PIPELINE_TOKEN` | backend가 시작할 때마다 만들어, 자신이 실행하는 작업에 넘긴다 |

환경 변수가 없으면 저장소의 `.env`에서 같은 이름을 찾습니다. backend는 시작할 때 한 번만 읽으므로 값을 바꾸면 다시 시작해야 합니다. 비밀번호와 MCP 토큰이 없으면 시작 로그에 넣어야 할 변수 이름이 나옵니다. 비밀번호는 bcrypt 해시로 바꿔 메모리에만 둡니다.

로그인 없이 열리는 것은 화면 파일(`/`, `/admin/**`, `/react/**`), `GET /api/auth/session`, `GET /actuator/health`뿐입니다. 화면 파일에는 데이터가 없습니다.

## 로그인 API

| 요청 | 동작 |
| --- | --- |
| `GET /api/auth/session` | `authenticated`, `username`, `loginConfigured`를 돌려준다. `XSRF-TOKEN` 쿠키도 이때 받는다 |
| `POST /api/auth/login` | `application/x-www-form-urlencoded`의 `username`, `password`. 성공하면 204 |
| `POST /api/auth/logout` | 세션을 끝낸다. 204 |

세션은 12시간 동안 요청이 없으면 끝나고, backend를 다시 시작해도 끝납니다. GET이 아닌 요청은 `XSRF-TOKEN` 쿠키의 값을 `X-XSRF-TOKEN` 헤더에 함께 보내야 합니다. 로그인하거나 로그아웃하면 쿠키가 바뀌므로 `GET /api/auth/session`을 다시 부릅니다.

`curl`로 관리 API를 부르는 예시입니다. 비밀번호는 명령 기록에 남지 않도록 입력받아 넘깁니다.

```bash
curl -s -c cookies.txt http://localhost:8080/api/auth/session
read -rs -p "Password: " QF_PASSWORD
printf %s "$QF_PASSWORD" | curl -s -b cookies.txt -c cookies.txt \
  -H "X-XSRF-TOKEN: $(awk '$6=="XSRF-TOKEN"{print $7}' cookies.txt)" \
  --data username=admin --data-urlencode password@- http://localhost:8080/api/auth/login
curl -s -b cookies.txt http://localhost:8080/api/admin/domains
```

`cookies.txt`로 로그인 상태가 유지되므로 다 쓰면 지웁니다.

## 오류

모두 `ProblemDetail` 형식이며 `code`로 구분합니다.

| 상태 | `code` | 뜻 |
| --- | --- | --- |
| 401 | `LOGIN_REQUIRED` | 로그인하지 않았거나 세션이 끝났다 |
| 401 | `LOGIN_FAILED` | 아이디 또는 비밀번호가 맞지 않는다 |
| 503 | `LOGIN_NOT_CONFIGURED` | 관리자 비밀번호가 설정되지 않았다 |
| 401 | `ACCESS_TOKEN_REQUIRED` | `/mcp`나 평가 API의 접근 토큰이 없거나 맞지 않는다 |
| 403 | `REQUEST_FORBIDDEN` | 로그인했지만 CSRF 토큰이 없거나 맞지 않는다 |

## 평가 명령을 직접 실행할 때

Admin 화면에서 시작한 평가는 설정이 필요 없습니다. `eval-retrieval`을 셸에서 직접 실행하면 backend와 셸 양쪽에 같은 `QUERY_FORGE_PIPELINE_TOKEN`을 넣습니다. 파이프라인은 `.env`를 읽지 않습니다.

## 한계

- 계정은 하나이고 권한을 나누지 않습니다. 로그인 실패 횟수도 제한하지 않습니다.
- HTTPS를 쓰지 않으므로 기본 주소인 `127.0.0.1`에서 쓰는 것을 전제로 합니다.
