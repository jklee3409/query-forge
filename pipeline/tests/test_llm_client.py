from __future__ import annotations

import json
import os
import unittest
from unittest.mock import patch

import requests

from pipeline.common import llm_client
from pipeline.common.llm_client import LlmCallBlockedError, LlmUsage


class _FakeResponse:
    def __init__(
        self,
        *,
        status_code: int,
        body: dict | None = None,
        text: str | None = None,
        headers: dict[str, str] | None = None,
    ) -> None:
        self.status_code = status_code
        self._body = body
        self.headers = headers or {}
        if text is None and body is not None:
            text = json.dumps(body, ensure_ascii=False)
        self.text = text or ""
        self.content = self.text.encode("utf-8") if self.text else b""

    def json(self) -> dict:
        if self._body is None:
            raise ValueError("body is not json")
        return self._body

    def raise_for_status(self) -> None:
        if self.status_code >= 400:
            raise requests.HTTPError(f"HTTP {self.status_code}", response=self)


def _openai_success(payload: dict) -> _FakeResponse:
    return _FakeResponse(
        status_code=200,
        body={"choices": [{"message": {"content": json.dumps(payload, ensure_ascii=False)}}]},
    )


def _gemini_success(payload: dict) -> _FakeResponse:
    return _FakeResponse(
        status_code=200,
        body={"candidates": [{"content": {"parts": [{"text": json.dumps(payload, ensure_ascii=False)}]}}]},
    )


def _config(
    *,
    provider: str = "openai",
    model: str = "gpt-4o-mini",
    base_url: str = "https://api.openai.com/v1",
    api_key: str = "test-key",
    max_retries: int = 0,
    fallback_models: tuple[str, ...] = (),
    thinking_budget: int | None = 0,
) -> llm_client.LlmStageConfig:
    return llm_client.LlmStageConfig(
        provider=provider,
        base_url=base_url,
        api_key=api_key,
        model=model,
        temperature=0.2,
        max_tokens=128,
        timeout_seconds=5.0,
        min_interval_seconds=0.0,
        tokens_per_minute=0,
        requests_per_day=0,
        chars_per_token=2.2,
        max_retries=max_retries,
        backoff_initial_seconds=0.1,
        backoff_max_seconds=0.2,
        backoff_multiplier=2.0,
        backoff_jitter_ratio=0.0,
        fallback_models=fallback_models,
        thinking_budget=thinking_budget,
        concurrency_limit=2,
    )


