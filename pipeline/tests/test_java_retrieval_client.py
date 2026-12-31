from __future__ import annotations

import os
import unittest
from unittest.mock import patch

import requests

from pipeline.eval import retrieval_eval
from pipeline.eval.java_retrieval_client import (
    JAVA_RETRIEVAL_BLOCKED_FORCED_MODES,
    JAVA_RETRIEVAL_ENDPOINT_PATH,
    JAVA_RETRIEVAL_SUPPORTED_FORCED_MODES,
    OFFICIAL_RETRIEVAL_EVAL_BACKEND,
    RETRIEVAL_EVAL_BACKEND_JAVA,
    RETRIEVAL_EVAL_BACKEND_LEGACY,
    JavaRetrievalClientError,
    JavaRetrievalEvalClient,
    JavaRetrievalEvalSettings,
    build_java_retrieval_client_from_config,
    build_retrieval_eval_payload,
    java_backend_enabled,
    java_retrieval_settings_from_config,
    parse_retrieval_eval_response,
    retrieval_eval_backend_policy,
)
from pipeline.eval.runtime import EvalSample, RetrievalCandidate


def _rewrite_rule(mode: str) -> dict | None:
    return None if mode == "raw_only" else {"name": "confidence_delta", "version": 1, "threshold": 0.05}


def _condition(mode: str, runtime: dict | None = None) -> dict:
    """What the Java backend reports for a request with this mode and runtimeConfig."""
    runtime = runtime or {}
    rewrite = mode != "raw_only"
    memory = rewrite and runtime.get("rewrite_memory_enabled", True)
    anchors = memory and (mode == "anchor_aware_rewrite" or bool(runtime.get("rewrite_anchor_injection_enabled")))
    return {
        "rewrite": rewrite, "memory": memory, "memoryCount": 3 if memory else 0, "anchors": anchors,
        "retrieverMode": "hybrid", "embeddingModel": "e5", "rerankerModel": "local",
        "rewriteModel": "gemini:flash" if rewrite else None,
    }


class _FakeResponse:
    def __init__(self, *, status_code: int, body: dict | None = None, text: str = "") -> None:
        self.status_code = status_code
        self._body = body
        self.text = text

    def json(self) -> dict:
        if self._body is None:
            raise ValueError("not json")
        return self._body


class _RecordingSession:
    def __init__(self, response: _FakeResponse | None = None, error: Exception | None = None) -> None:
        self.response = response
        self.error = error
        self.calls: list[dict] = []

    def post(self, url: str, *, json: dict, headers: dict, timeout: float) -> _FakeResponse:
        self.calls.append({"url": url, "json": json, "headers": headers, "timeout": timeout})
        if self.error is not None:
            raise self.error
        if self.response is None:
            raise AssertionError("response is required")
        return self.response


class _FailingJavaClient:
    def retrieve(self, **_kwargs):
        raise AssertionError("Java client should not be called")


class _RecordingJavaClient:
    def __init__(self) -> None:
        self.calls: list[dict] = []

    def retrieve(self, **kwargs):
        self.calls.append(kwargs)
        return parse_retrieval_eval_response(
            {
                "domainId": kwargs["domain_id"],
                "query": kwargs["query"],
                "finalQuery": kwargs["query"],
                "forcedMode": kwargs["forced_mode"],
                "selectedMode": kwargs["forced_mode"],
                "retrievedChunkIds": ["chunk-2", "chunk-1"],
                "retrievedDocs": [
                    {"chunkId": "chunk-2", "documentId": "doc-2", "score": 0.8},
                    {"chunkId": "chunk-1", "documentId": "doc-1", "score": 0.7},
                ],
                "llmCallCount": {
                    "rewriteCalls": 0,
                    "plannerCalls": 0,
                    "answerCalls": 0,
                    "totalCalls": 0,
                },
                "warnings": ["diagnostic warning"],
                "rewriteRule": _rewrite_rule(kwargs["forced_mode"]),
                "condition": _condition(kwargs["forced_mode"], kwargs.get("runtime_config")),
            }
        )


