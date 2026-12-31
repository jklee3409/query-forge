from __future__ import annotations

import re
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import numpy as np

from pipeline.eval import search_baseline
from pipeline.eval.question_set import Passage
from pipeline.eval.search_baseline import (
    Encoder, answers_in_pieces, best_parents, fuse, judged_share, recommend, split_offsets, top_ids, within_budget,
)

from .test_question_set import passage


def word_offsets(text: str) -> list[tuple[int, int]]:
    return [match.span() for match in re.finditer(r"\S+", text)]


class FakeModel:
    """Turns a text into its length. It stops like a computer that was switched off once ``left`` parts are done."""

    def __init__(self, left: int) -> None:
        self.left, self.seen = left, []

    def encode(self, texts: list[str], **_: object) -> np.ndarray:
        if self.left == 0:
            raise KeyboardInterrupt
        self.left -= 1
        self.seen += texts
        return np.array([[len(text), 1.0] for text in texts])


class SearchBaselineTest(unittest.TestCase):

    def test_an_interrupted_embedding_continues_after_the_last_saved_part(self) -> None:
        texts = ["a" * length for length in (5, 1, 4, 2, 3)]
        encoder = Encoder("model", "revision")
        notes = {"passage_seconds": {}}
        with tempfile.TemporaryDirectory() as folder, mock.patch.object(search_baseline, "PART_SIZE", 2):
            cache, first = Path(folder), FakeModel(1)
            with self.assertRaises(KeyboardInterrupt):
                search_baseline._vectors(encoder, lambda: first, texts, cache, notes)
            second = FakeModel(9)
            vectors = search_baseline._vectors(encoder, lambda: second, texts, cache, notes)

        self.assertEqual(second.seen, ["aaa", "aaaa", "aaaaa"])
        self.assertEqual(vectors[:, 0].tolist(), [5, 1, 4, 2, 3])

    def test_the_batch_size_does_not_make_saved_vectors_unusable(self) -> None:
        self.assertEqual(Encoder("m", "r").identity(), Encoder("m", "r", batch_size=4).identity())

    def test_fusion_adds_the_weighted_reciprocal_ranks_like_the_chat_search(self) -> None:
        fused = fuse({"dense": ["a", "b"], "text": ["b", "c"]}, {"dense": 0.58, "text": 0.42})

        # b: 0.58/62 + 0.42/61 = 0.01624, a: 0.58/61 = 0.00951, c: 0.42/62 = 0.00677
        self.assertEqual(fused, ["b", "a", "c"])
        self.assertEqual(fuse({"dense": ["z"], "text": ["a"]}, {"dense": 0.5, "text": 0.5}), ["a", "z"])

    def test_equal_scores_are_ordered_by_id(self) -> None:
        self.assertEqual(top_ids(["b", "a", "c"], [0.5, 0.5, 0.9], 2), ["c", "a"])

    def test_a_chunk_takes_the_place_of_its_best_piece(self) -> None:
        self.assertEqual(best_parents(["x#2", "y#0", "x#0"], {"x#0": "x", "x#2": "x", "y#0": "y"}), ["x", "y"])

    def test_pieces_cover_the_whole_text_and_stay_within_the_limit(self) -> None:
        text = " ".join(f"word{index}" + ("." if index % 7 == 6 else "") for index in range(100))
        spans = split_offsets(text, word_offsets(text), max_tokens=20, overlap_tokens=4)

        self.assertEqual((spans[0][0], spans[-1][1]), (0, len(text)))
        for (start, end), (following, _) in zip(spans, spans[1:]):
            self.assertLess(start, following)
            self.assertLessEqual(following, end)
        for start, end in spans:
            self.assertLessEqual(len(text[start:end].split()), 20)
        self.assertTrue(all(text[:end].endswith(".") for _, end in spans[:-1]), "a piece should end with a sentence")
        self.assertEqual(split_offsets("short text", word_offsets("short text"), max_tokens=20, overlap_tokens=4), [(0, 10)])

    def test_answers_are_found_again_by_quote_inside_the_judged_chunks(self) -> None:
        passages = tuple(Passage.read(item) for item in (
            passage("x", 2, quote="set the  flag"), passage("y", 2, quote="lost quote"),
        ))
        texts = {"x#0": "Nothing here.", "x#1": "First set the\nflag to true.", "y#0": "lost", "y#1": "quote", "z#0": "set the flag"}
        parents = {piece: piece.split("#")[0] for piece in texts}

        found, lost = answers_in_pieces(passages, texts, parents)

        # z was never judged, so its copy of the quote is not an answer here either.
        self.assertEqual([(item.chunk_id, item.grade) for item in found], [("x#1", 2)])
        self.assertEqual([item.chunk_id for item in lost], ["y"])

    def test_pieces_fill_the_amount_of_text_of_the_chunks(self) -> None:
        tokens = {"a": 300, "b": 300, "c": 500, "d": 100}
        self.assertEqual(within_budget(["a", "b", "c", "d"], tokens, 1100), ["a", "b", "c"])
        self.assertEqual(within_budget(["a", "b", "c", "d"], tokens, 1099), ["a", "b"])

    def test_a_search_without_results_does_not_count_as_judged(self) -> None:
        self.assertEqual(judged_share([{"judged@5": 1.0, "top": []}, {"judged@5": 0.2, "top": ["a"]}]), 0.2)
        self.assertIsNone(judged_share([{"judged@5": 1.0, "top": []}]))

    def test_prefixes_are_part_of_what_the_model_reads(self) -> None:
        encoder = Encoder(model="m", revision="r", query_prefix="query: ", passage_prefix="passage: ", max_tokens=512)
        self.assertEqual(encoder.passage("text"), "passage: text")
        self.assertNotEqual(encoder.identity(), Encoder(model="m", revision="r", max_tokens=512).identity())

    def test_an_uncertain_difference_keeps_the_current_setting(self) -> None:
        clear = {"low": 0.02, "high": 0.2, "adjusted_p": 0.01, "sets": {"one": {"high": 0.2}, "two": {"high": 0.1}}}
        self.assertTrue(recommend(clear))
        self.assertFalse(recommend({**clear, "low": 0.0}))
        self.assertFalse(recommend({**clear, "adjusted_p": 0.05}))
        self.assertFalse(recommend({**clear, "sets": {"one": {"high": 0.3}, "two": {"high": -0.01}}}))


if __name__ == "__main__":
    unittest.main()