class LlmClientTest(unittest.TestCase):
    def setUp(self) -> None:
        patcher = patch("pipeline.common.llm_client.usage_ledger")
        self.ledger = patcher.start().return_value
        self.addCleanup(patcher.stop)

    @patch("pipeline.common.llm_client.requests.post")
    def test_blocked_call_reaches_neither_the_model_nor_its_fallback(self, mock_post) -> None:
        self.ledger.reserve.side_effect = LlmCallBlockedError("llm_daily_limit_reached", "limit")
        client = llm_client.LlmClient(_config(max_retries=2, fallback_models=("gpt-4.1-mini",)))

        with self.assertRaisesRegex(LlmCallBlockedError, r"\[category=llm_daily_limit_reached\]"):
            client.chat_json(system_prompt="s", user_prompt="u")

        self.assertEqual(self.ledger.reserve.call_count, 1)
        mock_post.assert_not_called()

    @patch("pipeline.common.llm_client.time.sleep", return_value=None)
    @patch("pipeline.common.llm_client.requests.post")
    def test_every_attempt_is_reserved_and_settled(self, mock_post, _mock_sleep) -> None:
        success = _openai_success({"ok": True})
        success._body["usage"] = {"prompt_tokens": 11, "completion_tokens": 7, "total_tokens": 18}
        mock_post.side_effect = [_FakeResponse(status_code=503, text="busy"), requests.Timeout("slow"), success]

        llm_client.LlmClient(_config(max_retries=2)).chat_json(
            system_prompt="s", user_prompt="u", request_purpose="generate_query"
        )

        self.assertEqual(self.ledger.reserve.call_count, 3)
        reserved = self.ledger.reserve.call_args.kwargs
        self.assertEqual((reserved["purpose"], reserved["model"], reserved["output_tokens"]),
                         ("generate_query", "gpt-4o-mini", 128))
        self.assertEqual(
            [call.kwargs for call in self.ledger.settle.call_args_list],
            [
                {"succeeded": False, "http_status": 503, "billed": False},
                {"succeeded": False},
                {"succeeded": True, "usage": LlmUsage(11, 7)},
            ],
        )

    @patch("pipeline.common.llm_client.requests.post")
    def test_rejected_request_names_its_category_without_the_url(self, mock_post) -> None:
        for status in (401, 402, 403):
            with self.subTest(status=status):
                mock_post.reset_mock()
                mock_post.return_value = _FakeResponse(status_code=status, text="no credit")
                client = llm_client.LlmClient(_config(max_retries=4, fallback_models=("gpt-4.1-mini",)))

                with self.assertRaises(llm_client.LlmRequestRejectedError) as raised:
                    client.chat_json(system_prompt="s", user_prompt="u")

                self.assertIn(f"[category=llm_request_rejected status={status}]", str(raised.exception))
                self.assertNotIn("http", str(raised.exception).lower())
                self.assertEqual(mock_post.call_count, 1)

    @patch("pipeline.common.llm_client.requests.post")
    def test_rejected_request_names_the_reason_without_the_provider_message(self, mock_post) -> None:
        bodies = {
            "FREE_TIER_VERIFICATION_REQUIRED": {
                "code": 403,
                "status": "PERMISSION_DENIED",
                "message": "FREE_TIER_VERIFICATION_REQUIRED: Project 1 must be verified. key=AIzaFakeKey",
            },
            "API_KEY_INVALID": {
                "code": 400,
                "status": "INVALID_ARGUMENT",
                "message": "API key not valid: AIzaFakeKey",
                "details": [{"reason": "API_KEY_INVALID", "domain": "googleapis.com"}],
            },
            "PERMISSION_DENIED": {"code": 403, "status": "PERMISSION_DENIED", "message": "no access for AIzaFakeKey"},
        }
        for reason, error in bodies.items():
            with self.subTest(reason=reason):
                mock_post.return_value = _FakeResponse(status_code=error["code"], body={"error": error})

                with self.assertRaises(llm_client.LlmRequestRejectedError) as raised:
                    llm_client.LlmClient(_config()).chat_json(system_prompt="s", user_prompt="u")

                self.assertIn(f"status={error['code']} reason={reason}]", str(raised.exception))
                self.assertNotIn("AIza", str(raised.exception))

    @patch("pipeline.common.llm_client.time.sleep", return_value=None)
    @patch("pipeline.common.llm_client.requests.post")
    def test_waits_as_long_as_gemini_asks_when_the_minute_quota_is_used_up(self, mock_post, mock_sleep) -> None:
        error = {
            "code": 429,
            "status": "RESOURCE_EXHAUSTED",
            "message": "You exceeded your current quota. Please retry in 37.4s.",
            "details": [
                {"violations": [{"quotaId": "GenerateRequestsPerMinutePerProjectPerModel-FreeTier"}]},
                {"@type": "type.googleapis.com/google.rpc.RetryInfo", "retryDelay": "37s"},
            ],
        }
        for limited in ({"error": error}, {"error": {**error, "message": "quota"}}):
            with self.subTest(message=limited["error"]["message"]):
                mock_sleep.reset_mock()
                mock_post.side_effect = [_FakeResponse(status_code=429, body=limited), _openai_success({"ok": True})]

                llm_client.LlmClient(_config(max_retries=1)).chat_json(system_prompt="s", user_prompt="u")

                self.assertGreaterEqual(mock_sleep.call_args.args[0], 37.0)

    @patch("pipeline.common.llm_client.time.sleep", return_value=None)
    @patch("pipeline.common.llm_client.requests.post")
    def test_stops_when_the_daily_quota_is_used_up_or_the_wait_is_too_long(self, mock_post, mock_sleep) -> None:
        responses = (
            {"details": [{"violations": [{"quotaId": "GenerateRequestsPerDayPerProjectPerModel-FreeTier"}]}]},
            {"details": [{"retryDelay": "3600s"}]},
        )
        for error in responses:
            with self.subTest(error=error):
                mock_post.reset_mock()
                body = {"error": {"code": 429, "status": "RESOURCE_EXHAUSTED", "message": "quota", **error}}
                mock_post.return_value = _FakeResponse(status_code=429, body=body)
                client = llm_client.LlmClient(_config(max_retries=4, fallback_models=("gpt-4.1-mini",)))

                with self.assertRaisesRegex(
                    llm_client.LlmProviderQuotaReachedError, r"\[category=llm_provider_quota_reached status=429"
                ):
                    client.chat_json(system_prompt="s", user_prompt="u")

                self.assertEqual(mock_post.call_count, 1)
                mock_sleep.assert_not_called()

    @patch("pipeline.common.llm_client.requests.post")
    def test_thinking_is_turned_off_the_way_each_model_accepts(self, mock_post) -> None:
        for model, expected in (
            ("gemini-2.5-flash-lite", {"thinkingBudget": 0}),
            ("gemini-3.5-flash-lite", None),
            ("gemma-4-31b-it", {"thinkingLevel": "minimal"}),
        ):
            with self.subTest(model=model):
                mock_post.return_value = _gemini_success({"ok": True})

                answer = llm_client.LlmClient(_config(provider="gemini-native", model=model)).chat_json(
                    system_prompt="s", user_prompt="u"
                )

                config = mock_post.call_args.kwargs["json"]["generationConfig"]
                self.assertEqual(config.get("thinkingConfig"), expected)
                self.assertEqual(answer["_llm_meta"]["thinking_budget"], (expected or {}).get("thinkingBudget"))

    @patch("pipeline.common.llm_client.requests.post")
    def test_normal_json_response(self, mock_post) -> None:
        mock_post.return_value = _openai_success({"query_ko": "빈 생성 테스트는 어떻게 하나요?"})
        client = llm_client.LlmClient(_config())
        schema = {
            "type": "object",
            "required": ["query_ko"],
            "properties": {"query_ko": {"type": "string"}},
            "additionalProperties": True,
        }

        response = client.chat_json(
            system_prompt="system",
            user_prompt='{"input":"x"}',
            response_schema=schema,
            request_purpose="test",
            trace_id="trace-1",
        )

        self.assertEqual(response["query_ko"], "빈 생성 테스트는 어떻게 하나요?")
        self.assertFalse(response["_llm_meta"]["fallback_used"])
        call_json = mock_post.call_args.kwargs["json"]
        self.assertEqual(call_json.get("response_format", {}).get("type"), "json_object")

    @patch("pipeline.common.llm_client.requests.post")
    def test_usage_metadata_is_persisted_in_llm_meta(self, mock_post) -> None:
        mock_post.return_value = _FakeResponse(
            status_code=200,
            body={
                "choices": [{"message": {"content": json.dumps({"query_ko": "usage"}, ensure_ascii=False)}}],
                "usage": {"prompt_tokens": 7, "completion_tokens": 5, "total_tokens": 12},
            },
        )
        client = llm_client.LlmClient(_config())

        response = client.chat_json(system_prompt="system", user_prompt="{}", response_schema=None)

        self.assertEqual(
            response["_llm_meta"]["usage"],
            {"prompt_tokens": 7, "completion_tokens": 5, "total_tokens": 12},
        )

    @patch("pipeline.common.llm_client.requests.post")
    def test_json_field_missing(self, mock_post) -> None:
        mock_post.return_value = _openai_success({"wrong_field": "value"})
        client = llm_client.LlmClient(_config(max_retries=0))
        schema = {
            "type": "object",
            "required": ["query_ko"],
            "properties": {"query_ko": {"type": "string"}},
            "additionalProperties": True,
        }

        with self.assertRaises(RuntimeError):
            client.chat_json(system_prompt="s", user_prompt="u", response_schema=schema)

    @patch("pipeline.common.llm_client.requests.post")
    def test_empty_response(self, mock_post) -> None:
        mock_post.return_value = _FakeResponse(
            status_code=200,
            body={"choices": [{"message": {"content": ""}}]},
        )
        client = llm_client.LlmClient(_config(max_retries=0))

        with self.assertRaises(RuntimeError):
            client.chat_json(system_prompt="s", user_prompt="u")

    @patch("pipeline.common.llm_client.time.sleep", return_value=None)
    @patch("pipeline.common.llm_client.requests.post")
    def test_retry_503_then_success(self, mock_post, _mock_sleep) -> None:
        mock_post.side_effect = [
            _FakeResponse(status_code=503, text="UNAVAILABLE"),
            _openai_success({"query_ko": "정상"}),
        ]
        client = llm_client.LlmClient(_config(max_retries=1))
        schema = {
            "type": "object",
            "required": ["query_ko"],
            "properties": {"query_ko": {"type": "string"}},
            "additionalProperties": True,
        }

        response = client.chat_json(system_prompt="s", user_prompt="u", response_schema=schema)

        self.assertEqual(response["query_ko"], "정상")
        self.assertEqual(mock_post.call_count, 2)

    @patch("pipeline.common.llm_client.time.sleep", return_value=None)
    @patch("pipeline.common.llm_client.requests.post")
    def test_retry_503_exhausted_then_fallback_success(self, mock_post, _mock_sleep) -> None:
        mock_post.side_effect = [
            _FakeResponse(status_code=503, text="UNAVAILABLE"),
            _FakeResponse(status_code=503, text="UNAVAILABLE"),
            _openai_success({"query_ko": "fallback 성공"}),
        ]
        with patch.dict(os.environ, {"OPENAI_API_KEY": "openai-key"}, clear=False):
            client = llm_client.LlmClient(
                _config(
                    provider="gemini",
                    model="gemini-2.5-flash",
                    base_url="https://generativelanguage.googleapis.com/v1beta",
                    api_key="gemini-key",
                    max_retries=1,
                    fallback_models=("openai:gpt-4o-mini",),
                )
            )
            schema = {
                "type": "object",
                "required": ["query_ko"],
                "properties": {"query_ko": {"type": "string"}},
                "additionalProperties": True,
            }

            response = client.chat_json(system_prompt="s", user_prompt="u", response_schema=schema)

        self.assertEqual(response["query_ko"], "fallback 성공")
        self.assertTrue(response["_llm_meta"]["fallback_used"])
        self.assertEqual(response["_llm_meta"]["provider"], "openai")

    def test_gemini_default_fallback_is_fixed_to_flash_lite(self) -> None:
        self.assertEqual(
            llm_client._default_fallback_models("gemini", "gemini-2.5-flash-lite"),
            ("gemini-2.5-flash-lite",),
        )
        self.assertEqual(
            llm_client._default_fallback_models("gemini-native", "gemini-2.5-flash"),
            ("gemini-2.5-flash-lite",),
        )

    def test_same_gemini_fallback_model_is_not_called_as_fallback(self) -> None:
        client = llm_client.LlmClient(
            _config(
                provider="gemini",
                model="gemini-2.5-flash-lite",
                base_url="https://generativelanguage.googleapis.com/v1beta",
                api_key="gemini-key",
                fallback_models=("gemini-2.5-flash-lite",),
            )
        )

        self.assertEqual(client._resolve_fallback_targets(), [])

    @patch("pipeline.common.llm_client.requests.post")
    def test_gemini_key_is_sent_in_a_header_and_not_in_the_url(self, mock_post) -> None:
        mock_post.return_value = _gemini_success({"query_ko": "질의"})
        client = llm_client.LlmClient(
            _config(
                provider="gemini",
                model="gemini-2.5-flash-lite",
                base_url="https://generativelanguage.googleapis.com/v1beta",
                api_key="gemini-key",
            )
        )

        client.chat_json(system_prompt="s", user_prompt="u")

        call = mock_post.call_args
        self.assertEqual(call.kwargs["headers"]["x-goog-api-key"], "gemini-key")
        self.assertNotIn("params", call.kwargs)
        self.assertNotIn("gemini-key", call.args[0])

    @patch("pipeline.common.llm_client.requests.post")
    def test_http_400_fail_fast(self, mock_post) -> None:
        mock_post.return_value = _FakeResponse(status_code=400, text="bad request")
        client = llm_client.LlmClient(_config(max_retries=4))

        with self.assertRaises(requests.HTTPError):
            client.chat_json(system_prompt="s", user_prompt="u")
        self.assertEqual(mock_post.call_count, 1)

    @patch("pipeline.common.llm_client.requests.post")
    def test_malformed_json_fallback_parse_failure(self, mock_post) -> None:
        mock_post.return_value = _FakeResponse(
            status_code=200,
            body={"choices": [{"message": {"content": "```json\n{bad json}\n```"}}]},
        )
        client = llm_client.LlmClient(_config(max_retries=0))

        with self.assertRaises(RuntimeError):
            client.chat_json(system_prompt="s", user_prompt="u")

    @patch("pipeline.common.llm_client.requests.post")
    def test_gemini_structured_output_accepts_markdown_fenced_json(self, mock_post) -> None:
        mock_post.return_value = _FakeResponse(
            status_code=200,
            body={
                "candidates": [
                    {
                        "finishReason": "STOP",
                        "content": {"parts": [{"text": "```json\n{\"query_ko\":\"fenced\"}\n```"}]},
                    }
                ]
            },
        )
        client = llm_client.LlmClient(
            _config(
                provider="gemini-native",
                model="gemini-2.5-flash",
                base_url="https://generativelanguage.googleapis.com/v1beta",
                api_key="gemini-key",
                max_retries=0,
            )
        )
        schema = {
            "type": "object",
            "required": ["query_ko"],
            "properties": {"query_ko": {"type": "string"}},
            "additionalProperties": True,
        }

        response = client.chat_json(system_prompt="s", user_prompt="u", response_schema=schema)
        self.assertEqual(response["query_ko"], "fenced")

    @patch("pipeline.common.llm_client.requests.post")
    def test_missing_required_key_failure_category_logged(self, mock_post) -> None:
        mock_post.return_value = _openai_success({"wrong_field": "value"})
        client = llm_client.LlmClient(_config(max_retries=0))
        schema = {
            "type": "object",
            "required": ["query_ko"],
            "properties": {"query_ko": {"type": "string"}},
            "additionalProperties": True,
        }

        with self.assertLogs("pipeline.common.llm_client", level="WARNING") as logs:
            with self.assertRaises(RuntimeError):
                client.chat_json(system_prompt="s", user_prompt="u", response_schema=schema)

        self.assertTrue(any("category=missing_required_key" in line for line in logs.output))

    @patch("pipeline.common.llm_client.requests.post")
    def test_retryable_error_message_includes_failure_category(self, mock_post) -> None:
        mock_post.return_value = _openai_success({"wrong_field": "value"})
        client = llm_client.LlmClient(_config(max_retries=0))
        schema = {
            "type": "object",
            "required": ["query_ko"],
            "properties": {"query_ko": {"type": "string"}},
            "additionalProperties": True,
        }

        with self.assertRaises(RuntimeError) as ctx:
            client.chat_json(system_prompt="s", user_prompt="u", response_schema=schema)

        self.assertIsNotNone(ctx.exception.__cause__)
        self.assertIn("category=missing_required_key", str(ctx.exception.__cause__))

    @patch("pipeline.common.llm_client.requests.post")
    def test_gemini_safety_block_failure_category_logged(self, mock_post) -> None:
        mock_post.return_value = _FakeResponse(
            status_code=200,
            body={"promptFeedback": {"blockReason": "SAFETY"}},
        )
        client = llm_client.LlmClient(
            _config(
                provider="gemini-native",
                model="gemini-2.5-flash",
                base_url="https://generativelanguage.googleapis.com/v1beta",
                api_key="gemini-key",
                max_retries=0,
            )
        )

        with self.assertLogs("pipeline.common.llm_client", level="WARNING") as logs:
            with self.assertRaises(RuntimeError):
                client.chat_json(system_prompt="s", user_prompt="u")

        self.assertTrue(any("category=response_blocked" in line for line in logs.output))

    @patch("pipeline.common.llm_client.requests.post")
    def test_gemini_max_tokens_truncated_failure_category_logged(self, mock_post) -> None:
        mock_post.return_value = _FakeResponse(
            status_code=200,
            body={
                "candidates": [
                    {
                        "finishReason": "MAX_TOKENS",
                        "content": {"parts": [{"text": "{\"query_ko\": \"truncated\""}]},
                    }
                ]
            },
        )
        client = llm_client.LlmClient(
            _config(
                provider="gemini-native",
                model="gemini-2.5-flash",
                base_url="https://generativelanguage.googleapis.com/v1beta",
                api_key="gemini-key",
                max_retries=0,
            )
        )
        schema = {
            "type": "object",
            "required": ["query_ko"],
            "properties": {"query_ko": {"type": "string"}},
            "additionalProperties": True,
        }

        with self.assertLogs("pipeline.common.llm_client", level="WARNING") as logs:
            with self.assertRaises(RuntimeError):
                client.chat_json(system_prompt="s", user_prompt="u", response_schema=schema)

        self.assertTrue(any("category=max_tokens_truncated" in line for line in logs.output))

    @patch("pipeline.common.llm_client.requests.post")
    def test_structured_output_mapping_with_gemini_native(self, mock_post) -> None:
        mock_post.return_value = _gemini_success({"query_ko": "구조화 출력"})
        client = llm_client.LlmClient(
            _config(
                provider="gemini",
                model="gemini-2.5-flash",
                base_url="https://generativelanguage.googleapis.com/v1beta",
                api_key="gemini-key",
                max_retries=0,
                thinking_budget=0,
            )
        )
        schema = {
            "type": "object",
            "required": ["query_ko"],
            "properties": {"query_ko": {"type": "string"}},
            "additionalProperties": True,
        }

        response = client.chat_json(
            system_prompt="s",
            user_prompt="u",
            response_schema=schema,
            request_purpose="structured_output_test",
            trace_id="trace-structured",
        )

        self.assertEqual(response["query_ko"], "구조화 출력")
        call_json = mock_post.call_args.kwargs["json"]
        generation_config = call_json["generationConfig"]
        self.assertEqual(generation_config.get("responseMimeType"), "application/json")
        self.assertIn("responseSchema", generation_config)
        self.assertNotIn("additionalProperties", json.dumps(generation_config["responseSchema"]))
        self.assertEqual(generation_config.get("thinkingConfig", {}).get("thinkingBudget"), 0)

    @patch("pipeline.common.llm_client.requests.post")
    def test_gemini_malformed_response_parts_missing(self, mock_post) -> None:
        mock_post.return_value = _FakeResponse(
            status_code=200,
            body={"candidates": [{"content": {}}]},
        )
        client = llm_client.LlmClient(
            _config(
                provider="gemini-native",
                model="gemini-2.5-flash",
                base_url="https://generativelanguage.googleapis.com/v1beta",
                api_key="gemini-key",
                max_retries=0,
            )
        )

        with self.assertRaises(RuntimeError):
            client.chat_json(system_prompt="s", user_prompt="u")

    def test_capability_exposed(self) -> None:
        gemini_client = llm_client.LlmClient(
            _config(
                provider="gemini-native",
                model="gemini-2.5-flash",
                base_url="https://generativelanguage.googleapis.com/v1beta",
                api_key="gemini-key",
            )
        )
        openai_client = llm_client.LlmClient(_config(provider="openai"))
        gemini_capability = gemini_client.capability()
        openai_capability = openai_client.capability()

        self.assertTrue(gemini_capability.supportsStructuredOutput)
        self.assertTrue(gemini_capability.supportsThinkingBudget)
        self.assertFalse(openai_capability.supportsResponseSchema)
        self.assertTrue(openai_capability.supportsJsonMode)


if __name__ == "__main__":
    unittest.main()