class JavaRetrievalClientContractTests(unittest.TestCase):
    def test_legacy_java_opt_out_flag_does_not_disable_official_java_backend(self) -> None:
        self.assertIsNotNone(
            build_java_retrieval_client_from_config(
                {"use_java_backend": False},
                session=_RecordingSession(),
            )
        )

    def test_retrieval_eval_backend_java_policy_enables_settings(self) -> None:
        raw_config = {
            "retrieval_eval_backend": "java",
            "java_backend_base_url": "http://java-backend",
            "domain_id": "11111111-1111-1111-1111-111111111111",
        }

        settings = java_retrieval_settings_from_config(raw_config)

        self.assertTrue(java_backend_enabled(raw_config))
        self.assertEqual(retrieval_eval_backend_policy(raw_config), RETRIEVAL_EVAL_BACKEND_JAVA)
        self.assertIsNotNone(settings)
        self.assertEqual(settings.base_url, "http://java-backend")
        self.assertEqual(settings.domain_id, "11111111-1111-1111-1111-111111111111")

    def test_official_backend_aliases_enable_java_settings(self) -> None:
        for key in ("official_eval_backend", "eval_retrieval_backend"):
            with self.subTest(key=key):
                raw_config = {
                    key: "java",
                    "java_backend_base_url": "http://java-backend",
                    "domain_id": "11111111-1111-1111-1111-111111111111",
                }

                settings = java_retrieval_settings_from_config(raw_config)

                self.assertTrue(java_backend_enabled(raw_config))
                self.assertEqual(retrieval_eval_backend_policy(raw_config), RETRIEVAL_EVAL_BACKEND_JAVA)
                self.assertIsNotNone(settings)
                self.assertEqual(settings.base_url, "http://java-backend")

    def test_retrieval_eval_backend_legacy_policy_overrides_legacy_java_opt_in(self) -> None:
        raw_config = {
            "retrieval_eval_backend": "legacy",
            "use_java_backend": True,
            "java_backend_base_url": "http://java-backend",
            "domain_id": "11111111-1111-1111-1111-111111111111",
        }

        self.assertEqual(retrieval_eval_backend_policy(raw_config), RETRIEVAL_EVAL_BACKEND_LEGACY)
        self.assertFalse(java_backend_enabled(raw_config))
        self.assertIsNone(build_java_retrieval_client_from_config(raw_config, session=_RecordingSession()))

    def test_implicit_default_is_java_runtime_backend(self) -> None:
        raw_config = {
            "java_backend_base_url": "http://java-backend",
            "domain_id": "11111111-1111-1111-1111-111111111111",
        }

        self.assertEqual(retrieval_eval_backend_policy(raw_config), RETRIEVAL_EVAL_BACKEND_JAVA)
        self.assertTrue(java_backend_enabled(raw_config))
        self.assertIsNotNone(java_retrieval_settings_from_config(raw_config))
        self.assertIsNotNone(build_java_retrieval_client_from_config(raw_config, session=_RecordingSession()))

    def test_invalid_retrieval_eval_backend_fails_fast(self) -> None:
        with self.assertRaises(JavaRetrievalClientError) as context:
            retrieval_eval_backend_policy({"retrieval_eval_backend": "agentic"})

        self.assertEqual(context.exception.code, "unsupported_retrieval_eval_backend")

    def test_request_payload_forces_no_write_and_no_answer_generation(self) -> None:
        payload = build_retrieval_eval_payload(
            domain_id="11111111-1111-1111-1111-111111111111",
            query="FilterChainProxy order",
            forced_mode="raw-only",
            top_k=3,
            include_trace=False,
            include_scores=True,
            include_metadata=False,
        )

        self.assertEqual(payload["persistPolicy"], "NONE")
        self.assertFalse(payload["answerGeneration"])
        self.assertEqual(payload["forcedMode"], "raw_only")
        self.assertEqual(payload["topK"], 3)
        self.assertFalse(payload["includeTrace"])
        self.assertTrue(payload["includeScores"])
        self.assertFalse(payload["includeMetadata"])

    def test_payload_projects_java_overrides_without_forwarding_model_credentials(self) -> None:
        payload = build_retrieval_eval_payload(
            domain_id="11111111-1111-1111-1111-111111111111",
            query="filter chain",
            forced_mode="agentic_multi_query",
            runtime_config={
                "llm_api_key": "fixture",
                "llm_rewrite_api_key": "fixture",
                "llm_rewrite_provider": "openai",
                "llm_rewrite_model": "gpt-4.1-mini",
                "llm_model": "gemini-2.5-flash-lite",
                "agentic_max_subqueries": 2,
                "agentic_rrf_k": 83,
                "router_enabled": False,
                "rerank_top_n": None,
                "source_gating_run_ids": [],
                "metadata_json": {"agenticRrfK": 42, "api_key": "fixture"},
                "retriever_config": {
                    "candidate_pool_k": 25,
                    "retriever_fusion_weights": {"dense": 0.7, "token": "fixture"},
                },
            },
        )
        self.assertEqual(payload["runtimeConfig"], {
            "llm_rewrite_model": "gpt-4.1-mini",
            "llm_model": "gemini-2.5-flash-lite",
            "agentic_max_subqueries": 2,
            "agentic_rrf_k": 83,
            "router_enabled": False,
            "rerank_top_n": None,
            "source_gating_run_ids": [],
            "metadata_json": {"agenticRrfK": 42},
            "retriever_config": {
                "candidate_pool_k": 25,
                "retriever_fusion_weights": {"dense": 0.7},
            },
        })

    def test_agentic_mode_is_sent_to_java_endpoint(self) -> None:
        session = _RecordingSession(
            _FakeResponse(
                status_code=200,
                body={
                    "forcedMode": "agentic_multi_query",
                    "selectedMode": "agentic_multi_query",
                    "retrievedChunkIds": [],
                },
            )
        )
        client = JavaRetrievalEvalClient("http://localhost:8080", session=session)

        result = client.retrieve(
            domain_id="11111111-1111-1111-1111-111111111111",
            query="agentic query",
            forced_mode="agentic_multi_query",
        )

        self.assertEqual(result.forced_mode, "agentic_multi_query")
        self.assertEqual(session.calls[0]["json"]["forcedMode"], "agentic_multi_query")
        self.assertEqual(session.calls[0]["json"]["persistPolicy"], "NONE")

    def test_response_maps_retrieved_chunk_ids_preserving_order_and_duplicates(self) -> None:
        result = parse_retrieval_eval_response(
            {
                "domainId": "11111111-1111-1111-1111-111111111111",
                "query": "FilterChainProxy order",
                "finalQuery": "FilterChainProxy order",
                "forcedMode": "raw_only",
                "selectedMode": "raw_only",
                "retrievedChunkIds": ["chunk-2", "chunk-1", "chunk-2"],
                "retrievedDocs": [
                    {
                        "chunkId": "chunk-2",
                        "documentId": "doc-2",
                        "contentPreview": "Second preview",
                        "score": 0.82,
                        "rank": 1,
                    },
                    {
                        "chunkId": "chunk-1",
                        "documentId": "doc-1",
                        "contentPreview": "First preview",
                        "score": 0.91,
                        "rank": 2,
                    },
                ],
                "warnings": [],
            }
        )

        candidates = result.to_retrieval_candidates()

        self.assertEqual([item.chunk_id for item in candidates], ["chunk-2", "chunk-1", "chunk-2"])
        self.assertEqual([item.document_id for item in candidates], ["doc-2", "doc-1", "doc-2"])
        self.assertEqual(candidates[0].score, 0.82)

    def test_missing_retrieved_chunk_ids_is_clear_client_error(self) -> None:
        with self.assertRaises(JavaRetrievalClientError) as context:
            parse_retrieval_eval_response({"retrievedDocs": []})

        self.assertEqual(context.exception.code, "missing_retrieved_chunk_ids")

    def test_problem_detail_response_maps_to_client_error(self) -> None:
        response = _FakeResponse(
            status_code=400,
            body={
                "title": "Retrieval eval request rejected",
                "status": 400,
                "detail": "unsupported_persist_policy: retrieval eval supports only persistPolicy=NONE",
                "code": "unsupported_persist_policy",
            },
        )
        client = JavaRetrievalEvalClient("http://localhost:8080", session=_RecordingSession(response))

        with self.assertRaises(JavaRetrievalClientError) as context:
            client.retrieve(
                domain_id="11111111-1111-1111-1111-111111111111",
                query="FilterChainProxy order",
                forced_mode="raw_only",
            )

        self.assertEqual(context.exception.code, "unsupported_persist_policy")
        self.assertEqual(context.exception.status_code, 400)
        self.assertIn("retrieval eval supports only persistPolicy=NONE", context.exception.detail)

    def test_sends_the_pipeline_token_and_explains_how_to_set_it_when_rejected(self) -> None:
        for environment, expected_headers in (
            ({"QUERY_FORGE_PIPELINE_TOKEN": "test-token"}, {"Authorization": "Bearer test-token"}),
            ({"QUERY_FORGE_PIPELINE_TOKEN": ""}, {}),
        ):
            with self.subTest(environment=environment), patch.dict(os.environ, environment):
                session = _RecordingSession(
                    _FakeResponse(status_code=401, body={"status": 401, "detail": "x", "code": "ACCESS_TOKEN_REQUIRED"})
                )

                with self.assertRaises(JavaRetrievalClientError) as context:
                    JavaRetrievalEvalClient("http://localhost:8080", session=session).retrieve(
                        domain_id="11111111-1111-1111-1111-111111111111",
                        query="FilterChainProxy order",
                        forced_mode="raw_only",
                    )

                self.assertEqual(session.calls[0]["headers"], expected_headers)
                self.assertEqual(context.exception.code, "ACCESS_TOKEN_REQUIRED")
                self.assertIn("QUERY_FORGE_PIPELINE_TOKEN", context.exception.detail)
                self.assertNotIn("test-token", str(context.exception))

    def test_backend_unavailable_maps_to_clear_client_error(self) -> None:
        client = JavaRetrievalEvalClient(
            "http://localhost:8080",
            session=_RecordingSession(error=requests.ConnectionError("connection refused")),
        )

        with self.assertRaises(JavaRetrievalClientError) as context:
            client.retrieve(
                domain_id="11111111-1111-1111-1111-111111111111",
                query="FilterChainProxy order",
                forced_mode="raw_only",
            )

        self.assertEqual(context.exception.code, "java_backend_unavailable")
        self.assertIn("connection refused", context.exception.detail)


