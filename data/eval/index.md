# index.md

## Directory Overview
`data/eval/`은 평가 데이터셋 JSONL 파일을 보관합니다. 이 프로젝트의 평가 데이터는 단순 QA가 아니라 문서와 chunk grounding을 포함하는 retrieval-aware 데이터셋입니다.

## Structure
- `README.md`: 평가 데이터셋 파일 개요
- `kubernetes_ko_grounded_360_v1.jsonl`: Kubernetes 한국어 질문 360문항(연습용 60, 시험용 300). 원문 구절과 등급 포함
- `kubernetes_ko_grounded_360_v1.manifest.json`: 위 파일의 해시, 기준 코퍼스 해시, 비슷한 문항 표시
- `kubernetes_ko_no_answer_20_v1.jsonl`: Kubernetes 문서에 답이 없는 질문 20문항. 검색 점수에는 쓰지 않음
- `spring_ko_grounded_360_v1.jsonl`: Spring 한국어 질문 360문항(연습용 60, 시험용 300). Framework, Security, Boot, Data의 원문 구절과 등급 포함
- `spring_ko_grounded_360_v1.manifest.json`: 위 파일의 해시, 기준 코퍼스 해시, 비슷한 문항 표시
- `*_ko_grounded_360_v1.labels_v2.json`: 연습용 문항에서 나중에 채점한 정답(버전 v2). 문항 파일은 그대로이고, 비교할 때 `--labels`로 더함
- `spring_ko_no_answer_20_v1.jsonl`: Spring 문서에 답이 없는 질문 20문항. 검색 점수에는 쓰지 않음

## Responsibilities
- RAG retrieval/answer 평가 입력을 JSONL artifact로 보존합니다.
- 각 sample의 `expected_doc_ids`와 `expected_chunk_ids`를 유지해 retrieval 평가를 재현 가능하게 합니다.
- 언어별 paired dataset을 분리 저장해 같은 근거 문서에서 한글/영어 사용자 질의 성능을 비교할 수 있게 합니다.

## Notes
- 새 평가 데이터셋을 추가할 때는 DB `eval_dataset`, `eval_samples`, `eval_dataset_item` 등록 방식과 JSONL 구조가 일치해야 합니다.
