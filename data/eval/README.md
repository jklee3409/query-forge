# Eval Data

`data/eval/`은 RAG 평가에 사용하는 retrieval-aware JSONL 데이터셋을 보관합니다. Query-Forge의 평가 데이터는 단순 question-answer 목록이 아닙니다. 각 sample은 `target_method`, `query_language`, `user_query_ko` 또는 `user_query_en`, `expected_doc_ids`, `expected_chunk_ids`, `expected_answer_key_points`를 포함해야 하며, retrieval/rewrite/anchor/answer 평가가 같은 evidence를 기준으로 비교될 수 있어야 합니다.

## 현재 데이터셋

| 파일 | 용도 |
| --- | --- |
| `kubernetes_ko_grounded_360_v1.jsonl`, `spring_ko_grounded_360_v1.jsonl` | 검색과 답변을 평가하는 한국어 문항 |
| `kubernetes_ko_no_answer_20_v1.jsonl`, `spring_ko_no_answer_20_v1.jsonl` | 답할 수 없다고 말하는지를 보는 문항 |

2026-12-31에 이전 문항 파일을 지웠습니다. 합성 질의에서 만들었거나 검색 결과를 보며 고친 문항이 많아, 합성 질의의 효과를 공정하게 잴 수 없었습니다. 필요하면 git 이력에서 찾을 수 있습니다.

## 근거 구절을 표시한 360문항 (`*_ko_grounded_360_v1`)

LLM으로 작성하고 검증한 문항이며, 사람이 쓴 문항은 없습니다. 검증도 같은 방식으로 했으므로 사람의 판정과 얼마나 맞는지는 아직 재지 않았습니다. 연습용(`split=dev`) 60문항으로 설정을 정하고, 시험용(`split=test`) 300문항은 마지막 비교에만 씁니다. 같은 문서를 근거로 쓰는 문항은 한쪽에만 들어갑니다.

- 질문은 문서 제목과 경로만 보고 고른 주제 240개, 공개 개발자 질문의 상황 120개에서 시작했습니다. 공개 질문은 문장을 옮기지 않고 상황만 가져왔으며, 주소와 라이선스를 `metadata.origin_url`, `metadata.origin_license`에 남겼습니다.
- 질문을 먼저 쓰고 본문에서 답을 찾았습니다. 합성 질의, 메모리, 검색기 결과는 보지 않았습니다. 답이 없는 질문은 고치지 않고 버렸습니다.
- `metadata.relevance`에 원문 구절, 청크 ID, 본문 SHA-256, 등급을 담았습니다. 그 구절만으로 답이 되면 2, 일부만 답하면 1입니다. `expected_chunk_ids`에는 등급이 가장 높은 청크만 들어갑니다.
- Spring은 같은 문서가 여러 버전으로 들어 있습니다. 같은 구절이 있는 버전은 모두 정답으로 표시하고, 연습용과 시험용을 나눌 때는 주소가 같으면 한 문서로 봅니다.
- 특정 생성 전략을 겨냥하지 않으므로 `target_method`는 `A/B/C/D/E`입니다. `difficulty`는 정하지 않아 `unrated`입니다.
- 파일의 SHA-256, 기준 코퍼스의 해시, 메모리 질의나 기존 평가 문항과 거의 같은 문항의 번호는 `*.manifest.json`에 있습니다. 파일을 고치면 버전을 올립니다. 질문이나 정답이 아닌 정보의 정정은 파일을 고치지 않고 manifest의 `corrections`에 적습니다.

등록은 `python pipeline/cli.py register-question-set --manifest data/eval/<이름>.manifest.json`으로 합니다. 나중에 찾은 정답은 문항 파일에 넣지 않고 따로 정답 버전 파일로 만듭니다. Kubernetes 3문항(016, 084, 258)은 한 구절로 답이 되지 않아 등급 1만 있으며, 그중 하나를 찾으면 찾은 것으로 봅니다.

정답 버전 v2(`*.labels_v2.json`)는 연습용 120문항에서 원 질문과 메모리 없는 재작성의 상위 5개에 나온 856쌍을 채점한 것입니다. 사람이 아니라 LLM이 채점했습니다. 2점 36쌍, 1점 108쌍, 0점 712쌍이고, 1점과 2점의 근거 문장이 청크 원문에 그대로 있는지는 프로그램으로 확인했습니다. 이미 등급이 있던 86쌍을 섞어 보니 59쌍의 등급이 같았고 24쌍은 1점을 2점으로 올려, 처음보다 너그럽게 채점하는 경향이 있습니다. 다른 검색 조건이 찾은 청크는 대부분 채점하지 않았으므로, 이 버전으로 임베딩 모델이나 청크 크기의 순위를 정하면 안 됩니다.

`*_ko_no_answer_20_v1.jsonl`은 문서에 답이 없는 질문 20개입니다. 답할 수 없다고 말하는지를 보는 데만 쓰고, 검색 점수에는 넣지 않습니다. 근거가 없으므로 `eval_samples`에 등록하지 않습니다.

## Schema 원칙

`*_ko_no_answer_20_v1.jsonl`을 뺀 각 row는 answerable해야 하고, `expected_doc_ids`와 `expected_chunk_ids`는 현재 또는 대상 corpus snapshot에서 실제 근거를 가리켜야 합니다. Korean query dataset은 `query_language=ko`와 `user_query_ko`를 사용하고, English query dataset은 `query_language=en`과 `user_query_en`을 사용합니다. A/B/C/D/G는 Korean 또는 code-mixed query 조건이고, E/F는 English query 조건입니다.

## DB 등록과 해석

JSONL artifact와 runtime DB dataset은 별개일 수 있습니다. Admin RAG에서 사용하려면 파일이 `eval_dataset`, `eval_samples`, `eval_dataset_item`에 등록되어 있어야 하고, dataset key/version과 active item 순서가 기대와 맞아야 합니다. 결과를 비교할 때는 dataset 파일명만 보지 말고 DB dataset id, source domain, query language, target method, explicit gating snapshot을 함께 확인해야 합니다.