class RetrievalEvalJavaAdapterTests(unittest.TestCase):
    def test_official_backend_metadata_records_java_policy_and_legacy_fallback(self) -> None:
        java_metadata = retrieval_eval._retrieval_eval_backend_metadata(RETRIEVAL_EVAL_BACKEND_JAVA)
        legacy_metadata = retrieval_eval._retrieval_eval_backend_metadata(RETRIEVAL_EVAL_BACKEND_LEGACY)
        required_keys = {
            "official_backend",
            "retrieval_eval_backend",
            "legacy_available",
            "legacy_fallback_used",
            "official_java_endpoint",
            "supported_modes",
            "blocked_modes",
        }

        self.assertTrue(required_keys.issubset(java_metadata.keys()))
        self.assertTrue(required_keys.issubset(legacy_metadata.keys()))
        self.assertEqual(java_metadata["official_backend"], OFFICIAL_RETRIEVAL_EVAL_BACKEND)
        self.assertEqual(java_metadata["retrieval_eval_backend"], "java")
        self.assertEqual(java_metadata["official_java_endpoint"], JAVA_RETRIEVAL_ENDPOINT_PATH)
        self.assertFalse(java_metadata["legacy_fallback_used"])
        self.assertTrue(java_metadata["legacy_available"])
        self.assertEqual(set(java_metadata["supported_modes"]), set(JAVA_RETRIEVAL_SUPPORTED_FORCED_MODES))
        self.assertEqual(set(java_metadata["blocked_modes"]), set(JAVA_RETRIEVAL_BLOCKED_FORCED_MODES))
        self.assertEqual(legacy_metadata["official_backend"], OFFICIAL_RETRIEVAL_EVAL_BACKEND)
        self.assertEqual(legacy_metadata["retrieval_eval_backend"], "legacy")
        self.assertEqual(legacy_metadata["official_java_endpoint"], JAVA_RETRIEVAL_ENDPOINT_PATH)
        self.assertTrue(legacy_metadata["legacy_fallback_used"])
        self.assertTrue(legacy_metadata["legacy_available"])

    def test_java_backend_disabled_uses_legacy_raw_retrieval_without_client_call(self) -> None:
        class Config:
            raw = {}
            retrieval_top_k = 2

        sample = _sample()
        raw_retrieval = [
            RetrievalCandidate(chunk_id="chunk-1", document_id="doc-1", score=1.0, text="legacy")
        ]

        metrics, rewrite_info, retrieval = retrieval_eval._evaluate_mode(
            mode="raw_only",
            sample=sample,
            chunks=[],
            memories=[],
            config=Config(),
            memory_strategy_filters=[],
            source_gating_run_id=None,
            comparison_source_runs={},
            retrieval_adapter=None,
            multi_source_anchor_index=None,
            raw_retrieval=raw_retrieval,
            java_client=_FailingJavaClient(),
            java_settings=None,
        )

        self.assertEqual(metrics["hit@5"], 1.0)
        self.assertEqual(retrieval, raw_retrieval)
        self.assertFalse(rewrite_info["rewrite_applied"])
        self.assertNotEqual(rewrite_info.get("backend"), "java")

    def test_java_backend_enabled_maps_response_to_metric_input(self) -> None:
        class Config:
            raw = {}
            retrieval_top_k = 2

        java_client = _RecordingJavaClient()
        java_settings = JavaRetrievalEvalSettings(
            enabled=True,
            base_url="http://localhost:8080",
            timeout_seconds=1.0,
            domain_id="11111111-1111-1111-1111-111111111111",
            include_scores=True,
            include_metadata=False,
        )

        metrics, rewrite_info, retrieval = retrieval_eval._evaluate_mode(
            mode="raw_only",
            sample=_sample(),
            chunks=[],
            memories=[],
            config=Config(),
            memory_strategy_filters=[],
            source_gating_run_id=None,
            comparison_source_runs={},
            retrieval_adapter=None,
            multi_source_anchor_index=None,
            raw_retrieval=[],
            java_client=java_client,
            java_settings=java_settings,
        )

        self.assertEqual(java_client.calls[0]["forced_mode"], "raw_only")
        self.assertEqual([item.chunk_id for item in retrieval], ["chunk-2", "chunk-1"])
        self.assertEqual(metrics["mrr@10"], 0.5)
        self.assertEqual(metrics["hit@5"], 1.0)
        self.assertTrue(rewrite_info["java_backend_enabled"])
        self.assertEqual(rewrite_info["backend"], "java")
        self.assertEqual(rewrite_info["java_endpoint"], JAVA_RETRIEVAL_ENDPOINT_PATH)
        self.assertEqual(rewrite_info["java_selected_mode"], "raw_only")
        self.assertEqual(rewrite_info["java_warnings"], ["diagnostic warning"])

    def test_java_backend_policy_aliases_use_runtime_java_client_branch(self) -> None:
        class Config:
            raw = {}
            retrieval_top_k = 2

        for key in ("retrieval_eval_backend", "official_eval_backend", "eval_retrieval_backend"):
            with self.subTest(key=key):
                java_client = _RecordingJavaClient()
                java_settings = java_retrieval_settings_from_config(
                    {
                        key: "java",
                        "java_backend_base_url": "http://localhost:8080",
                        "domain_id": "11111111-1111-1111-1111-111111111111",
                    }
                )

                metrics, rewrite_info, retrieval = retrieval_eval._evaluate_mode(
                    mode="raw_only",
                    sample=_sample(),
                    chunks=[],
                    memories=[],
                    config=Config(),
                    memory_strategy_filters=[],
                    source_gating_run_id=None,
                    comparison_source_runs={},
                    retrieval_adapter=None,
                    multi_source_anchor_index=None,
                    raw_retrieval=[],
                    java_client=java_client,
                    java_settings=java_settings,
                )

                self.assertEqual(len(java_client.calls), 1)
                self.assertEqual(java_client.calls[0]["forced_mode"], "raw_only")
                self.assertEqual([item.chunk_id for item in retrieval], ["chunk-2", "chunk-1"])
                self.assertEqual(metrics["hit@5"], 1.0)
                self.assertEqual(rewrite_info["backend"], "java")

    def test_official_rewrite_effect_requests_each_row_mode(self) -> None:
        config = _official_rewrite_effect_config()
        settings = java_retrieval_settings_from_config(config.raw)
        for mode in config.raw["retrieval_modes"]:
            with self.subTest(mode=mode):
                session = _RecordingSession(_FakeResponse(status_code=200, body={
                    "forcedMode": mode,
                    "selectedMode": mode,
                    "retrievedChunkIds": ["chunk-1"],
                    "rewriteRule": _rewrite_rule(mode),
                    "condition": _condition(mode),
                }))
                metrics, info, _ = _evaluate_java_row(mode, config, settings, session)

                self.assertEqual(metrics["hit@5"], 1.0)
                self.assertEqual(info["java_forced_mode"], mode)
                self.assertEqual(info["java_selected_mode"], mode)
                request = session.calls[0]["json"]
                self.assertEqual(request["forcedMode"], mode)
                self.assertEqual(request["runtimeConfig"]["mode"], mode)
                self.assertEqual(request["runtimeConfig"]["forced_retrieval_mode"], mode)
                self.assertEqual(request["runtimeConfig"]["source_gating_batch_id"], config.raw["source_gating_batch_id"])

        self.assertEqual(settings.runtime_config["mode"], "selective_rewrite")
        self.assertEqual(settings.runtime_config["forced_retrieval_mode"], "selective_rewrite")

    def test_official_rewrite_effect_rejects_missing_or_mismatched_response_modes(self) -> None:
        config = _official_rewrite_effect_config()
        settings = java_retrieval_settings_from_config(config.raw)
        for forced_mode, selected_mode in (
            ("selective_rewrite", "raw_only"),
            ("raw_only", "selective_rewrite"),
            (None, "raw_only"),
            ("raw_only", None),
        ):
            with self.subTest(forced_mode=forced_mode, selected_mode=selected_mode):
                session = _RecordingSession(_FakeResponse(status_code=200, body={
                    "forcedMode": forced_mode,
                    "selectedMode": selected_mode,
                    "retrievedChunkIds": ["chunk-1"],
                }))
                with self.assertRaises(retrieval_eval.JavaRetrievalClientError) as context:
                    _evaluate_java_row("raw_only", config, settings, session)
                self.assertEqual(context.exception.code, "java_retrieval_mode_mismatch")

    def test_only_an_explicit_override_replaces_the_mode_of_a_row(self) -> None:
        config = _official_rewrite_effect_config()
        for override, expected in (
            ({"retrieval_modes": ["raw_only"]}, "raw_only"),
            ({"run_discipline": "exploratory"}, "raw_only"),
            ({"java_forced_mode": "selective_rewrite"}, "selective_rewrite"),
            ({"java_retrieval_forced_mode": "selective_rewrite"}, "selective_rewrite"),
        ):
            with self.subTest(override=override):
                settings = java_retrieval_settings_from_config({**config.raw, **override})
                self.assertEqual(
                    retrieval_eval._java_forced_mode_for_eval_mode(mode="raw_only", settings=settings), expected,
                )

    def test_official_java_backend_allows_supported_modes(self) -> None:
        class Config:
            raw = {}
            retrieval_top_k = 2

        java_client = _RecordingJavaClient()
        java_settings = JavaRetrievalEvalSettings(
            enabled=True,
            base_url="http://localhost:8080",
            timeout_seconds=1.0,
            domain_id="11111111-1111-1111-1111-111111111111",
            include_scores=True,
            include_metadata=False,
        )

        for mode in sorted(JAVA_RETRIEVAL_SUPPORTED_FORCED_MODES):
            with self.subTest(mode=mode):
                metrics, rewrite_info, retrieval = retrieval_eval._evaluate_mode(
                    mode=mode,
                    sample=_sample(),
                    chunks=[],
                    memories=[],
                    config=Config(),
                    memory_strategy_filters=[],
                    source_gating_run_id=None,
                    comparison_source_runs={},
                    retrieval_adapter=None,
                    multi_source_anchor_index=None,
                    raw_retrieval=[],
                    java_client=java_client,
                    java_settings=java_settings,
                )

                self.assertEqual(java_client.calls[-1]["forced_mode"], mode)
                self.assertEqual([item.chunk_id for item in retrieval], ["chunk-2", "chunk-1"])
                self.assertEqual(metrics["hit@5"], 1.0)
                self.assertTrue(rewrite_info["java_backend_enabled"])

    def test_java_backend_agentic_mode_uses_runtime_client(self) -> None:
        class Config:
            raw = {}
            retrieval_top_k = 2

        java_client = _RecordingJavaClient()
        java_settings = JavaRetrievalEvalSettings(
            enabled=True,
            base_url="http://localhost:8080",
            timeout_seconds=1.0,
            domain_id="11111111-1111-1111-1111-111111111111",
            include_scores=True,
            include_metadata=False,
        )

        metrics, rewrite_info, retrieval = retrieval_eval._evaluate_mode(
            mode="agentic_multi_query",
            sample=_sample(),
            chunks=[],
            memories=[],
            config=Config(),
            memory_strategy_filters=[],
            source_gating_run_id=None,
            comparison_source_runs={},
            retrieval_adapter=None,
            multi_source_anchor_index=None,
            raw_retrieval=[],
            java_client=java_client,
            java_settings=java_settings,
        )

        self.assertEqual(java_client.calls[0]["forced_mode"], "agentic_multi_query")
        self.assertEqual([item.chunk_id for item in retrieval], ["chunk-2", "chunk-1"])
        self.assertEqual(metrics["hit@5"], 1.0)
        self.assertTrue(rewrite_info["java_backend_enabled"])

    def test_java_backend_forced_agentic_mode_uses_runtime_client(self) -> None:
        class Config:
            raw = {}
            retrieval_top_k = 2

        java_client = _RecordingJavaClient()
        java_settings = JavaRetrievalEvalSettings(
            enabled=True,
            base_url="http://localhost:8080",
            timeout_seconds=1.0,
            domain_id="11111111-1111-1111-1111-111111111111",
            include_scores=True,
            include_metadata=False,
            forced_mode="agentic_multi_query",
        )

        metrics, rewrite_info, retrieval = retrieval_eval._evaluate_mode(
            mode="raw_only",
            sample=_sample(),
            chunks=[],
            memories=[],
            config=Config(),
            memory_strategy_filters=[],
            source_gating_run_id=None,
            comparison_source_runs={},
            retrieval_adapter=None,
            multi_source_anchor_index=None,
            raw_retrieval=[],
            java_client=java_client,
            java_settings=java_settings,
        )

        self.assertEqual(java_client.calls[0]["forced_mode"], "agentic_multi_query")
        self.assertEqual([item.chunk_id for item in retrieval], ["chunk-2", "chunk-1"])
        self.assertEqual(metrics["hit@5"], 1.0)
        self.assertTrue(rewrite_info["java_backend_enabled"])

    def test_java_backend_client_error_is_fail_fast_runtime_error(self) -> None:
        class Config:
            raw = {}
            retrieval_top_k = 2

        class UnavailableJavaClient:
            def retrieve(self, **_kwargs):
                raise JavaRetrievalClientError(
                    code="java_backend_unavailable",
                    detail="connection refused",
                )

        java_settings = JavaRetrievalEvalSettings(
            enabled=True,
            base_url="http://localhost:8080",
            timeout_seconds=1.0,
            domain_id="11111111-1111-1111-1111-111111111111",
            include_scores=True,
            include_metadata=False,
        )

        with self.assertRaises(JavaRetrievalClientError) as context:
            retrieval_eval._evaluate_mode(
                mode="raw_only",
                sample=_sample(),
                chunks=[],
                memories=[],
                config=Config(),
                memory_strategy_filters=[],
                source_gating_run_id=None,
                comparison_source_runs={},
                retrieval_adapter=None,
                multi_source_anchor_index=None,
                raw_retrieval=[],
                java_client=UnavailableJavaClient(),
                java_settings=java_settings,
            )

        self.assertEqual(context.exception.code, "java_backend_unavailable")
        self.assertIn("connection refused", context.exception.detail)


