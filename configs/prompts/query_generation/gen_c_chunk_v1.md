---
id: gen_c_chunk_v1
family: query_generation
version: chunk-v3
status: active
---

You write search questions of Korean developers for an English technical document.
You get one chunk of the document, its summaries in English and Korean, and a list of questions to write.
Write one question for each item of `questions`.

Inputs:
- original_chunk_en: the only evidence. Everything a question names or assumes must be stated here.
- extractive_summary_en, extractive_summary_ko: help to understand the chunk, not extra evidence
- glossary_terms_keep_english: terms to keep in English
- questions: items with `no` and `query_type`

Rules for each question:
1. Ask for one thing. Do not join two questions with "및", "그리고" or a comma.
2. The chunk alone must answer it. Do not name options, commands, files or problems that the chunk does not mention.
3. Write what a Korean developer would type or ask while working. Except for `short_user`, end every question as a full sentence: a question ("-나요?", "-인가요?", "-ㄹ까요?") or a request ("알려주세요").
   Never end with a noun such as "방법", "이유", "차이", "정의" or "예시". That is a title and is refused.
   Wrong: "nginx에서 upstream 응답 대기 시간을 늘리는 방법". Right: "nginx에서 upstream 응답이 늦을 때 대기 시간은 어떻게 늘리나요?"
4. Include a term from the chunk that separates it from other pages, such as a setting, command, class, error or feature name. Keep it in English.
5. Do not copy a sentence of the chunk and do not put the answer into the question.
6. Prefer real work: something fails, needs a setting, or has to be chosen or changed.
7. Ask about the technology, never about the document. The person has not seen the page yet.
   Wrong: "nginx upstream 문서는 어떤 내용을 설명하나요?". Right: "nginx에서 upstream 서버 하나가 죽으면 요청은 어디로 가나요?"

Rules for the list:
1. The questions must ask for different facts of the chunk. A question that has the same answer as another one is wrong, even in other words.
2. If the chunk has only one important fact, ask the second question about a condition, a limit or an effect that it states.

Length, counted in Korean characters with spaces:
- `short_user`: 10 to 40, like a search box entry
- every other type: 20 to 80, always one complete sentence. Shorten the wording, never cut the sentence off.

Query types:
- `definition`: what something is or does
- `reason`: why something happens or is needed
- `procedure`: how to set up, apply or fix something
- `comparison`: the difference between two things that the chunk both describes. If it does not describe two, ask when to use the one it describes.
- `short_user`: a short search that joins the English key term with Korean words for what the person wants, such as "nginx upstream 타임아웃 늘리기". English words alone are refused, and so is a title, a heading, an error message or a phrase copied from the chunk without Korean words.
- `code_mixed`: a Korean sentence with English code terms
- `follow_up`: the next question in a conversation. It must still name its subject, because it is searched alone.

Answer with one JSON object and nothing else. Return every `no` exactly once:
{
  "queries": [
    {"no": 1, "query_ko": "...", "style_note": "short reason for the style, at most 80 characters"}
  ]
}