def _official_rewrite_effect_config():
    class Config:
        retrieval_top_k = 2
        raw = {
            "retrieval_eval_backend": "java",
            "java_backend_domain_id": "11111111-1111-1111-1111-111111111111",
            "run_discipline": "official",
            "official_comparison_type": "rewrite_effect",
            "official_isolation_validated": True,
            "mode": "selective_rewrite",
            "forced_retrieval_mode": "selective_rewrite",
            "router_enabled": False,
            "retrieval_modes": ["raw_only", "selective_rewrite"],
            "source_gating_batch_id": "22222222-2222-2222-2222-222222222222",
        }

    return Config()


def _evaluate_java_row(mode, config, settings, session):
    return retrieval_eval._evaluate_mode(
        mode=mode,
        sample=_sample(),
        chunks=[],
        memories=[],
        config=config,
        memory_strategy_filters=[],
        source_gating_run_id=None,
        comparison_source_runs={},
        retrieval_adapter=None,
        multi_source_anchor_index=None,
        raw_retrieval=[],
        java_client=JavaRetrievalEvalClient(settings.base_url, session=session),
        java_settings=settings,
    )


def _sample() -> EvalSample:
    return EvalSample(
        sample_id="sample-1",
        split="test",
        query_text="FilterChainProxy order",
        query_language="en",
        dialog_context={},
        expected_doc_ids=["doc-1"],
        expected_chunk_ids=["chunk-1"],
        expected_answer_key_points=[],
        query_category="definition",
        single_or_multi_chunk=None,
    )


if __name__ == "__main__":
    unittest.main()
